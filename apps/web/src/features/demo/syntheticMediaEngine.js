const WIDTH = 1280;
const HEIGHT = 720;
const FRAME_RATE = 60;
const FALLBACK_PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';

function clamp(value, min, max) {
  return Math.max(min, Math.min(max, value));
}

function safeText(value) {
  return String(value ?? '').replace(/[<>]/g, '');
}

function formatStamp(ms) {
  const total = Math.max(0, Math.floor(Number(ms) || 0) / 1000);
  const minutes = Math.floor(total / 60);
  const seconds = Math.floor(total % 60);
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`;
}

function currentSegment(segments, currentMs) {
  const list = Array.isArray(segments) ? segments : [];
  return list.find(segment => {
    const start = Number(segment?.start_ms ?? segment?.startMs ?? 0);
    const end = Number(segment?.end_ms ?? segment?.endMs ?? Number.POSITIVE_INFINITY);
    return currentMs >= start && currentMs <= end;
  }) || list.filter(Boolean).at(-1) || null;
}

function makeCanvas() {
  if (typeof document === 'undefined' || typeof document.createElement !== 'function') return null;
  if (typeof navigator !== 'undefined' && /jsdom/i.test(String(navigator.userAgent || ''))) return null;
  try {
    const canvas = document.createElement('canvas');
    canvas.width = WIDTH;
    canvas.height = HEIGHT;
    return canvas;
  } catch {
    return null;
  }
}

function drawStage(ctx, state) {
  if (!ctx || typeof ctx.fillRect !== 'function' || typeof ctx.createLinearGradient !== 'function') return;
  const {currentMs, durationMs, title, theme, segments, chapters, interviewMode} = state;
  const progress = durationMs > 0 ? clamp(currentMs / durationMs, 0, 1) : 0;
  const palette = theme === 'audio'
    ? ['#101b2d', '#20435a', '#45c2b1']
    : theme === 'data'
      ? ['#111827', '#1f4b52', '#7dd3fc']
      : theme === 'architecture'
        ? ['#17142b', '#3b2e65', '#c4b5fd']
        : ['#101b2d', '#24435b', '#6ee7b7'];
  const gradient = ctx.createLinearGradient(0, 0, WIDTH, HEIGHT);
  gradient.addColorStop(0, palette[0]);
  gradient.addColorStop(0.55, palette[1]);
  gradient.addColorStop(1, '#0b1020');
  ctx.fillStyle = gradient;
  ctx.fillRect(0, 0, WIDTH, HEIGHT);

  const motion = (currentMs / 1000) % 12;
  ctx.strokeStyle = `${palette[2]}55`;
  ctx.lineWidth = 2;
  for (let index = 0; index < 12; index += 1) {
    const x = ((index * 150 + motion * 26) % (WIDTH + 160)) - 80;
    ctx.beginPath();
    ctx.moveTo(x, 120);
    ctx.lineTo(x + 84, 52);
    ctx.lineTo(x + 170, 120);
    ctx.lineTo(x + 84, 188);
    ctx.stroke();
  }

  ctx.fillStyle = '#ffffff';
  ctx.font = '600 30px Arial, sans-serif';
  ctx.fillText(safeText(title || 'PitayaFlow 学习演示'), 62, 76);
  ctx.fillStyle = '#c6d3e2';
  ctx.font = '18px Arial, sans-serif';
  ctx.fillText(interviewMode ? '面试复盘 · 事实原话与待确认边界' : '课程精读 · 音画时序融合演示', 64, 108);

  const chapter = (Array.isArray(chapters) ? chapters : []).find(item => currentMs >= Number(item?.start_ms || 0)) || chapters?.[0];
  ctx.fillStyle = '#ffffff';
  ctx.font = '700 44px Arial, sans-serif';
  ctx.fillText(safeText(chapter?.title || '实时板书与章节进度'), 62, 238);

  const bars = 48;
  const baseY = 450;
  const width = 18;
  for (let index = 0; index < bars; index += 1) {
    const phase = index * 0.44 + currentMs / 360;
    const height = 24 + Math.abs(Math.sin(phase)) * 100 + (index % 5) * 7;
    ctx.fillStyle = index / bars < progress ? palette[2] : `${palette[2]}55`;
    ctx.fillRect(62 + index * 23, baseY - height, width, height);
  }

  ctx.fillStyle = '#ffffff';
  ctx.font = '18px Arial, sans-serif';
  ctx.fillText(`${formatStamp(currentMs)} / ${formatStamp(durationMs)}`, 62, 526);
  ctx.fillStyle = '#334155';
  ctx.fillRect(62, 548, 1156, 8);
  ctx.fillStyle = palette[2];
  ctx.fillRect(62, 548, 1156 * progress, 8);

  const segment = currentSegment(segments, currentMs);
  if (segment?.text) {
    const role = String(segment.role || segment.speaker || '').toUpperCase();
    const label = interviewMode ? (role === 'INTERVIEWER' ? '面试官' : role === 'ME' ? '我' : '待确认') : '原文字幕';
    ctx.fillStyle = interviewMode && role === 'INTERVIEWER' ? '#fbbf24' : interviewMode && role === 'ME' ? '#67e8f9' : '#e2e8f0';
    ctx.font = '700 18px Arial, sans-serif';
    ctx.fillText(label, 62, 620);
    ctx.fillStyle = '#f8fafc';
    ctx.font = '24px Arial, sans-serif';
    const text = safeText(segment.text);
    ctx.fillText(text.length > 76 ? `${text.slice(0, 76)}…` : text, 62, 658);
  }

  ctx.fillStyle = '#f8fafc';
  ctx.font = '700 15px Arial, sans-serif';
  ctx.textAlign = 'right';
  ctx.fillText('合成演示流 · SYNTHETIC DEMO', WIDTH - 42, 42);
  ctx.textAlign = 'left';
}

function createAudioTrack(state) {
  const AudioContextCtor = typeof window !== 'undefined' && (window.AudioContext || window.webkitAudioContext);
  if (!AudioContextCtor) return null;
  try {
    const audioContext = new AudioContextCtor();
    const destination = audioContext.createMediaStreamDestination();
    const gain = audioContext.createGain();
    gain.gain.value = 0.035;
    const oscillator = audioContext.createOscillator();
    oscillator.type = 'sine';
    oscillator.frequency.value = 196;
    const chordGain = audioContext.createGain();
    chordGain.gain.value = 0.018;
    const chordOscillator = audioContext.createOscillator();
    chordOscillator.type = 'sine';
    chordOscillator.frequency.value = 247;
    oscillator.connect(gain);
    gain.connect(destination);
    chordOscillator.connect(chordGain);
    chordGain.connect(destination);
    oscillator.start();
    chordOscillator.start();
    return {
      audioContext,
      destination,
      gain,
      chordGain,
      oscillator,
      chordOscillator,
      state,
      tick() {
        const beat = Math.sin((state.currentMs / 1000) * Math.PI * state.rate);
        oscillator.frequency.value = 190 + beat * 7;
        const chapterIndex = (Array.isArray(state.chapters) ? state.chapters : []).reduce((count, chapter) => (
          state.currentMs >= Number(chapter?.start_ms || 0) ? count + 1 : count
        ), 0);
        const chord = [220, 247, 262, 294][chapterIndex % 4];
        chordOscillator.frequency.value = chord + beat * 3;
      },
    };
  } catch {
    return null;
  }
}

export function createSyntheticMediaEngine(options = {}) {
  const state = {
    currentMs: 0,
    durationMs: Math.max(1_000, Number(options.durationMs) || 600_000),
    title: options.title || 'PitayaFlow 学习演示',
    theme: options.theme || 'architecture',
    interviewMode: Boolean(options.interviewMode),
    segments: Array.isArray(options.segments) ? options.segments : [],
    chapters: Array.isArray(options.chapters) ? options.chapters : [],
    onTime: typeof options.onTime === 'function' ? options.onTime : null,
    playing: false,
    rate: 1,
    volume: 0.8,
    muted: false,
  };
  const canvas = makeCanvas();
  const ctx = canvas?.getContext?.('2d') || null;
  const audio = createAudioTrack(state);
  let stream = null;
  let rafId = null;
  let lastFrame = 0;

  const render = timestamp => {
    if (state.playing) {
      const previous = lastFrame || timestamp;
      state.currentMs = clamp(state.currentMs + (timestamp - previous) * state.rate, 0, state.durationMs);
      if (state.currentMs >= state.durationMs) {
        state.playing = false;
        rafId = null;
      }
      lastFrame = timestamp;
    } else {
      lastFrame = timestamp;
    }
    audio?.tick?.();
    state.onTime?.(Math.round(state.currentMs));
    drawStage(ctx, state);
    if (state.playing && typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
      rafId = window.requestAnimationFrame(render);
    }
  };

  if (canvas && typeof canvas.captureStream === 'function') {
    try {
      const videoStream = canvas.captureStream(FRAME_RATE);
      const tracks = [...(videoStream?.getVideoTracks?.() || [])];
      if (audio?.destination?.stream?.getAudioTracks) tracks.push(...audio.destination.stream.getAudioTracks());
      const MediaStreamCtor = typeof window !== 'undefined' ? window.MediaStream : undefined;
      stream = typeof MediaStreamCtor === 'function' ? new MediaStreamCtor(tracks) : videoStream;
    } catch {
      stream = null;
    }
  }
  drawStage(ctx, state);

  const engine = {
    canvas,
    stream,
    setTime(ms) {
      state.currentMs = clamp(Number(ms) || 0, 0, state.durationMs);
      state.onTime?.(Math.round(state.currentMs));
      drawStage(ctx, state);
      return state.currentMs;
    },
    setPlaying(value) {
      state.playing = Boolean(value);
      if (state.playing) {
        audio?.audioContext?.resume?.().catch?.(() => {});
        if (rafId === null && typeof window !== 'undefined' && typeof window.requestAnimationFrame === 'function') {
          lastFrame = 0;
          rafId = window.requestAnimationFrame(render);
        }
      } else if (rafId !== null && typeof window !== 'undefined' && typeof window.cancelAnimationFrame === 'function') {
        window.cancelAnimationFrame(rafId);
        rafId = null;
      }
      if (!state.playing) void audio?.audioContext?.suspend?.().catch?.(() => {});
      return state.playing;
    },
    setRate(rate) {
      state.rate = clamp(Number(rate) || 1, 0.25, 4);
        audio?.tick?.();
      return state.rate;
    },
    setVolume(value) {
      state.volume = clamp(Number(value) || 0, 0, 1);
      if (audio?.gain) audio.gain.gain.value = state.muted ? 0 : state.volume * 0.045;
      return state.volume;
    },
    setMuted(value) {
      state.muted = Boolean(value);
      if (audio?.gain) audio.gain.gain.value = state.muted ? 0 : state.volume * 0.045;
      return state.muted;
    },
    capturePngDataUrl() {
      try {
        if (canvas && typeof canvas.toDataURL === 'function') return canvas.toDataURL('image/png');
      } catch {
        // Browser canvas can reject capture when the context is unavailable.
      }
      return FALLBACK_PNG;
    },
    destroy() {
      state.playing = false;
      if (rafId !== null && typeof window !== 'undefined' && typeof window.cancelAnimationFrame === 'function') {
        window.cancelAnimationFrame(rafId);
      }
      rafId = null;
      for (const track of stream?.getTracks?.() || []) track.stop?.();
      for (const track of audio?.destination?.stream?.getTracks?.() || []) track.stop?.();
      try { audio?.oscillator?.stop?.(); } catch { /* already stopped */ }
      try { audio?.chordOscillator?.stop?.(); } catch { /* already stopped */ }
      void audio?.audioContext?.close?.();
    },
  };
  return engine;
}

export default createSyntheticMediaEngine;
