import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const { chromium } = createRequire(resolve(process.env.PLAYWRIGHT_NODE_DIR ?? process.cwd(), 'resolver.js'))('playwright');
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM, headless: true });
const page = await browser.newPage({ viewport: { width: 1280, height: 900 }, screen: { width: 1280, height: 900 } });
const open = file => page.goto(pathToFileURL(resolve(process.argv[2] ?? 'lab/monitor_test', file)).href);
const photos = [
  [2751, Math.hypot(487, 3), 325],
  [2704, Math.hypot(765, 635), 428],
  [2755, Math.hypot(558, 10), 426.62077969],
  [2711, Math.hypot(648, 108), 427.26143172]
];
const id = number => `cabinet_payload_${number}_v1`;
const errors = [];
page.on('pageerror', error => errors.push(error.message));
const within = (actual, expected, epsilon = 0.02) =>
  assert.ok(Math.abs(actual - expected) < epsilon, `Expected ${expected}, got ${actual}`);

try {
  await open('gallery.html');
  await page.click('[data-section=reference]');
  assert.equal(await page.inputValue('#referenceDrone'), 'cabinet_reference');
  assert.equal(await page.locator('#referencePhotoSelect option').count(), 11);
  await page.click('#screenCalibBtn');
  await page.fill('#screenLineCm', '10');
  await page.click('#applyScreenCalib');
  await page.keyboard.press('Escape');
  await page.fill('#distance', '434');
  await page.selectOption('#referenceDrone', 'cabinet_payload');
  assert.equal(await page.locator('#referencePhotoSelect option').count(), 4);
  await page.selectOption('#referenceBackground', 'neutral');
  for (const [number, pixels, projected] of photos) {
    await page.selectOption('#referencePhotoSelect', id(number));
    await page.waitForFunction(photo => referenceTab.snapshot().photo_id === photo &&
      referenceTab.snapshot().load_state === 'ready', id(number));
    assert.equal(await page.inputValue('#referenceVariant'), 'clean');
    assert.equal(await page.locator('#referenceVariant option[value=original]').evaluate(option => option.disabled), true);
    await page.fill('#referenceTarget', '100');
    await page.click('#referenceApplyTarget');
    const before = await page.evaluate(() => referenceTab.snapshot());
    const mm = pixels * before.css_px_per_asset_px * before.mm_per_css_px;
    within(mm, projected * 4.34 / 100);
    within(before.review_segment_display_mm, mm, 0.002);
    console.log(`OK: ${id(number)} / gallery, A–B ${before.review_segment_display_mm.toFixed(3)} mm at 100 m`);
    within(before.equivalent_distance_m, 100, 0.2);
    await page.selectOption('#referenceBackground', 'forest_40_let_pobedy_full_v1');
    const forest = await page.evaluate(() => referenceTab.snapshot());
    assert.equal(forest.review_segment_display_mm, before.review_segment_display_mm);
    assert.equal(forest.asset_id, before.asset_id);
    await page.selectOption('#referenceBackground', 'neutral');
  }

  await page.selectOption('#referencePhotoSelect', id(2751));
  await page.waitForFunction(() => referenceTab.snapshot().load_state === 'ready');
  await page.fill('#referenceTarget', '100');
  await page.click('#referenceApplyTarget');
  await page.click('#referenceTrial');
  await page.waitForFunction(() => referenceTab.snapshot().trial_phase === 'active');
  await page.locator('#referenceViewport').click({ position: { x: 15, y: 15 } });
  assert.match(await page.textContent('#referenceTrialSequence'), /^1\/8/);
  await page.click('#referenceTrialNext');
  await page.waitForFunction(photoId => referenceTab.snapshot().photo_id === photoId, id(2704));
  const next = await page.evaluate(() => referenceTab.snapshot());
  within(next.review_segment_display_mm, 428 * 4.34 / 100);
  await page.evaluate(() => document.exitFullscreen());

  await open('forest-motion.html');
  await page.locator('#lock:enabled').waitFor();
  assert.equal(await page.inputValue('#silhouette-choice'), 'cabinet_img_2711_archive_v4');
  assert.equal(await page.locator('#silhouette-choice option').count(), 5);
  await page.fill('#ruler-cm', '10');
  await page.fill('#distance-cm', '434');
  await page.click('#lock');
  await page.selectOption('#tempo-choice', '4000');
  await page.clock.install();
  await page.clock.pauseAt(await page.evaluate(() => Date.now() + 1000));
  for (const [number, pixels, projected] of photos) {
    await page.selectOption('#silhouette-choice', id(number));
    await page.locator('#fullscreen:enabled').waitFor();
    assert.equal(await page.inputValue('#distance-cm'), '434');
    assert.equal(await page.inputValue('#start-x'), '56');
    await page.click('#fullscreen');
    await page.waitForFunction(({ pixels, projected }) => {
      if (document.fullscreenElement?.id !== 'scene') return false;
      const img = document.querySelector('#silhouette');
      const scale = img.getBoundingClientRect().width / img.naturalWidth;
      return Math.abs(pixels * scale * 0.25 - projected * 4.34 / 50) < 0.02;
    }, { pixels, projected }, { polling: 25 });
    const scale = await page.locator('#silhouette').evaluate(img => img.getBoundingClientRect().width / img.naturalWidth);
    const rulerWidth = await page.locator('#ruler').evaluate(el => el.getBoundingClientRect().width);
    const mm = pixels * scale * 100 / rulerWidth;
    within(mm, projected * 4.34 / 50);
    await page.keyboard.press('Space');
    await page.clock.runFor(14_050);
    await page.evaluate(() => document.exitFullscreen());
    const downloaded = page.waitForEvent('download');
    await page.click('#export');
    const report = JSON.parse(await readFile(await (await downloaded).path(), 'utf8'));
    assert.equal(report.silhouette.photo_id, id(number));
    assert.equal(report.calibration.initial_equivalent_distance_m, 50);
    within(report.silhouette.initial_segment_display_mm, mm);
    within(report.samples[0].center_x, 0.56);
    assert.ok(report.samples.some(sample => sample.center_x < 0.48));
    assert.ok(report.samples.some(sample => sample.center_x > 0.64));
    console.log(`OK: ${id(number)} / movement, A–B ${mm.toFixed(3)} mm at 50 m`);
  }
  await page.reload();
  await page.locator('#fullscreen:enabled').waitFor();
  assert.equal(await page.inputValue('#silhouette-choice'), id(2711));
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
