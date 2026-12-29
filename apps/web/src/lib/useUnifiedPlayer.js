import {computed, onBeforeUnmount, onMounted, ref, unref, watch} from 'vue';
import {createSeekState} from './long-media.js';
import {installMediaSession} from './media-session.js';
import {read as readPrefs, update as updatePrefs} from './prefs.js';

export const UNIFIED_PLAYBACK_RATES = Object.freeze([0.5, 0.75, 1, 1.25, 1.5, 2]);
export const createSeekController = createSeekState;

const valueOf = input => typeof input === 'function' ? input() : unref(input);
const clamp = (value, min, max) => Math.min(max, Math.max(min, Number(value) || min));

/** Shared, framework-light playback state for audio/video entry points. */
export function useUnifiedPlayer(options = {}) {
  const media = options.media || ref(null);
  const duration = ref(0);
  const currentMs = ref(Number(valueOf(options.initialMs)) || 0);
  const playing = ref(false);
  const volume = ref(clamp(valueOf(options.volume) ?? readPrefs().volume, 0, 1));
  const muted = ref(Boolean(valueOf(options.muted) ?? readPrefs().muted));
  const playbackRate = ref(UNIFIED_PLAYBACK_RATES.includes(Number(valueOf(options.playbackRate))) ? Number(valueOf(options.playbackRate)) : (readPrefs().playbackRate || 1));
  const captionEnabled = ref(false);
  const captionLanguage = ref(valueOf(options.captionLanguage) || '');
  const sourceIndex = ref(0);
  const sourceError = ref('');
  const seekState = createSeekState();
  let cleanupSession = () => {};
  let trackElements = [];

  const sourceCandidates = computed(() => {
    const primary = valueOf(options.src);
    const candidates = Array.isArray(valueOf(options.sources)) ? valueOf(options.sources) : [];
    const urls = candidates.map(item => typeof item === 'string' ? item : item?.url).filter(Boolean);
    if (!urls.length && primary) urls.unshift(primary);
    return urls;
  });
  const activeSrc = computed(() => sourceCandidates.value[sourceIndex.value] || valueOf(options.src) || '');
  const maxDuration = () => Number(valueOf(options.durationMs)) || duration.value || 0;

  function syncMedia() {
    const el = valueOf(media);
    if (!el) return;
    el.volume = volume.value;
    el.muted = muted.value;
    el.playbackRate = playbackRate.value;
  }

  function setCurrent(ms, emit = true) {
    const next = Math.max(0, Math.min(maxDuration() || Infinity, Math.round(Number(ms) || 0)));
    currentMs.value = next;
    if (emit) options.onTime?.(next);
    return next;
  }

  function seek(ms) {
    const el = valueOf(media);
    const target = Math.max(0, Math.min(maxDuration() || Infinity, Math.round(Number(ms) || 0)));
    if (el) seekState.request(el, target, maxDuration());
    setCurrent(target);
    return target;
  }

  function onMetadata(event) {
    const el = event?.target || valueOf(media);
    if (!el || (valueOf(media) && el !== valueOf(media))) return;
    if (Number.isFinite(el.duration) && el.duration > 0) {
      duration.value = Math.round(el.duration * 1000);
      options.onDuration?.(duration.value);
    }
    syncMedia();
    if (seekState.pending !== null) { seekState.apply(el); seekState.accept(el, true); }
    applyCaptionTracks();
  }

  function onTimeUpdate(event) {
    const el = event?.target || valueOf(media);
    if (!el || (valueOf(media) && el !== valueOf(media))) return;
    const ms = seekState.accept(el);
    if (ms !== null) { setCurrent(ms); options.onProgress?.(ms, el); }
  }

  function onSeeked(event) {
    const el = event?.target || valueOf(media);
    if (!el) return;
    const ms = seekState.accept(el, true);
    if (ms !== null) { setCurrent(ms); options.onSeeked?.(ms, el); }
  }

  function play() {
    const el = valueOf(media);
    if (!el) return Promise.resolve(false);
    syncMedia();
    const result = el.play?.();
    playing.value = true;
    return Promise.resolve(result).then(() => true).catch(error => {
      if (error?.name !== 'AbortError') options.onPlayError?.(error);
      playing.value = false;
      return false;
    });
  }
  function pause() { valueOf(media)?.pause?.(); playing.value = false; }
  function toggle() { return playing.value || valueOf(media)?.paused === false ? (pause(), false) : play(); }
  function setVolume(next) {
    volume.value = Number(clamp(next, 0, 1).toFixed(2));
    if (volume.value === 0) muted.value = true;
    syncMedia(); updatePrefs({volume: volume.value, muted: muted.value});
    options.onVolume?.(volume.value, muted.value);
    return volume.value;
  }
  function toggleMute() { muted.value = !muted.value; syncMedia(); updatePrefs({muted: muted.value}); options.onVolume?.(volume.value, muted.value); return muted.value; }
  function setPlaybackRate(next) {
    const rate = Number(next);
    playbackRate.value = UNIFIED_PLAYBACK_RATES.includes(rate) ? rate : 1;
    syncMedia(); updatePrefs({playbackRate: playbackRate.value}); options.onRate?.(playbackRate.value); return playbackRate.value;
  }
  function stepPlaybackRate(direction) {
    const index = UNIFIED_PLAYBACK_RATES.indexOf(playbackRate.value);
    return setPlaybackRate(UNIFIED_PLAYBACK_RATES[Math.max(0, Math.min(UNIFIED_PLAYBACK_RATES.length - 1, index + direction))]);
  }

  function applyCaptionTracks() {
    const el = valueOf(media);
    trackElements = el?.querySelectorAll ? [...el.querySelectorAll('track')] : [];
    const lang = captionLanguage.value;
    trackElements.forEach(track => {
      const match = Boolean(lang) && (track.srclang === lang || track.getAttribute('srclang') === lang);
      try { track.track.mode = captionEnabled.value && match ? 'showing' : 'hidden'; } catch { /* browser may not expose TextTrack yet */ }
    });
  }
  function setCaptionLanguage(lang) { captionLanguage.value = String(lang || ''); applyCaptionTracks(); return captionLanguage.value; }
  function toggleCaptions(enabled = !captionEnabled.value) { captionEnabled.value = Boolean(enabled); applyCaptionTracks(); return captionEnabled.value; }
  function onError(event) {
    const failed = event?.target?.currentSrc || event?.target?.src || activeSrc.value;
    const next = sourceCandidates.value.findIndex((url, index) => index > sourceIndex.value && url !== failed);
    if (next >= 0) { sourceIndex.value = next; sourceError.value = ''; options.onSourceChange?.(sourceCandidates.value[next]); return true; }
    sourceError.value = String(options.errorMessage || '媒体加载失败');
    options.onError?.(event);
    return false;
  }
  function resetSources() { sourceIndex.value = 0; sourceError.value = ''; seekState.reset(); }

  function handleKeydown(event) {
    const tag = event.target?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || event.target?.isContentEditable) return false;
    if (event.ctrlKey || event.metaKey || event.altKey) return false;
    const max = maxDuration();
    if (event.key === ' ' || event.key.toLowerCase() === 'k') { event.preventDefault(); toggle(); return true; }
    if (event.key === 'ArrowRight') { event.preventDefault(); seek(currentMs.value + 5000); return true; }
    if (event.key === 'ArrowLeft') { event.preventDefault(); seek(currentMs.value - 5000); return true; }
    if (event.key === 'ArrowUp') { event.preventDefault(); setVolume(volume.value + 0.1); return true; }
    if (event.key === 'ArrowDown') { event.preventDefault(); setVolume(volume.value - 0.1); return true; }
    if (event.key.toLowerCase() === 'm') { event.preventDefault(); toggleMute(); return true; }
    if (event.key === '[') { event.preventDefault(); stepPlaybackRate(-1); return true; }
    if (event.key === ']') { event.preventDefault(); stepPlaybackRate(1); return true; }
    if (/^[0-9]$/.test(event.key) && max > 0) { event.preventDefault(); seek(max * Number(event.key) / 10); return true; }
    return false;
  }

  function installSession() {
    cleanupSession();
    const el = valueOf(media);
    if (!el) return;
    cleanupSession = installMediaSession({
      media: el, title: valueOf(options.title) || '', artist: valueOf(options.artist) || '',
      chapters: valueOf(options.chapters) || [], seek, session: options.session, Metadata: options.Metadata,
    });
  }

  watch([media, () => valueOf(options.sourceKey), activeSrc], () => { seekState.reset(); sourceIndex.value = 0; sourceError.value = ''; syncMedia(); installSession(); applyCaptionTracks(); }, {flush: 'post'});
  onMounted(() => { syncMedia(); installSession(); applyCaptionTracks(); if (options.keyboard !== false) window.addEventListener('keydown', handleKeydown); });
  onBeforeUnmount(() => { cleanupSession(); if (options.keyboard !== false) window.removeEventListener('keydown', handleKeydown); });

  return {media, currentMs, duration, playing, volume, muted, playbackRate, captionEnabled, captionLanguage, sourceIndex, activeSrc, sourceError, sourceCandidates, seek, play, pause, toggle, setVolume, toggleMute, setPlaybackRate, stepPlaybackRate, setCaptionLanguage, toggleCaptions, applyCaptionTracks, onMetadata, onTimeUpdate, onSeeked, onError, handleKeydown, resetSources, installSession};
}
