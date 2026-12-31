import {readdirSync, readFileSync, statSync} from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const SHORT_DIR = path.join(root, 'apps/web/public/demo-media');
const LONG_DIR = path.join(root, 'apps/web/public/demo-media-long');
const SHORT_MAX_FILE_BYTES = 1 * 1024 * 1024;
const SHORT_MAX_TOTAL_BYTES = 10 * 1024 * 1024;
const LONG_MAX_FILE_BYTES = 2 * 1024 * 1024;
const LONG_MAX_TOTAL_BYTES = 8 * 1024 * 1024;
const LIGHT_FEED_MAX_BYTES = 64 * 1024;
const EXPECTED_VIDEO_POSTERS = 26;
const POSTER_MIN_WIDTH = 960;
const POSTER_MIN_HEIGHT = 540;
const MEDIA_SUFFIXES = new Set(['.mp3', '.mp4', '.m4a', '.mov', '.wav', '.webm', '.flac', '.ogg']);
const IMAGE_SUFFIXES = new Set(['.jpg', '.jpeg', '.png', '.webp']);
const errors = [];

function fail(message) {
  errors.push(message);
}

function readJson(relativePath) {
  const absolutePath = path.join(root, relativePath);
  try {
    return JSON.parse(readFileSync(absolutePath, 'utf8'));
  } catch (error) {
    fail(relativePath + ': cannot read valid JSON (' + error.message + ')');
    return null;
  }
}

function fileSize(relativePath) {
  const absolutePath = path.join(root, relativePath);
  try {
    const stat = statSync(absolutePath);
    if (!stat.isFile()) {
      fail(relativePath + ': expected a regular file');
      return null;
    }
    return stat.size;
  } catch {
    fail(relativePath + ': file is missing');
    return null;
  }
}

function jpegDimensions(bytes) {
  if (bytes.length < 4 || bytes.readUInt16BE(0) !== 0xffd8) return null;
  let dimensions = null;
  let seenScan = false;
  let inScan = false;
  let scanHasData = false;
  let offset = 2;
  // Scan segment boundaries, skipping stuffed bytes and restart markers in image data.
  while (offset < bytes.length) {
    if (inScan) {
      const next = bytes.indexOf(0xff, offset);
      scanHasData ||= next > offset;
      offset = next;
    }
    if (offset < 0 || bytes[offset++] !== 0xff) return null;
    while (bytes[offset] === 0xff) offset++;
    const marker = bytes[offset++];
    if (inScan) {
      if (marker === 0x00) scanHasData = true;
      if (marker === 0x00 || (marker >= 0xd0 && marker <= 0xd7)) continue;
      if (!scanHasData) return null;
      inScan = false;
    }
    if (marker === 0xd9) return seenScan ? dimensions : null;
    if (marker === undefined || marker < 0xc0 || (marker >= 0xd0 && marker <= 0xd8)) return null;
    if (offset + 2 > bytes.length) return null;
    const length = bytes.readUInt16BE(offset);
    if (length < 2 || offset + length > bytes.length) return null;
    if (marker === 0xc0 || marker === 0xc2) {
      if (dimensions || length < 11 || length !== 8 + 3 * bytes[offset + 7]) return null;
      dimensions = {width: bytes.readUInt16BE(offset + 5), height: bytes.readUInt16BE(offset + 3)};
      if (!dimensions.width || !dimensions.height) return null;
    } else if (marker === 0xda) {
      if (!dimensions || length < 8 || length !== 6 + 2 * bytes[offset + 2]) return null;
      seenScan = true;
      inScan = true;
      scanHasData = false;
    }
    offset += length;
  }
  return null;
}

function validatePosters(mergedItems) {
  const registeredPosterFiles = new Set();
  const posters = [];
  const videoItems = mergedItems.filter(item => item?.kind === 'video');
  for (const item of videoItems) {
    const label = 'poster for ' + String(item?.id || 'unknown');
    const declaredPoster = isNonEmptyString(item?.poster)
      ? String(item.poster)
      : (isNonEmptyString(item?.id) ? `posters/${item.id}-poster.jpg` : '');
    if (!declaredPoster) {
      fail(label + ': missing poster path');
      continue;
    }
    const relInsideLong = declaredPoster.replace(/^long\//, '');
    if (!/^(?:posters|storyboard)\/[a-z0-9-]+-poster\.jpg$/.test(relInsideLong)) {
      fail(label + ': invalid poster path ' + item.poster);
      continue;
    }
    const relativePath = 'apps/web/public/demo-media-long/' + relInsideLong;
    if (relInsideLong.startsWith('posters/')) registeredPosterFiles.add(path.basename(relInsideLong));
    const size = fileSize(relativePath);
    if (size === null) continue;
    if (size > LONG_MAX_FILE_BYTES) {
      fail(relativePath + ': exceeds ' + LONG_MAX_FILE_BYTES + ' bytes');
      continue;
    }
    let dimensions;
    try {
      dimensions = jpegDimensions(readFileSync(path.join(root, relativePath)));
    } catch (error) {
      fail(relativePath + ': cannot read JPEG (' + error.message + ')');
      continue;
    }
    if (!dimensions) {
      fail(relativePath + ': expected a valid baseline or progressive JPEG');
      continue;
    }
    const {width, height} = dimensions;
    if (width < POSTER_MIN_WIDTH || height < POSTER_MIN_HEIGHT) {
      fail(relativePath + ': JPEG is ' + width + 'x' + height + ', expected at least '
        + POSTER_MIN_WIDTH + 'x' + POSTER_MIN_HEIGHT);
    }
    posters.push({file: path.basename(relInsideLong), path: relInsideLong, width, height, bytes: size});
  }
  if (posters.length !== EXPECTED_VIDEO_POSTERS) {
    fail('validated long video poster count is ' + posters.length + ', expected ' + EXPECTED_VIDEO_POSTERS);
  }
  const postersDir = path.join(LONG_DIR, 'posters');
  try {
    for (const name of readdirSync(postersDir)) {
      if (!registeredPosterFiles.has(name)) {
        fail('apps/web/public/demo-media-long/posters/' + name + ': unregistered poster file');
      }
    }
  } catch {
    fail('apps/web/public/demo-media-long/posters: directory is missing');
  }
  return posters;
}

function isNonEmptyString(value) {
  return typeof value === 'string' && value.trim().length > 0;
}

function validateStreamSources(item, label) {
  if (!Array.isArray(item.stream_sources) || item.stream_sources.length === 0) {
    fail(label + ': stream_sources must be non-empty');
    return;
  }
  for (const source of item.stream_sources) {
    if (!source || !/^https:\/\//.test(String(source.url || '')) || !isNonEmptyString(source.type)) {
      fail(label + ': every stream source must use an HTTPS URL and declare a type');
    }
  }
}

function validateLongItem(item, label, {requireCaptionCues = false} = {}) {
  if (!item || !/^lc-[a-z0-9-]+$/.test(String(item.id || ''))) fail(label + ': invalid id');
  if (!isNonEmptyString(item.title_zh)) fail(label + ': title_zh is required');
  if (!(Number.isFinite(item.duration_ms) && item.duration_ms > 0)) fail(label + ': duration_ms must be positive');
  if (!isNonEmptyString(item.license)) fail(label + ': license is required');
  validateStreamSources(item, label);
  if (!Array.isArray(item.captions) || (requireCaptionCues && item.captions.length === 0)) {
    fail(label + ': captions must be a non-empty array');
  } else {
    for (const [index, track] of item.captions.entries()) {
      if (!isNonEmptyString(track?.lang) || !Array.isArray(track?.cues)) fail(label + '.captions[' + index + ']: invalid track');
      if (requireCaptionCues && (!Array.isArray(track?.cues) || track.cues.length === 0)) {
        fail(label + '.captions[' + index + ']: cues must be non-empty');
      }
    }
  }
}

function validateShortCatalog(catalog) {
  const result = {catalog_videos: 0, asset_count: 0, asset_bytes: 0, feature_short_works: 0, interview_audio: false};
  if (!catalog || catalog.schema !== 'pitayaflow.demo-media-catalog.v2' || !Array.isArray(catalog.videos)) {
    fail('apps/web/public/demo-media/catalog.json: invalid schema or videos array');
    return result;
  }
  result.catalog_videos = catalog.videos.length;
  const assets = new Set();
  const ids = new Set();
  const longIndex = readJson('apps/web/public/demo-media-long/index.json');
  const replacedLegacy = new Set(Array.isArray(longIndex?.items)
    ? longIndex.items.map(item => item?.legacy_demo_id).filter(Boolean)
    : []);

  for (const [index, video] of catalog.videos.entries()) {
    const label = 'apps/web/public/demo-media/catalog.json videos[' + index + ']';
    if (!isNonEmptyString(video?.video_id) || ids.has(video.video_id)) fail(label + ': video_id must be present and unique');
    ids.add(video?.video_id);
    if (!isNonEmptyString(video?.title)) fail(label + ': title is required');
    if (!(Number.isFinite(video?.duration_ms) && video.duration_ms > 0)) fail(label + ': duration_ms must be positive');
    for (const field of ['file', 'cover', 'keyframe_sprite']) {
      if (!video?.[field]) continue;
      const relativePath = 'apps/web/public/demo-media/' + video[field];
      assets.add(video[field]);
      const size = fileSize(relativePath);
      if (size !== null && size > SHORT_MAX_FILE_BYTES) fail(relativePath + ': exceeds ' + SHORT_MAX_FILE_BYTES + ' bytes');
    }
  }

  if (catalog.interview_audio?.file) {
    result.interview_audio = true;
    assets.add(catalog.interview_audio.file);
    const size = fileSize('apps/web/public/demo-media/' + catalog.interview_audio.file);
    if (size !== null && size > SHORT_MAX_FILE_BYTES) fail('apps/web/public/demo-media/' + catalog.interview_audio.file + ': exceeds ' + SHORT_MAX_FILE_BYTES + ' bytes');
  } else {
    fail('apps/web/public/demo-media/catalog.json: interview_audio.file is required');
  }

  result.feature_short_works = catalog.videos.filter(video =>
    !replacedLegacy.has(video.video_id) && video.video_id !== 'demo-video-blender-sintel').length;
  if (result.feature_short_works !== 8) fail('short work count is ' + result.feature_short_works + ', expected 8');

  const attribution = readJson('apps/web/public/demo-media/ATTRIBUTION.json');
  if (!attribution || !attribution.files || typeof attribution.files !== 'object') {
    fail('apps/web/public/demo-media/ATTRIBUTION.json: files map is required');
  }

  let actualBytes = 0;
  let actualCount = 0;
  let actualNames = [];
  try {
    actualNames = readdirSync(SHORT_DIR).filter(name => name !== 'catalog.json' && name !== 'ATTRIBUTION.json');
  } catch {
    fail('apps/web/public/demo-media: directory is missing');
  }
  for (const name of actualNames) {
    const relativePath = 'apps/web/public/demo-media/' + name;
    const size = fileSize(relativePath);
    if (size === null) continue;
    actualCount += 1;
    actualBytes += size;
    const suffix = path.extname(name).toLowerCase();
    if (!assets.has(name)) fail(relativePath + ': asset is not registered in catalog.json');
    if (!MEDIA_SUFFIXES.has(suffix) && !IMAGE_SUFFIXES.has(suffix)) fail(relativePath + ': unsupported asset suffix');
    if (size > SHORT_MAX_FILE_BYTES) fail(relativePath + ': exceeds ' + SHORT_MAX_FILE_BYTES + ' bytes');
    if (attribution?.files && !attribution.files[name]) fail(relativePath + ': missing attribution entry');
  }
  for (const name of assets) {
    if (!actualNames.includes(name)) fail('apps/web/public/demo-media/' + name + ': registered asset is missing');
  }
  if (actualCount !== assets.size) fail('short asset count is ' + actualCount + ', expected ' + assets.size);
  if (actualBytes > SHORT_MAX_TOTAL_BYTES) fail('apps/web/public/demo-media total exceeds ' + SHORT_MAX_TOTAL_BYTES + ' bytes');
  result.asset_count = actualCount;
  result.asset_bytes = actualBytes;
  return result;
}

function validateLongCatalog(index, extra) {
  const result = {core_items: 0, extra_items: 0, merged_items: 0, video_storyboards: 0, duration_ms: 0, bytes: 0,
    posters: []};
  if (!index || index.schema !== 'pitayaflow.long-demo-index.v1' || !Array.isArray(index.items)) {
    fail('apps/web/public/demo-media-long/index.json: invalid schema or items array');
    return result;
  }
  if (index.items.length !== 26) fail('core long item count is ' + index.items.length + ', expected 26');
  result.core_items = index.items.length;
  const coreIds = new Set();
  for (const [indexNumber, item] of index.items.entries()) {
    const label = 'apps/web/public/demo-media-long/index.json items[' + indexNumber + ']';
    validateLongItem(item, label);
    if (coreIds.has(item?.id)) fail(label + ': duplicate id');
    coreIds.add(item?.id);
    result.duration_ms += Number(item?.duration_ms) || 0;
  }

  if (!extra || extra.schema !== 'pitayaflow.long-demo-extra.v1' || !Array.isArray(extra.items)) {
    fail('apps/web/src/features/demo/longExtraCatalog.json: invalid schema or items array');
    return result;
  }
  if (extra.items.length !== 4) fail('extra long item count is ' + extra.items.length + ', expected 4');
  result.extra_items = extra.items.length;
  const ids = new Set(coreIds);
  for (const [indexNumber, item] of extra.items.entries()) {
    const label = 'apps/web/src/features/demo/longExtraCatalog.json items[' + indexNumber + ']';
    validateLongItem(item, label, {requireCaptionCues: true});
    if (item?.kind !== 'video') fail(label + ': kind must be video');
    if (ids.has(item?.id)) fail(label + ': id collides with the frozen core index');
    ids.add(item?.id);
    result.duration_ms += Number(item?.duration_ms) || 0;
    const expectedStoryboard = 'long/storyboard/' + item?.id + '-sb0.jpg';
    const pages = item?.storyboard?.pages;
    if (!Array.isArray(pages) || !pages.some(page => page?.src === expectedStoryboard)) {
      fail(label + ': missing ' + expectedStoryboard);
    }
    const storyboardPath = 'apps/web/public/demo-media-long/storyboard/' + item?.id + '-sb0.jpg';
    const storyboardSize = fileSize(storyboardPath);
    if (storyboardSize !== null && storyboardSize > LONG_MAX_FILE_BYTES) fail(storyboardPath + ': exceeds ' + LONG_MAX_FILE_BYTES + ' bytes');
  }

  const merged = [...index.items, ...extra.items];
  result.merged_items = merged.length;
  if (merged.length !== 30) fail('merged long item count is ' + merged.length + ', expected 30');
  result.posters = validatePosters(merged);
  for (const item of merged) {
    if (item?.kind === 'video' && item?.storyboard?.pages?.length) result.video_storyboards += 1;
    for (const page of item?.storyboard?.pages || []) {
      if (page?.src) fileSize('apps/web/public/demo-media-long/' + String(page.src).replace(/^long\//, ''));
    }
  }
  if (result.video_storyboards !== 26) fail('video storyboard count is ' + result.video_storyboards + ', expected 26');
  if (result.duration_ms <= 0) fail('merged long duration must be positive');

  let totalBytes = 0;
  let longFiles = [];
  try {
    const walk = directory => {
      for (const entry of readdirSync(directory, {withFileTypes: true})) {
        const absolute = path.join(directory, entry.name);
        if (entry.isDirectory()) walk(absolute);
        else if (entry.isFile()) longFiles.push(absolute);
        else fail(path.relative(root, absolute) + ': expected a regular file or directory');
      }
    };
    walk(LONG_DIR);
  } catch {
    fail('apps/web/public/demo-media-long: directory is missing');
  }
  for (const absolute of longFiles) {
    const relativePath = path.relative(root, absolute);
    const size = fileSize(relativePath);
    if (size === null) continue;
    totalBytes += size;
    const suffix = path.extname(absolute).toLowerCase();
    if (MEDIA_SUFFIXES.has(suffix)) fail(relativePath + ': large audio/video files are forbidden');
    if (size > LONG_MAX_FILE_BYTES) fail(relativePath + ': exceeds ' + LONG_MAX_FILE_BYTES + ' bytes');
  }
  if (totalBytes > LONG_MAX_TOTAL_BYTES) fail('demo-media-long total exceeds ' + LONG_MAX_TOTAL_BYTES + ' bytes');
  result.bytes = totalBytes;
  return result;
}

function validateLightFeedSummary(summary, shortCatalog, longIndex, extraCatalog) {
  const result = {bytes: 0, items: 0, history: 0};
  const relativePath = 'apps/web/src/features/demo/demoFeedSummary.json';
  const size = fileSize(relativePath);
  if (size === null) return result;
  result.bytes = size;
  if (size > LIGHT_FEED_MAX_BYTES) fail(relativePath + ': exceeds ' + LIGHT_FEED_MAX_BYTES + ' bytes');
  if (!summary || !Array.isArray(summary.items) || !Array.isArray(summary.history)) {
    fail(relativePath + ': items and history arrays are required');
    return result;
  }
  result.items = summary.items.length;
  result.history = summary.history.length;
  const expectedLong = [...(extraCatalog?.items || []), ...(longIndex?.items || [])]
    .map(item => ({video_id: item?.id, title: item?.title_zh}));
  const replacedLegacy = new Set(expectedLong.map(item => item.video_id && longIndex?.items?.find(source => source?.id === item.video_id)?.legacy_demo_id).filter(Boolean));
  const expectedShort = (shortCatalog?.videos || [])
    .filter(video => !replacedLegacy.has(video?.video_id) && video?.video_id !== 'demo-video-blender-sintel')
    .map(video => ({video_id: video?.video_id, title: video?.title}));
  const expected = [...expectedLong, ...expectedShort];
  if (expected.length !== 38) fail(relativePath + ': source showcase count is ' + expected.length + ', expected 38');
  if (summary.items.length !== expected.length) fail(relativePath + ': item count is ' + summary.items.length + ', expected ' + expected.length);

  const forbidden = new Set(['segments', 'comments', 'danmu', 'danmaku', 'captions', 'cues', 'transcript', 'assistant']);
  const visit = (value, label) => {
    if (!value || typeof value !== 'object') return;
    for (const [key, child] of Object.entries(value)) {
      if (forbidden.has(key)) fail(relativePath + ': forbidden heavy field ' + label + '.' + key);
      visit(child, label + '.' + key);
    }
  };
  visit(summary, 'root');

  for (let index = 0; index < expected.length; index += 1) {
    const actual = summary.items[index];
    const source = expected[index];
    const label = relativePath + ' items[' + index + ']';
    if (actual?.video_id !== source.video_id) fail(label + ': video_id does not match source order');
    if (actual?.title !== source.title) fail(label + ': title does not match source list');
    const cover = String(actual?.cover_url || '');
    const srcset = String(actual?.cover_srcset || '');
    if (cover.startsWith('/') || cover.includes('/PitayaFlow/')) fail(label + ': cover_url must be a relative media path');
    if (srcset.includes('/PitayaFlow/')) fail(label + ': cover_srcset must use a relative media path');
    if (cover) {
      const coverFile = 'apps/web/public/' + cover;
      const coverSize = fileSize(coverFile);
      if (coverSize === null) continue;
      let dimensions;
      try {
        dimensions = jpegDimensions(readFileSync(path.join(root, coverFile)));
      } catch {
        dimensions = null;
      }
      if (!dimensions) {
        fail(label + ': cover_url must point to a readable JPEG');
      } else {
        if (actual.cover_width !== dimensions.width || actual.cover_height !== dimensions.height) {
          fail(label + ': cover dimensions do not match JPEG ' + dimensions.width + 'x' + dimensions.height);
        }
        if (srcset !== cover + ' ' + dimensions.width + 'w') {
          fail(label + ': cover_srcset does not match the real JPEG width');
        }
      }
    } else if (srcset || actual?.cover_width != null || actual?.cover_height != null) {
      fail(label + ': media without a cover must not declare cover dimensions or srcset');
    }
  }
  return result;
}

const shortCatalog = readJson('apps/web/public/demo-media/catalog.json');
const longIndex = readJson('apps/web/public/demo-media-long/index.json');
const extraCatalog = readJson('apps/web/src/features/demo/longExtraCatalog.json');
const lightFeedSummary = readJson('apps/web/src/features/demo/demoFeedSummary.json');
const short = validateShortCatalog(shortCatalog);
const long = validateLongCatalog(longIndex, extraCatalog);
const lightFeed = validateLightFeedSummary(lightFeedSummary, shortCatalog, longIndex, extraCatalog);
const summary = {
  ok: errors.length === 0,
  short,
  long: {
    ...long,
    duration_hours: Number((long.duration_ms / 3_600_000).toFixed(1)),
  },
  works: {
    complete_long: long.merged_items,
    feature_shorts: short.feature_short_works,
    total_showcase_works: long.merged_items + short.feature_short_works,
  },
  light_feed: lightFeed,
  limits: {
    short_max_file_bytes: SHORT_MAX_FILE_BYTES,
    short_max_total_bytes: SHORT_MAX_TOTAL_BYTES,
    long_max_total_bytes: LONG_MAX_TOTAL_BYTES,
    light_feed_max_bytes: LIGHT_FEED_MAX_BYTES,
  },
  errors,
};
console.log(JSON.stringify(summary, null, 2));
if (errors.length) process.exitCode = 1;
