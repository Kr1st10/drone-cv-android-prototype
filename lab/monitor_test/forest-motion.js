(() => {
  'use strict';

  const targetDistanceM = 50;
  const stillMs = 10_000;
  const referenceRouteMs = 16_000;
  const backgrounds = {
    'forest-belt': 'reference_assets/forest_belt_solomakhin.jpg',
    'full-photo': 'reference_assets/forest_40_let_pobedy_full_v1.jpg'
  };
  // All tempos follow these keyframes on the same reference timeline.
  const routes = {
    'left-right': [[0, 0, 1], [4_000, -0.10, 1], [12_000, 0.10, 1], [referenceRouteMs, 0, 1]],
    'sharp-turn': [[0, 0, 1], [5_800, -0.10, 1], [6_600, -0.064, 1], [11_300, 0.10, 1], [referenceRouteMs, 0, 1]],
    'approach-sideways': [[0, 0, 1], [6_000, 0, 1.65], [referenceRouteMs, 0.12, 1.65]]
  };
  const storageKey = 'dronecv.forest-motion.50m.v1';
  const choicesKey = `${storageKey}.choices`;
  const byId = id => document.getElementById(id);
  const scene = byId('scene');
  const forest = byId('forest');
  const background = byId('background');
  const backgroundChoice = byId('background-choice');
  const routeChoice = byId('route-choice');
  const tempoChoice = byId('tempo-choice');
  const silhouette = byId('silhouette');
  const silhouetteChoice = byId('silhouette-choice');
  const calibration = byId('calibration');
  const status = byId('status');
  const lockButton = byId('lock');
  const editButton = byId('edit');
  const fullscreenButton = byId('fullscreen');
  const exportButton = byId('export');
  const rulerCm = byId('ruler-cm');
  const distanceCm = byId('distance-cm');
  const startX = byId('start-x');
  const startY = byId('start-y');
  const legacyProfile = DroneReferences.profiles.find(model => model.id === 'cabinet_reference');
  const defaultPhoto = legacyProfile.photos.find(p => p.id === 'cabinet_img_2711_archive_v4');
  const payloadProfile = DroneReferences.profiles.find(model => model.id === 'cabinet_payload');
  const silhouettes = new Map([
    // Nontransparent bounds of the original motion PNG.
    [defaultPhoto.id, { photo: defaultPhoto, profile: legacyProfile, bounds: [40, 39, 1297, 889] }],
    ...payloadProfile.photos.map(photo => [photo.id, { photo, profile: payloadProfile, bounds: photo.bounds_px }])
  ]);
  for (const [id, { photo }] of silhouettes) {
    silhouetteChoice.add(new Option(id === defaultPhoto.id ? 'Без груза · 45° × 45°' : 'С грузом · ' + photo.label, id));
  }
  let { photo, profile, bounds: cleanBounds } = silhouettes.get(defaultPhoto.id);

  // Match the gallery's width and distance units for its reference-photo estimator.
  const geometry = {
    physicalWidth: (bounds, _width, _height, scale, mmPerCssPx) =>
      (bounds[2] - bounds[0]) * scale * mmPerCssPx,
    equivalentDistance: (widthCm, distance, displayWidthMm) =>
      widthCm * distance / displayWidthMm / 10
  };
  const positive = value => Number.isFinite(value) && value > 0;
  const isFullscreen = () => document.fullscreenElement === scene;
  const displayKey = () => [screen.width, screen.height, devicePixelRatio, visualViewport?.scale ?? 1].join('/');
  const fullForestWidth = () => Math.min(screen.width, screen.height * 4 / 3);
  const format = value => value.toLocaleString('ru-RU', { maximumFractionDigits: 2 });

  let ready = false;
  let silhouetteReady = false;
  let silhouetteRequest = 0;
  let locked = null;
  let repeatLayout = null;
  let run = null;
  let completed = null;
  let animation = null;
  let enteredLayout = null;

  function readScene() {
    return {
      rulerCm: rulerCm.valueAsNumber,
      distanceCm: distanceCm.valueAsNumber,
      x: startX.valueAsNumber / 100,
      y: startY.valueAsNumber / 100,
      display: displayKey(),
      mmPerCssPx: rulerCm.valueAsNumber * 10 / byId('ruler').getBoundingClientRect().width
    };
  }

  function imageWidth(config) {
    if (!positive(config.distanceCm) || !positive(config.mmPerCssPx)) return null;
    const atUnitScale = DroneReferences.estimate(profile,
      { photo_id: photo.id, width: photo.width, height: photo.height, visible: true, scale: 1 },
      config.distanceCm, config.mmPerCssPx, geometry);
    return photo.width * atUnitScale.equivalent_distance_m / targetDistanceM;
  }

  function baseSize(config, forestWidth) {
    const width = imageWidth(config);
    if (!positive(width) || !positive(forestWidth)) return null;
    const normalizedWidth = width / forestWidth;
    return { width: normalizedWidth, height: normalizedWidth * photo.height / photo.width * 4 / 3 };
  }

  function pose(config, size, offset, scale) {
    return { center_x: config.x + offset, center_y: config.y, width: size.width * scale, height: size.height * scale };
  }

  function fits(config, forestWidth) {
    const size = baseSize(config, forestWidth);
    // Every rectangle edge is linear between these keyframes.
    return size !== null && routes[routeChoice.value].every(([, offset, scale]) => {
      const { center_x: x, center_y: y, width, height } = pose(config, size, offset, scale);
      return x - width / 2 >= 0 && x + width / 2 <= 1 && y - height / 2 >= 0 && y + height / 2 <= 1;
    });
  }

  function render({ center_x, center_y, width }) {
    silhouette.style.left = `${center_x * 100}%`;
    silhouette.style.top = `${center_y * 100}%`;
    silhouette.style.width = `${width * 100}%`;
  }

  function visibleSilhouette(image) {
    const [left, top, right, bottom] = cleanBounds;
    return {
      center_x: image.center_x + ((left + right) / (2 * photo.width) - 0.5) * image.width,
      center_y: image.center_y + ((top + bottom) / (2 * photo.height) - 0.5) * image.height,
      width: image.width * (right - left) / photo.width,
      height: image.height * (bottom - top) / photo.height
    };
  }

  function updateBackground() {
    const file = backgrounds[backgroundChoice.value];
    if (background.getAttribute('src') !== file) background.src = file;
  }

  function draw() {
    const config = locked ?? readScene();
    const fullscreen = isFullscreen();
    if (!fullscreen) scene.style.aspectRatio = `${screen.width} / ${screen.height}`;
    const bounds = scene.getBoundingClientRect();
    const forestWidth = Math.min(bounds.width, bounds.height * 4 / 3);
    forest.style.width = `${forestWidth}px`;
    const size = baseSize(config, fullscreen ? forestWidth : fullForestWidth());
    const visible = silhouetteReady && Number.isFinite(config.x) && Number.isFinite(config.y) &&
      (!fullscreen || size !== null);
    silhouette.hidden = !visible;
    if (visible) render(pose(config, size ?? { width: 0.085, height: 0 }, 0, 1));
  }

  function updateFullscreenButton() {
    lockButton.disabled = !ready || !silhouetteReady;
    fullscreenButton.disabled = !locked || !ready || !silhouetteReady || !fits(locked, fullForestWidth());
    if (locked && ready && silhouetteReady && fullscreenButton.disabled) {
      status.textContent = 'Маршрут выходит за границы кадра. Измените стартовую точку.';
    }
  }

  function showLockedWidth() {
    status.textContent = `Сцена зафиксирована. Ширина силуэта на экране ≈ ${format(geometry.physicalWidth(
      cleanBounds, photo.width, photo.height, imageWidth(locked) / photo.width, locked.mmPerCssPx))} мм.`;
  }

  function setLock(config) {
    locked = config;
    calibration.disabled = lockButton.hidden = !!config;
    editButton.hidden = !config;
    repeatLayout = null;
    updateFullscreenButton();
    draw();
  }

  function restoreSettings() {
    try {
      const choices = JSON.parse(localStorage.getItem(choicesKey));
      if (Object.hasOwn(backgrounds, choices?.background)) backgroundChoice.value = choices.background;
      if (Object.hasOwn(routes, choices?.route)) routeChoice.value = choices.route;
      if ([...tempoChoice.options].some(option => option.value === choices?.tempo)) tempoChoice.value = choices.tempo;
      if (silhouettes.has(choices?.silhouette)) silhouetteChoice.value = choices.silhouette;
      const saved = JSON.parse(localStorage.getItem(storageKey));
      if (saved?.display === displayKey() && positive(saved.rulerCm) && positive(saved.mmPerCssPx) &&
          positive(saved.distanceCm) && [saved.x, saved.y].every(value => Number.isFinite(value) && value >= 0 && value <= 1)) {
        rulerCm.value = saved.rulerCm;
        distanceCm.value = saved.distanceCm;
        startX.value = saved.x * 100;
        startY.value = saved.y * 100;
        setLock(saved);
      }
    } catch {
      // The scene can still be used twice in this tab when storage is unavailable.
    }
  }

  function stop() {
    if (animation !== null) cancelAnimationFrame(animation);
    animation = run = null;
    draw();
  }

  function routeAt(keyframes, elapsed, motionMs) {
    const progress = Math.min(1, Math.max(0, (elapsed - stillMs) / motionMs));
    const time = referenceRouteMs * progress;
    const right = keyframes.findIndex(([at], index) => index > 0 && at >= time);
    const [start, fromOffset, fromScale] = keyframes[right - 1];
    const [end, toOffset, toScale] = keyframes[right];
    const weight = (time - start) / (end - start);
    return [fromOffset + weight * (toOffset - fromOffset), fromScale + weight * (toScale - fromScale)];
  }

  function showSample(elapsed) {
    const sample = pose(locked, run.size, ...routeAt(run.keyframes, elapsed, run.motionMs));
    render(sample);
    run.report.samples.push({ time_ms: elapsed, ...visibleSilhouette(sample) });
  }

  function animate(now) {
    const elapsed = now - run.started;
    if (elapsed > 0) showSample(elapsed);
    if (elapsed > stillMs && run.firstMotionFrame === null) run.firstMotionFrame = elapsed;
    if (elapsed < stillMs + run.motionMs) {
      animation = requestAnimationFrame(animate);
    } else {
      animation = null;
      run.report.route.actual_motion_ms = elapsed - run.firstMotionFrame;
      run.report.route.first_motion_frame_ms = run.firstMotionFrame;
      run.report.route.actual_total_ms = elapsed;
      completed = run.report;
      exportButton.disabled = false;
      status.textContent = 'Последний завершённый прогон готов к выгрузке.';
    }
  }

  function startRun() {
    const viewport = scene.getBoundingClientRect();
    const visible = forest.getBoundingClientRect();
    const sprite = silhouette.getBoundingClientRect();
    const segmentMm = DroneReferences.reviewSegmentLength(photo, {
      width: photo.width, height: photo.height, visible: true,
      scale: sprite.width / photo.width, scaleY: sprite.height / photo.height
    }, locked.mmPerCssPx);
    const fit = Math.max(visible.width / background.naturalWidth, visible.height / background.naturalHeight);
    const cropWidth = visible.width / (fit * background.naturalWidth);
    const cropHeight = visible.height / (fit * background.naturalHeight);
    const motionMs = Number(tempoChoice.value);
    run = {
      started: performance.now(), size: baseSize(locked, visible.width), keyframes: routes[routeChoice.value],
      motionMs, firstMotionFrame: null,
      report: {
        schema: 'dronecv-forest-motion-1', started_at: new Date().toISOString(),
        background: { id: backgroundChoice.value, name: backgroundChoice.selectedOptions[0].text,
          file: backgrounds[backgroundChoice.value],
          crop: { x: (1 - cropWidth) / 2, y: (1 - cropHeight) / 2, width: cropWidth, height: cropHeight } },
        route: { id: routeChoice.value, name: routeChoice.selectedOptions[0].text,
          tempo: tempoChoice.selectedOptions[0].text, still_ms: stillMs, motion_ms: motionMs },
        silhouette: { photo_id: photo.id, asset_id: photo.variants.clean.id, file: photo.variants.clean.file,
          visible_bounds_image_px: cleanBounds, segment_projected_mm: photo.review_segment.projected_mm,
          initial_segment_display_mm: segmentMm },
        scene: { coordinates: 'visible_background_fractions', origin: 'top_left',
          width_css_px: visible.width, height_css_px: visible.height,
          fullscreen_rect: { x: (visible.left - viewport.left) / viewport.width, y: (visible.top - viewport.top) / viewport.height,
            width: visible.width / viewport.width, height: visible.height / viewport.height } },
        calibration: { ruler_cm: locked.rulerCm, camera_to_screen_cm: locked.distanceCm,
          mm_per_css_px: locked.mmPerCssPx, initial_equivalent_distance_m: targetDistanceM },
        samples: []
      }
    };
    showSample(0);
    animation = requestAnimationFrame(animate);
  }

  function currentLayout() {
    const { width, height } = scene.getBoundingClientRect();
    return JSON.stringify([displayKey(), width, height]);
  }

  function leaveFullscreen(message) {
    status.textContent = message;
    stop();
    document.exitFullscreen().catch(() => {});
  }

  byId('settings').addEventListener('submit', event => {
    event.preventDefault();
    if (!ready || !silhouetteReady || locked) return;
    const config = readScene();
    if (!fits(config, fullForestWidth())) {
      status.textContent = 'Весь маршрут должен помещаться на фотографии. Сдвиньте старт ближе к центру и проверьте расстояние и калибровку.';
      return;
    }
    setLock(config);
    showLockedWidth();
    try {
      localStorage.setItem(storageKey, JSON.stringify(config));
    } catch {
      status.textContent += ' Настройки доступны, пока открыта эта вкладка.';
    }
  });

  function changeChoices() {
    updateBackground();
    if (locked && silhouetteReady) showLockedWidth();
    updateFullscreenButton();
    try {
      localStorage.setItem(choicesKey, JSON.stringify({ background: backgroundChoice.value, route: routeChoice.value,
        tempo: tempoChoice.value, silhouette: silhouetteChoice.value }));
    } catch {}
  }

  async function loadSilhouette() {
    const request = ++silhouetteRequest;
    ({ photo, profile, bounds: cleanBounds } = silhouettes.get(silhouetteChoice.value));
    silhouetteReady = false;
    status.textContent = 'Загрузка выбранного ракурса…';
    updateFullscreenButton();
    draw();
    silhouette.src = photo.variants.clean.file;
    try {
      await silhouette.decode();
      if (request !== silhouetteRequest) return;
      if (silhouette.naturalWidth !== photo.width || silhouette.naturalHeight !== photo.height) {
        throw new Error('Invalid silhouette dimensions');
      }
      silhouetteReady = true;
      if (locked) showLockedWidth();
      else status.textContent = '';
      updateFullscreenButton();
      draw();
    } catch {
      if (request === silhouetteRequest) status.textContent = 'Не удалось открыть выбранный ракурс.';
    }
  }

  silhouetteChoice.addEventListener('change', () => {
    loadSilhouette();
    changeChoices();
  });
  backgroundChoice.addEventListener('change', changeChoices);
  routeChoice.addEventListener('change', changeChoices);
  tempoChoice.addEventListener('change', changeChoices);
  exportButton.addEventListener('click', () => {
    if (!completed) return;
    const link = document.createElement('a');
    const url = URL.createObjectURL(new Blob([JSON.stringify(completed, null, 2) + '\n'], { type: 'application/json' }));
    link.href = url;
    link.download = `forest-motion-${completed.background.id}-${completed.route.id}-${completed.route.motion_ms / 1000}s.json`;
    link.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  });

  editButton.addEventListener('click', () => {
    setLock(null);
    try { localStorage.removeItem(storageKey); } catch {}
    status.textContent = 'Настройте сцену и зафиксируйте её заново.';
  });

  calibration.addEventListener('input', () => draw());
  forest.addEventListener('click', event => {
    if (locked) return;
    const rect = forest.getBoundingClientRect();
    startX.value = ((event.clientX - rect.left) / rect.width * 100).toFixed(2);
    startY.value = ((event.clientY - rect.top) / rect.height * 100).toFixed(2);
    draw();
  });

  fullscreenButton.addEventListener('click', async () => {
    if (locked.display !== displayKey()) {
      status.textContent = 'Параметры дисплея изменились. Верните прежний масштаб браузера или откалибруйте сцену заново.';
      return;
    }
    try {
      await scene.requestFullscreen();
    } catch {
      status.textContent = 'Браузер не смог открыть полноэкранный режим.';
    }
  });

  document.addEventListener('fullscreenchange', () => {
    silhouetteChoice.disabled = isFullscreen();
    enteredLayout = null;
    stop();
  });
  new ResizeObserver(() => {
    if (isFullscreen() && enteredLayout && enteredLayout !== currentLayout()) {
      leaveFullscreen('Размер полноэкранного кадра изменился. Проверьте дисплей и повторите запуск.');
      return;
    }
    if (run === null) draw();
  }).observe(scene);
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) stop();
  });
  document.addEventListener('keydown', event => {
    if (!isFullscreen() || !['Space', 'KeyR'].includes(event.code)) return;
    event.preventDefault();
    if (event.repeat) return;
    if (event.code === 'KeyR') {
      stop();
      return;
    }
    if (run !== null) return;
    if (!silhouetteReady || !background.complete || !background.naturalWidth) return;
    const layout = currentLayout();
    if (locked.display !== displayKey() || (repeatLayout !== null && repeatLayout !== layout) ||
      !fits(locked, forest.getBoundingClientRect().width)) {
      leaveFullscreen('Геометрия кадра отличается. Для повтора верните настройки дисплея и полноэкранного режима.');
      return;
    }
    enteredLayout = repeatLayout = layout;
    startRun();
  });

  lockButton.disabled = true;
  updateBackground();
  const loadedBackgrounds = Object.values(backgrounds).map(file => {
    const image = new Image();
    image.src = file;
    return image.decode();
  });
  Promise.all(loadedBackgrounds).then(() => {
    ready = true;
    restoreSettings();
    updateBackground();
    loadSilhouette();
  }).catch(() => {
    status.textContent = 'Не удалось открыть лесную фотографию. Проверьте папку reference_assets рядом со страницей.';
  });
})();
