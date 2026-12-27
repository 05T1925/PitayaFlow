// PF-OPS-JOURNEY-01 J1: the journey's Chromium arguments are assembled in one pure function.
// Run: node --test scripts/journey-args.test.mjs
import test from 'node:test';
import assert from 'node:assert/strict';
import {existsSync, readFileSync} from 'node:fs';
import {BASE_CHROME_ARGS, journeyChromeArgs} from './journey-args.mjs';

const LOCAL_WINDOWS = '--disable-gpu --disable-features=RendererCodeIntegrity';

test('without PF_JOURNEY_CHROME_ARGS the arguments are exactly --no-sandbox, as before', () => {
  assert.deepEqual(journeyChromeArgs({}), ['--no-sandbox']);
  assert.deepEqual(journeyChromeArgs({PF_JOURNEY_CHROME_ARGS: ''}), ['--no-sandbox']);
  assert.deepEqual(journeyChromeArgs({PF_JOURNEY_CHROME_ARGS: ' \t\n '}), ['--no-sandbox']);
});

test('the local Windows value appends both flags once, after --no-sandbox', () => {
  const args = journeyChromeArgs({PF_JOURNEY_CHROME_ARGS: LOCAL_WINDOWS});
  assert.deepEqual(args, ['--no-sandbox', '--disable-gpu', '--disable-features=RendererCodeIntegrity']);
  assert.equal(new Set(args).size, args.length);
});

test('repeated or already-present flags are not duplicated and extra whitespace is ignored', () => {
  const args = journeyChromeArgs({PF_JOURNEY_CHROME_ARGS: ' --no-sandbox\t--disable-gpu  --disable-gpu\n--disable-features=RendererCodeIntegrity '});
  assert.deepEqual(args, ['--no-sandbox', '--disable-gpu', '--disable-features=RendererCodeIntegrity']);
});

test('the default reads process.env and a returned list never changes the shared default', () => {
  const saved = process.env.PF_JOURNEY_CHROME_ARGS;
  try {
    process.env.PF_JOURNEY_CHROME_ARGS = LOCAL_WINDOWS;
    assert.deepEqual(journeyChromeArgs(), ['--no-sandbox', '--disable-gpu', '--disable-features=RendererCodeIntegrity']);
    delete process.env.PF_JOURNEY_CHROME_ARGS;
    const args = journeyChromeArgs();
    assert.deepEqual(args, ['--no-sandbox']);
    args.push('--mutated');
  } finally {
    if (saved === undefined) delete process.env.PF_JOURNEY_CHROME_ARGS;
    else process.env.PF_JOURNEY_CHROME_ARGS = saved;
  }
  assert.ok(Object.isFrozen(BASE_CHROME_ARGS));
  assert.deepEqual([...BASE_CHROME_ARGS], ['--no-sandbox']);
});

test('journey.mjs launches Chromium with these arguments instead of a hard-coded list and documents the variable', t => {
  const journeyUrl = new URL('./journey.mjs', import.meta.url);
  if (!existsSync(journeyUrl)) {
    t.skip('private journey.mjs script not present in public export');
    return;
  }
  const source = readFileSync(journeyUrl, 'utf8');
  assert.match(source, /import \{journeyChromeArgs\} from '\.\/journey-args\.mjs';/);
  assert.match(source, /chromium\.launch\(\{executablePath: chromePath, args: journeyChromeArgs\(\)\}\)/);
  assert.doesNotMatch(source, /args: \['--no-sandbox'\]/);
  assert.match(source, /PF_JOURNEY_CHROME_ARGS="--disable-gpu --disable-features=RendererCodeIntegrity"/);
});
