import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = createRequire(resolve(process.env.PLAYWRIGHT_NODE_DIR ?? process.cwd(), 'resolver.js'))('playwright');
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM, headless: process.env.HEADED !== '1' });
const page = await browser.newPage({
  viewport: { width: 1280, height: 800 },
  screen: { width: 1280, height: 800 },
  deviceScaleFactor: 2
});
const errors = [];
page.on('pageerror', error => errors.push(error.message));

const calibrationKey = 'dronecv.forest-motion.50m.v1';
const stillMs = 10_000;
const fields = ['center_x', 'center_y', 'width', 'height'];
const routeControls = {
  'left-right': [[0.25, -0.10, 1], [0.50, 0, 1], [0.75, 0.10, 1], [1, 0, 1]],
  'sharp-turn': [[0.3625, -0.10, 1], [0.4125, -0.064, 1], [0.70625, 0.10, 1], [1, 0, 1]],
  'approach-sideways': [[0.25, 0, 1 + 0.65 * 2 / 3], [0.375, 0, 1.65], [0.75, 0.072, 1.65], [1, 0.12, 1.65]]
};
const backgroundFiles = {
  'forest-belt': 'forest_belt_solomakhin.jpg',
  'full-photo': 'forest_40_let_pobedy_full_v1.jpg'
};
const within = (actual, expected, epsilon = 0.00005) =>
  assert.ok(Math.abs(actual - expected) <= epsilon, `${actual} differs from ${expected}`);

async function frame() {
  return page.evaluate(() => {
    const bg = document.querySelector('#forest').getBoundingClientRect();
    const image = document.querySelector('#silhouette');
    const sprite = image.getBoundingClientRect();
    const pixelX = sprite.width / image.naturalWidth;
    const pixelY = sprite.height / image.naturalHeight;
    return {
      center_x: (sprite.x - bg.x + (40 + 1297) / 2 * pixelX) / bg.width,
      center_y: (sprite.y - bg.y + (39 + 889) / 2 * pixelY) / bg.height,
      width: (1297 - 40) * pixelX / bg.width,
      height: (889 - 39) * pixelY / bg.height
    };
  });
}

async function play(motionMs, controls) {
  const started = await page.evaluate(() => performance.now());
  await page.keyboard.press('Space');
  const observations = [];
  const checkpoints = [1, 9500, stillMs, ...controls.map(([phase]) =>
    stillMs + Math.round(motionMs * phase) + 25)];
  let previous = 0;
  for (const time of checkpoints) {
    await page.clock.runFor(time - previous);
    previous = time;
    observations.push({ time_ms: await page.evaluate(start => performance.now() - start, started), ...await frame() });
  }
  return observations;
}

async function readExport() {
  const downloadPromise = page.waitForEvent('download');
  await page.click('#export');
  const download = await downloadPromise;
  return { download, report: JSON.parse(await readFile(await download.path(), 'utf8')) };
}

function checkReport(report, route, background, motionMs, replay, start) {
  assert.equal(report.schema, 'dronecv-forest-motion-1');
  assert.equal(report.background.id, background);
  assert.ok(report.background.file.endsWith(backgroundFiles[background]));
  assert.equal(report.route.id, route);
  assert.equal(report.route.still_ms, stillMs);
  assert.equal(report.route.motion_ms, motionMs);
  assert.match(report.route.tempo, new RegExp(`^${motionMs / 1000} с`));
  assert.equal(report.scene.coordinates, 'visible_background_fractions');
  assert.equal(report.calibration.ruler_cm, 10);
  assert.equal(report.calibration.camera_to_screen_cm, 50);
  within(report.background.crop.width, background === 'forest-belt' ? (4 / 3) / (1280 / 890) : 1);
  within(report.background.crop.height, 1);
  const { samples } = report;
  assert.equal(samples[0].time_ms, 0);
  assert.equal(report.route.actual_total_ms, samples.at(-1).time_ms);
  assert.ok(report.route.actual_total_ms >= stillMs + motionMs && report.route.actual_total_ms < stillMs + motionMs + 25);
  assert.equal(report.route.first_motion_frame_ms, samples.find(sample => sample.time_ms > stillMs).time_ms);
  assert.equal(report.route.actual_motion_ms, report.route.actual_total_ms - report.route.first_motion_frame_ms);
  within(report.route.actual_motion_ms, motionMs, 17);
  const maxHorizontalSpeed = 0.000045 * 16_000 / motionMs;
  for (const [index, item] of samples.entries()) {
    if (index) {
      const previous = samples[index - 1];
      assert.ok(item.time_ms > previous.time_ms);
      assert.ok(Math.abs(item.center_x - previous.center_x) <=
        (item.time_ms - previous.time_ms) * maxHorizontalSpeed + 0.00001, 'horizontal jump');
    }
    assert.ok(item.center_x - item.width / 2 >= 0 && item.center_x + item.width / 2 <= 1);
    assert.ok(item.center_y - item.height / 2 >= 0 && item.center_y + item.height / 2 <= 1);
    if (item.time_ms <= stillMs) for (const name of fields) within(item[name], start[name]);
  }
  for (const box of replay) {
    const item = samples.findLast(sample => sample.time_ms <= box.time_ms + 0.0001);
    for (const name of fields) within(box[name], item[name]);
  }

  const initial = samples[0];
  for (const [phase, x, scale] of routeControls[route]) {
    const time = stillMs + phase * motionMs;
    const sample = phase === 1 ? samples.at(-1) : samples.findLast(item => item.time_ms <= time);
    within(sample.center_x, initial.center_x + x, 0.0031);
    within(sample.width / initial.width, scale, 0.0071);
  }
  if (route === 'sharp-turn') {
    const turn = samples.reduce((leftmost, sample) => sample.center_x < leftmost.center_x ? sample : leftmost);
    within(turn.time_ms, stillMs + 0.3625 * motionMs, 17);
    return turn.time_ms;
  }
}

try {
  await page.goto(pathToFileURL(resolve(process.argv[2] ?? 'lab/monitor_test', 'forest-motion.html')).href);
  await page.locator('#lock:enabled').waitFor();
  assert.equal(await page.locator('#background-choice').inputValue(), 'forest-belt');
  assert.equal(await page.locator('#route-choice').inputValue(), 'left-right');
  assert.equal(await page.locator('#tempo-choice').inputValue(), '16000');
  assert.equal(await page.locator('#fullscreen').isDisabled(), true);
  assert.equal(await page.locator('#export').isDisabled(), true);
  await page.fill('#ruler-cm', '10');
  await page.fill('#distance-cm', '50');
  await page.fill('#start-x', '3');
  await page.click('#lock');
  assert.equal(await page.locator('#fullscreen').isDisabled(), true);
  await page.fill('#start-x', '56');
  await page.click('#lock');
  assert.equal(await page.locator('#distance-cm').isDisabled(), true);

  const saved = await page.evaluate(key => localStorage.getItem(key), calibrationKey);
  assert.equal(JSON.parse(saved).mmPerCssPx, 0.25);
  const width = await page.evaluate(() => {
    const photo = DroneReferences.profiles.flatMap(profile => profile.photos)
      .find(photo => photo.id === 'cabinet_img_2711_archive_v4');
    const { from, to, status, real_mm, projected_mm } = photo.review_segment;
    const projectedMm = status === 'modelled_approximate' ? projected_mm : real_mm;
    return photo.width * (projectedMm * 0.5 / 50) / (Math.hypot(to[0] - from[0], to[1] - from[1]) * 0.25);
  });
  await page.clock.install();
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 1000));

  for (const [route, controls] of Object.entries(routeControls)) {
    await page.selectOption('#route-choice', route);
    let startForRoute;
    for (const motionMs of [16_000, 8_000, 4_000]) {
      await page.selectOption('#tempo-choice', String(motionMs));
      for (const [background, file] of Object.entries(backgroundFiles)) {
        await page.selectOption('#background-choice', background);
        await page.locator('#background').evaluate(img => img.decode());
        assert.equal(await page.locator('#route-choice').inputValue(), route);
        assert.equal(await page.locator('#tempo-choice').inputValue(), String(motionMs));
        assert.equal(await page.evaluate(key => localStorage.getItem(key), calibrationKey), saved);
        await page.click('#fullscreen');
        await page.waitForFunction(expectedWidth => document.fullscreenElement?.id === 'scene' &&
          Math.abs(document.querySelector('#silhouette').getBoundingClientRect().width - expectedWidth) < 0.02,
          width, { polling: 25 });
        const clean = await page.evaluate(() => ({
          cursor: getComputedStyle(document.querySelector('#forest')).cursor,
          images: [...document.fullscreenElement.querySelectorAll('img')].map(img => img.src.split('/').at(-1)),
          text: document.fullscreenElement.textContent.trim()
        }));
        assert.deepEqual(clean, { cursor: 'none', images: [file, 'IMG_2711_clean_v4_crop.png'], text: '' });
        const start = await frame();
        within(start.center_x, 0.56, 0.0002);
        within(start.center_y, 0.34);
        if (startForRoute) assert.deepEqual(start, startForRoute);
        startForRoute = start;

        const first = await play(motionMs, controls);
        await page.keyboard.press('KeyR');
        assert.deepEqual(await frame(), start);
        const replay = await play(motionMs, controls);
        for (const [index, box] of replay.entries()) {
          for (const name of fields) within(box[name], first[index][name], 0.0031);
        }
        await page.evaluate(() => document.exitFullscreen());
        const { download, report } = await readExport();
        const turn = checkReport(report, route, background, motionMs, replay, start);
        if (route === 'sharp-turn' && background === 'forest-belt' && process.env.EXAMPLE_DIR && motionMs !== 8000) {
          await download.saveAs(resolve(process.env.EXAMPLE_DIR, `forest-motion-sharp-turn-${motionMs / 1000}s.json`));
        }
        console.log(`OK: ${background} / ${route} / ${motionMs / 1000}s, ${report.samples.length} samples` +
          (turn !== undefined ? `, turn at ${turn.toFixed(1)} ms` : ''));
      }
    }
  }

  await page.reload();
  await page.locator('#fullscreen:enabled').waitFor();
  assert.equal(await page.locator('#distance-cm').inputValue(), '50');
  assert.equal(await page.locator('#distance-cm').isDisabled(), true);
  assert.equal(await page.locator('#route-choice').inputValue(), 'approach-sideways');
  assert.equal(await page.locator('#background-choice').inputValue(), 'full-photo');
  assert.equal(await page.locator('#tempo-choice').inputValue(), '4000');
  await page.click('#edit');
  await page.fill('#start-x', '88');
  await page.selectOption('#route-choice', 'left-right');
  await page.click('#lock');
  assert.equal(await page.locator('#fullscreen').isEnabled(), true);
  await page.selectOption('#route-choice', 'approach-sideways');
  assert.equal(await page.locator('#fullscreen').isDisabled(), true);
  assert.equal(await page.locator('#start-x').inputValue(), '88');
  assert.equal(await page.locator('#distance-cm').inputValue(), '50');
  assert.deepEqual(errors, []);
  console.log('OK: 18 combinations, fullscreen, repeat, visible bounds, tempo & export, reload');
} finally {
  await browser.close();
}
