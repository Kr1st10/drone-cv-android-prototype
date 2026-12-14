// Actual formula and tab geometry with synthetic, explicitly verified axes; no CV/physical acceptance.
import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
const ctx = vm.createContext({});
vm.runInContext(fs.readFileSync(new URL('../pilot-comparison.js', import.meta.url), 'utf8'), ctx);
vm.runInContext(fs.readFileSync(new URL('../reference_drones.js', import.meta.url), 'utf8'), ctx);
const { profiles, measure, estimate, reviewSegmentLength } = ctx.DroneReferences;
const html = fs.readFileSync(new URL('../gallery.html', import.meta.url), 'utf8');
const script = html.match(/<script>\s*([\s\S]*?)<\/script>/)[1];
for (const name of ['positive', 'equivalentDistance', 'validBounds', 'physicalWidth']) {
  const start = script.indexOf(`function ${name}(`), end = script.indexOf('\nfunction ', start + 1);
  vm.runInContext(script.slice(start, end), ctx);
}
const geometry = { physicalWidth: ctx.physicalWidth, equivalentDistance: ctx.equivalentDistance };
if (process.argv.includes('--paired-photos')) {
  console.log(JSON.stringify(profiles[0].photos.filter(p => p.variants)));
  process.exit(0);
}
if (process.argv.includes('--cabinet-photos')) {
  console.log(JSON.stringify(profiles[0].photos.filter(p => p.geometry_revision && !p.variants)));
  process.exit(0);
}
if (process.argv.includes('--segment-oracle')) {
  const cases = JSON.parse(fs.readFileSync(0, 'utf8'));
  console.log(JSON.stringify(cases.map(c => reviewSegmentLength(profiles.find(p => p.id === 'skydroid_mx330t').photos[0], c.render, c.mm_per_css_px))));
  process.exit(0);
}
if (process.argv.includes('--estimate-oracle')) {
  const cases = JSON.parse(fs.readFileSync(0, 'utf8'));
  console.log(JSON.stringify(cases.map(c => estimate(profiles.find(p => p.id === c.model_id), c.render, c.distance_cm, c.mm_per_css_px, geometry))));
  process.exit(0);
}
if (process.argv.includes('--oracle')) {
  const cases = JSON.parse(fs.readFileSync(0, 'utf8'));
  console.log(JSON.stringify(cases.map(c => measure(c.profile, c.render, c.distance_cm, c.mm_per_css_px, geometry))));
  process.exit(0);
}
assert.deepEqual(Array.from(profiles.filter(p => !p.measurements_mm), p => Array.from(p.dimensions_mm)), [[578.5, 528.7, 80.5], [590, 530, 200], [500, 419, 60]]);
assert.equal(new Set(profiles.map(p => p.id)).size, 5);
for (const p of profiles) {
  if (!p.measurements_mm) assert.match(p.source, /^https:\/\//);
  assert.equal(p.photos.length, p.id === 'cabinet_reference' ? 11 : p.id === 'cabinet_payload' ? 4 : 3);
  assert.equal(new Set(p.photos.map(photo => photo.id)).size, p.photos.length);
  for (const photo of p.photos) {
    assert.equal(photo.axis, null); // no verified physical segment was supplied for these real pictures
    assert.equal(measure(p, { photo_id: photo.id, width: photo.width, height: photo.height, scale: 1, visible: true }, 150, 0.25, geometry).equivalent_distance_m, null);
    if (photo.file) assert.ok(fs.existsSync(new URL('../' + photo.file, import.meta.url)));
  }
}
assert.equal(profiles.flatMap(p => p.photos).filter(p => p.file).length, 21);
const profile = { photos: [{ id: 'fixture', file: 'TEST ONLY', width: 1000, height: 500, bounds_px: [100, 50, 400, 200],
  model_confirmed: true, projection_confirmed: true,
  axis: { from: [100, 100], to: [400, 100], real_cm: 57.85, source: 'SYNTHETIC axis — not a real photograph' } }] };
const render = { width: 1000, height: 500, scale: 57.85 / (300 * 0.25), visible: true };
const calc = (p = profile, r = render, d = 150, k = 0.25) => measure(p, r, d, k, geometry);
assert.ok(Math.abs(calc().display_width_cm - 5.785) < 1e-12);
assert.equal(calc().equivalent_distance_m, 15);
assert.equal(calc(profile, { ...render, scale: render.scale / 2 }).equivalent_distance_m, 30);
assert.equal(calc(profile, render, 300).equivalent_distance_m, 30);
// Actual annotated axis, not file width or even bbox width: a vertical axis has its own physical size.
const vertical = structuredClone(profile);
vertical.photos[0].axis = { from: [200, 50], to: [200, 200], real_cm: 28.925, source: 'TEST' };
assert.equal(calc(vertical).equivalent_distance_m, 15);
for (const bad of [null, 0, -1, NaN, Infinity, '0.25']) {
  assert.equal(calc(profile, render, 150, bad).equivalent_distance_m, null);
  assert.equal(calc(profile, render, bad).equivalent_distance_m, null);
}
for (const patch of [{ visible: false }, { width: 900 }, { height: 400 }, { scale: 0 }, { scale: Infinity }]) {
  assert.equal(calc(profile, { ...render, ...patch }).equivalent_distance_m, null);
}
for (const patch of [{ file: null }, { object_complete: false }, { model_confirmed: false }, { projection_confirmed: false }, { bounds_px: null },
  { bounds_px: [-1, 0, 400, 200] }, { axis: null }, { axis: { ...profile.photos[0].axis, real_cm: null } },
  { axis: { ...profile.photos[0].axis, source: '' } }, { axis: { ...profile.photos[0].axis, from: [0, 100] } },
  { axis: { ...profile.photos[0].axis, to: [100, 100] } }]) {
  assert.equal(calc({ photos: [{ ...profile.photos[0], ...patch }] }).equivalent_distance_m, null);
}
assert.equal(calc(profile, { ...render, photo_id: 'missing' }).equivalent_distance_m, null);
console.log('Reference profiles, verified-axis formula (15 m), scale, distance and unavailable geometry: OK');

// Production images now yield labelled estimates only; strict geometry above is still unavailable.
for (const profile of profiles) for (const p of profile.photos) {
  const r = { photo_id: p.id, width: p.width, height: p.height, scale: 1, visible: true };
  const e = estimate(profile, r, 150, 0.25, geometry);
  if (!p.file) { assert.equal(e.equivalent_distance_m, null); continue; }
  if (p.object_complete === false) {
    assert.equal(e.equivalent_distance_m, null);
    assert.equal(e.assumed_extent_mm, null);
    assert.match(e.assumption, /не приравнивается полному габариту/);
    assert.ok(e.display_width_cm > 0);
    continue;
  }
  assert.ok(e.equivalent_distance_m > 0);
  assert.ok(e.assumption);
  assert.equal(e.display_width_cm, (p.bounds_px[2] - p.bounds_px[0]) * 0.25 / 10);
  assert.equal(estimate(profile, { ...r, scale: 0.5 }, 150, 0.25, geometry).equivalent_distance_m, e.equivalent_distance_m * 2);
  assert.equal(estimate(profile, r, 300, 0.25, geometry).equivalent_distance_m, e.equivalent_distance_m * 2);
  if (p.object_complete === false) assert.match(e.assumption, /Исходник обрезан/);
  for (const bad of [null, 0, -1, NaN, Infinity, '0.25']) {
    assert.equal(estimate(profile, r, 150, bad, geometry).equivalent_distance_m, null);
    assert.equal(estimate(profile, r, bad, 0.25, geometry).equivalent_distance_m, null);
  }
  for (const patch of [{ visible: false }, { width: 900 }, { height: 400 }, { scale: 0 }, { scale: Infinity }, { photo_id: 'missing' }]) {
    assert.equal(estimate(profile, { ...r, ...patch }, 150, 0.25, geometry).equivalent_distance_m, null);
  }
}
console.log('Local geometry: three estimates, three cropped-image refusals, scale, distance and strict isolation: OK');

const candidate = profiles.find(p => p.id === 'skydroid_mx330t').photos[0];
assert.equal(candidate.review_segment.status, 'unconfirmed');
assert.equal(candidate.axis, null); // visible motor points do not prove a 430mm axis
const candidateRender = { width: 416, height: 416, scale: 1, visible: true };
const lengthMm = reviewSegmentLength(candidate, candidateRender, 0.25);
assert.ok(Math.abs(lengthMm - 46.12618562248684) < 1e-9);
assert.equal(reviewSegmentLength(candidate, { ...candidateRender, scale: 0.5 }, 0.25), lengthMm / 2);
for (const patch of [{ visible: false }, { width: 800 }, { height: 800 }, { scale: 0 }]) {
  assert.equal(reviewSegmentLength(candidate, { ...candidateRender, ...patch }, 0.25), null);
}
for (const k of [null, -1, 0, NaN, Infinity]) assert.equal(reviewSegmentLength(candidate, candidateRender, k), null);

// Exact unit acceptance independently specified by the task: 50cm, 50cm, 2.5mm -> 100m.
assert.equal(geometry.equivalentDistance(50, 50, 2.5), 100);
assert.equal(profiles[0].id, 'cabinet_reference');
const cabinet = profiles[0];
assert.deepEqual(JSON.parse(JSON.stringify(cabinet.measurements_mm)), {
  span_transverse: 580, span_longitudinal: 530, motor_transverse: 325, motor_longitudinal: 275,
  motor_diagonal: 428, propeller_radius: 126, height_without_propellers: 60, height_with_propellers: 70
});
const expected = {
  front: { extent: 325, status: 'measured', sourceLength: Math.hypot(2248, 32) },
  top: { extent: 428, status: 'measured', sourceLength: Math.hypot(2131, 1771) },
  oblique_candidate: { extent: 676.2640687119285, status: 'preliminary', sourceLength: 3506 }
};
for (const p of cabinet.photos.filter(photo => !photo.geometry_revision)) {
  assert.ok(fs.existsSync(new URL('../' + p.source, import.meta.url)));
  const { extent, status, sourceLength } = expected[p.view];
  const r = { photo_id: p.id, width: p.width, height: p.height, scale: 0.2, visible: true };
  // Trial pixels = original pixels / 4; 0.2 CSS px per trial px, 0.25 mm per CSS px.
  const displayMm = sourceLength / 80;
  const result = estimate(cabinet, r, 500, 0.25, geometry);
  assert.equal(result.geometry_status, status);
  assert.ok(Math.abs(result.assumed_extent_mm - extent) < 1e-9);
  assert.ok(Math.abs(result.display_axis_cm - displayMm / 10) < 1e-9);
  assert.ok(Math.abs(result.equivalent_distance_m - 5 * extent / displayMm) < 1e-9);
  assert.notEqual(result.display_axis_cm, result.display_width_cm);
}


// Fixed answers from the audit. Screen lengths assume 4.34 m to the monitor and 100 m equivalent.
for (const [number, physical, projection, screenMm, yaw, elevation] of [
  [2704, 428, 428, 18.5752, null, 90],
  [2751, 325, 325, 14.105, 0, 0],
  [2755, 428, 426.62077969, 18.51534183855918, 45, 15],
  [2711, 428, 427.26143172, 18.543146136600182, 45, 45]
]) {
  const p = cabinet.photos.find(photo => photo.id === 'cabinet_img_' + number + '_v2');
  const segment = p.review_segment;
  assert.equal(p.geometry_revision, 'cabinet_motor_geometry_v2');
  assert.equal(p.projection_confirmed, false);
  assert.equal(p.operator_angles_deg.yaw, yaw);
  assert.equal(p.operator_angles_deg.elevation, elevation);
  assert.equal(segment.physical_mm, physical);
  assert.ok(Math.abs(segment.projected_mm - projection) < 2e-9);
  const assetLength = Math.hypot(segment.to[0] - segment.from[0], segment.to[1] - segment.from[1]);
  const render = { photo_id: p.id, width: p.width, height: p.height, scale: screenMm / (assetLength * 0.25), visible: true };
  const result = estimate(cabinet, render, 434, 0.25, geometry);
  assert.equal(result.geometry_status, 'modelled_approximate');
  assert.equal(result.assumed_extent_mm, segment.projected_mm);
  assert.ok(Math.abs(result.display_axis_cm - screenMm / 10) < 1e-12);
  assert.ok(Math.abs(result.equivalent_distance_m - 100) < 1e-9);
  assert.ok(Math.abs(estimate(cabinet, { ...render, scale: render.scale * 2 }, 434, 0.25, geometry).equivalent_distance_m - 50) < 1e-9);
  assert.equal(measure(cabinet, render, 434, 0.25, geometry).equivalent_distance_m, null);
}


for (const paired of cabinet.photos.filter(photo => photo.variants)) {
  const original = cabinet.photos.find(photo => photo.id === paired.id.replace('_archive_v4', '_v2'));
  assert.notEqual(paired.id, original.id);
  assert.equal(paired.geometry_revision, original.geometry_revision);
  assert.equal(paired.review_segment.projected_mm, original.review_segment.projected_mm);
  assert.equal(paired.review_segment.physical_mm, original.review_segment.physical_mm);
  assert.equal(paired.projection_confirmed, false);
  for (const [i, name] of ['from', 'to'].entries()) {
    const point = paired.source_points_px[i];
    assert.deepEqual(Array.from(paired.review_segment[name]), Array.from(point, (coordinate, j) => coordinate - paired.crop_px[j]));
  }
}
