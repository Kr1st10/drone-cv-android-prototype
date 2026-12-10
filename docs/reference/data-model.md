# Данные в памяти и экспорт

Справочник для разработчика и потребителя диагностических файлов. Применяется к Android `0.5.2` на основе `acb3e9e` и отдельно к галерее 6.6. Реляционной БД, таблиц, ключей, индексов, транзакций и миграций нет; ER-диаграмма — `N/A`.

## Обнаружения и изображения

| Тип | Поля и ограничения | Время жизни |
|---|---|---|
| [ArgbImage](../../app/src/main/java/ru/university/dronecv/detection/yolo/ArgbImage.kt) | `width,height: Int>0`, `pixels: IntArray(width*height)`, ARGB построчно; массив не копируется | У вызывающего; из RGBA converter заимствован до следующего convert |
| [NormalizedBox](../../app/src/main/java/ru/university/dronecv/detection/ObjectDetector.kt) | `left,top,right,bottom: Float` в `[0,1]`, left<=right/top<=bottom; constructor проверяет, нулевая площадь допустима | В составе Detection |
| `Detection` | `label: String`, `confidence: Float` в `[0,1]`, `box: NormalizedBox`, `classId: Int=0`; classId/label constructor отдельно не валидирует | В результате кадра/фото; не ID отслеживаемой цели |
| [PixelBox / YoloDetection](../../app/src/main/java/ru/university/dronecv/detection/yolo/YoloPostprocessor.kt) | PixelBox: четыре Float в upright px; constructor не проверяет порядок. YoloDetection: classId, label, confidence, box | Промежуточный результат postprocessing |
| [Letterbox / YoloModelSpec](../../app/src/main/java/ru/university/dronecv/detection/yolo/Letterbox.kt) | Геометрия src/input, scale, resizedWidth/Height, padLeft/Top; spec хранит имена тензоров, inputSize, anchors и labels | У движка/результата; [тензорный контракт](../../ml/MODEL.md#3-тензоры) |
| [YoloResult](../../app/src/main/java/ru/university/dronecv/detection/onnx/YoloOnnxEngine.kt) | `imageWidth,imageHeight: Int`, `detections: List<YoloDetection>`, `letterbox`, `preprocessMs,inferenceMs,postprocessMs: Double` | Один infer; размеры после поворота |

## Состояния UI и владение

| Тип | Состав | Особенности |
|---|---|---|
| `PhotoInference` | `detections: List<Detection>`, `inferenceMs: Double` | Время ORT с копированием тензоров |
| [PhotoState<Image>](../../app/src/main/java/ru/university/dronecv/photo/PhotoController.kt) | `phase: PhotoPhase=IDLE`, `image: Image?=null`, `result: PhotoInference?=null`, `error: PhotoError?=null` | `canRecognize=image!=null && phase!=RUNNING`; инварианты переходов обеспечивает controller, а не constructor data class |
| [LiveInference](../../app/src/main/java/ru/university/dronecv/camera/LiveController.kt) | `detections`, `width,height: Int`, `inferenceMs: Double`, optional `conversionMs,preprocessMs,postprocessMs: Double?` | Размеры upright crop; для записи диагностики нужны все стадии |
| `LiveState` | `phase=STOPPED`, `result?`, `pipelineMs?,fps?: Double?`, `completedFrames: Long=0`, `error: String?`, `revision: Long=0`, `tracking: TrackingSignal?`, `trackingFps: Double?`, историческое `target: TargetSignal?` | Ревизия монотонная; сброс обнуляет счётчик. Expiry убирает наблюдение и частоту LK, сохраняя сводку YOLO. В ветви без LK очищает result/FPS/pipeline |
| `ThreadConfiguration` | `threads: Int=2`, `switching: Boolean=false`, `error: String?` | UI отражает принятую конфигурацию, не обещание успешности запроса |
| [DiagnosticUi](../../app/src/main/java/ru/university/dronecv/diagnostics/DiagnosticViewModel.kt) | recording, starting, report?, exportStatus?, pipeline?/ort? summaries, elapsedSeconds | Отчёт в Activity ViewModel до нового start/уничтожения процесса |

`PhotoPhase` и `LivePhase` с переходами описаны в [жизненном цикле](../internals/detection-lifecycle.md). Persistent history отсутствует. `rememberSaveable` сохраняет отдельные UI-настройки через механизм Android state; bitmap и отчёт так на диск не сериализуются.

## Журнал сухого прогона центрирования

JVM-сценарий печатает решение в отдельной строке JSON с `mode: "dry_run"`. `time_ms` содержит время от начала прогона по монотонным часам. `generation` и `source_id` определяют сессию камеры. `dx_px` и `dy_px` содержат смещения в пикселях обработанного кадра или `null` для отсутствующих или устаревших координат.

`box_state` описывает доступность рамки (`PRESENT`, `MISSING`, `STALE`). `yolo_state` сохраняет значение `TrackingObservation.classification`, а `confirmation_valid` показывает, действует ли последнее подтверждение в момент решения. Поэтому свежая рамка с исходом `MISSED` ещё может давать направление. `action` содержит `MOVE`, `HOLD` или `STOP`. Поля `horizontal` и `vertical` дают направления или `NONE`, поле `reason` содержит причину решения.

В отладочном Android-журнале те же поля решения входят в `data` события `type: "dry_run"` в [потоке диагностической сессии](#поток-диагностической-сессии-dronecv-session-timeline-1). `decision_ns` совпадает с `event_ns` на шкале `elapsedRealtimeNanos`. `decision_ns`, `generation`, `source_id` и `frame_id` записываются десятичными строками. `frame_id` берётся из координатного кадра и равен `null` для событий жизненного цикла. Событие закрытия сохраняет последнее `yolo_state` сессии и устанавливает `confirmation_valid=false`. `header.dry_run_enabled` сообщает о выборе при запуске записи. Старые журналы могут не иметь этого поля. Читатели учитывают `dry_run` в числе событий. Интервалы сопровождения по-прежнему строятся по `state`.

`STOP / TRACKING_CLEARED` ссылается на очищенный кадр. У `STOP / BOX_LOST` указан кадр наблюдения `LOST`. После завершения записи время решений ограничено зафиксированным `stop_ns`. `RECORDING_STOPPED` для открытой сессии использует эту границу, даже если отчёт записан позднее. `INPUT_OVERFLOW` содержит время обнаружения переполнения входной очереди. Если `Start` ещё не обработан, событие сохраняет поколение и источник из очереди, а `frame_id` равен `null`.

[Контракт контроллера](api.md#сухой-прогон-центрирования-камеры) и [запуск и пример](../development/testing.md#сухой-прогон-центрирования-камеры).

## JSON производительности: schema_version 1

Каноническая реализация — [DiagnosticReport.toJson](../../app/src/main/java/ru/university/dronecv/diagnostics/DiagnosticReport.kt), статистика/счётчики — [DiagnosticStatistics](../../app/src/main/java/ru/university/dronecv/diagnostics/DiagnosticStatistics.kt). Все перечисленные ключи serializer записывает; `null` означает недоступное/неприменимое значение. Формальной JSON Schema в репозитории нет. Новые поля конфигурации добавлены без смены schema_version; анализатор поддерживает исторические файлы без них, но не использует их для `--compare-threads`.

| Поле | JSON-тип / единица | Смысл |
|---|---|---|
| `schema_version` | integer = 1 | Версия диагностического формата |
| `started_epoch_ms` | integer, ms Unix epoch | Внешнее время начала; для интервалов не используется |
| `device`, `android_release`, `app_version`, `build_type` | string | Производитель+модель устройства, Android, версия APK и build type |
| `android_sdk` | integer | API level |
| `warmup.method`, `warmup.completed_frames_before_session` | string `manual`, integer>=0 | Завершённые кадры текущей активации до ручного старта записи |
| `model` | object | Конфигурация из таблицы ниже |
| `duration_ms` | number, ms | Длительность сессии по монотонным часам |
| `interrupted`, `reason` | boolean, string/null | Прерванная сессия и причина; штатный Stop записи может иметь null reason |
| `analyzer_callbacks_accepted` | integer | Отобранные для ML-работы снимки во время записи; не все входные callback |
| `completed_frames`, `unstored_frames` | integer | Актуальные успешные результаты; из них не сохранённые из-за capacity |
| `accepted_callbacks_not_completed` | integer | accepted минус completed, не полное число потерянных камерой кадров |
| `processed_fps_session` | number/null, кадр/с | completed / duration, при нулевой длительности null |
| `camera_frames_dropped`, `frame_to_display_latency_ms` | null | Не измеряются |
| `timing_summary_ms` | object | conversion, preprocessing, ort_including_tensor_copy, postprocessing_nms, analyzer_pipeline |
| `notes` | array<string> | Ограничения измерения/интерпретации |
| `pss_first_to_last_sample_delta_kb` | integer/null, kB | Разность последней/первой доступной PSS-пробы; null, если проб меньше двух |
| `frames`, `resources` | array<object> | Временные ряды по таблицам ниже |

`model` содержит `name="YOLO11s"`, `asset`, `sha256`, `input_width/input_height=640`, текстовый `backend`, `intra_op_threads` (1/2/4), `inter_op_threads=1`, `execution_mode="SEQUENTIAL"`, `execution_provider="CPU"`, `confidence` и `nms_iou=0.7`. Эти сведения отражают фиксированную Android-модель; при изменении формата/движка serializer тоже требует проверки.

Каждая сводка в `timing_summary_ms` — object либо null для пустого списка. Поля: `count: integer`, `mean,median,min,max: number` в мс, `p95_nearest_rank: number/null` в мс. Медиана чётного списка — среднее двух центральных; p95 — элемент `ceil(0.95*n)` в сортированном списке (нумерация с 1), только при n>=20. Сводки относятся к сохранённым кадрам, а не к усечённой части.

| Объект ряда | Поля и типы | Условия |
|---|---|---|
| `frames[]` | `offset_ms,conversion_ms,preprocess_ms,ort_ms,postprocess_ms,pipeline_ms: number` | offset — от начала по времени завершения; длительности finite и >=0; сохраняется максимум 100000 кадров |
| `resources[]` | `offset_ms: number`, `pss_kb,thermal_status,battery_percent,battery_status: integer/null`, `battery_temperature_c: number/null` | Опрос примерно каждые 5 с, не на каждый кадр; thermal API с 29; температура батареи не температура CPU |

В памяти `FrameMeasurement`/`ResourceSample` содержат `offsetNanos`, а `DiagnosticFrameSnapshot` — `durationNanos`, все типа `Long` в наносекундах; JSON преобразует эти поля в мс. Длительности стадий (`conversionMs` и другие) уже хранятся как `Double` в миллисекундах. Лимит установлен для кадрового ряда; отдельного capacity для списка resource samples нет. Подробные границы длительностей и разные определения FPS — [потоки данных](../architecture/data-flow.md#границы-измерений).

## Вход камеры в 0.5.2

Корневая schema 1 и payload сигнала v2 сохраняются. Добавлен camera_input; старые отчёты без него анализируются как прежде.

| Поле camera_input | Тип / смысл |
|---|---|
| received_frames | integer, принятые callback текущего входа во время записи; старый/inactive source не считается |
| copied_frames | integer, подготовленные и переданные в offer снимки |
| superseded_frames | integer, pending-снимки, заменённые более свежим |
| no_buffer_frames | integer, пропуски из-за слота/бюджета пула |
| stale_frames | integer, слишком старые входы или ожидание перед ORT |
| invalidated_frames | integer, собственные снимки, освобождённые при invalidation/неактуальном token |
| copy_errors | integer, ошибки подготовки или закрытия исходного кадра |
| copy_mean_ms, copy_max_ms | number/null, время подготовки по всем copied_frames, null без копий |
| fps_session | number/null, received_frames / длительность записи; null при нулевой длительности |

Счётчики отражают события в пределах diagnostic token, не полный баланс незавершённой работы после Stop. analyzer_callbacks_accepted и completed_frames относятся к отобранной ML-работе; они не равны received_frames. Pipeline — подготовка плюс ML, очередь между workers в него не входит, но входит в analyzer_to_signal. UI input.fps использует окно до 30 входов, экспорт fps_session — всю длительность сессии. Подробнее — [владение кадрами](../guides/camera-frame-ingress.md).

## Наблюдения LK

Корневой отчёт сохраняет `schema_version=1`. В режиме сопровождения `frames[]` хранит завершения YOLO, длительности и `detection_count` — число рамок модели. `target_signal` в этих строках равен null: позиция камеры публикуется отдельно в `LiveState.tracking`. Сводки v2 не подменяются задержкой LK. Для анализа используйте раздел `tracking`, если в сессии были публикации.

| Поля `tracking` версии 1 | Смысл |
|---|---|
| `observed_frames`, `track_updates` | Публикации по новым кадрам; второе число включает только кадры с координатами. |
| `corrections`, `loss_events` | Успешные коррекции и переходы от рамки к `lost` в том же поколении и источнике. Stop/expiry без кадра не считаются потерей. |
| `updates_fps_session` | `track_updates` на секунду длительности всей записи; null при нулевой длительности. |
| `samples`, `unstored_samples` | Первые 10 000 публикаций и число не сохранённых. Счётчики относятся ко всей записи. |
| `stored_updates`, `updates_with_capture_timing` | Знаменатель и числитель для доступности задержки от экспозиции среди сохранённых кадров с координатами. |
| `timing_summary_ms` | `update_work`, `update_capture_to_signal`, `update_capture_to_analyzer`, `update_analyzer_to_signal` по сохранённым кадрам с координатами; `correction_work` отдельно. p50 равен median, p95 доступен от 20 значений. |

`samples[]`: `kind` равен `frame` или `correction`. Коррекция может повторить ключ (`generation`, `source_id`, `sequence`) кадра и относится к записи, активной при входе этого кадра. `status` — `searching`, `tracking` или `lost`. При `tracking` есть локальный `track_id`, `box`, `center`, `pixel` и `quality`; иначе эти поля null. `width/height` и координаты относятся к полному upright crop. `tracking_width/height` и `median_fb_error_px` относятся к сетке LK.

`classification`, `last_yolo_confidence`, `last_yolo_frame` и `confirmation_age_ms` описывают последнее подтверждение отдельно от `quality`. Метки наблюдения находятся в `frame`, конец интервала — `signal_dispatch_ns`. `work_ms` измеряет grayscale и LK для кадра; для коррекции — работу replay и commit. Оно не включает копирование ImageProxy или ожидание между исполнителями. При несовместимых часах метрики от экспозиции null, с `timing_issue`. [Границы интервалов](../guides/latency-and-prediction.md).

### Операции YOLO + LK

Дополнительный `tracking.operations` имеет `schema_version=1`. Он не меняет версии и смысл `tracking`, `samples[]`, `corrections` (опубликованные коррекции) или `loss_events` (переходы, видимые между публикациями). Python-анализатор возвращает `operations: null` для старых файлов без этих сведений. Причины из повторяющегося исторического `reason` не восстанавливаются.

`counts` содержит неотрицательные целые счётчики с единицами:

| Поле | Единица |
|---|---|
| `request_started` | Один допущенный requestYolo, начатый в этой записи |
| `replay_planned` | Один выбранный кандидат и созданный план replay |
| `initialization_attempt` | Один фактический вызов initialize в replay с полученными подробностями |
| `initialization_succeeded`, `initialization_failed` | Один известный исход этого вызова |
| `replay_succeeded`, `replay_failed` | Один известный исход выполнения плана, включая отказ инициализации |
| `correction_accepted` | Один успешный commit, независимо от последующей публикации |
| `request_rejected` | Один конечный отказ допущенного запроса, включая отмену |
| `track_lost` | Одна потеря существующего визуального трека при обработке кадра/commit |

Один запрос имеет не больше одного конечного исхода: `correction_accepted` или `request_rejected`. Один отказ инициализации одновременно является неудачным replay и отказом запроса: это три стадии одной операции, складывать их в число отказов нельзя. Потеря текущего трека и отмена параллельной коррекции имеют разные единицы и отдельные гистограммы.

`failure_reasons` содержит четыре гистограммы: `initialization_failed`, `replay_failed`, `request_rejected`, `track_lost`. Ключи причин соответствуют [проверкам TrackingSession/OpenCV](../guides/visual-tracking-core.md#причины-отказов-и-восстановление); для каждой стадии сумма причин равна её счётчику. В новых отчётах нулевые значения означают отсутствие учтённых событий в этой записи. Ограничение `samples[]`/очереди writer не ограничивает эти счётчики.

`unfinished_requests = request_started - correction_accepted - request_rejected`: запросы без конечного исхода на Stop записи. Они не превращаются в отказ или потерю. `replay_details_unknown = replay_planned - replay_succeeded - replay_failed`: планы, подробности исполнения которых не были получены до Stop или инвалидирования. Для них неизвестно, началась ли инициализация и как она закончилась; `initialization_attempt` и её исходы охватывают только полученные подробности и являются нижней границей при ненулевом `replay_details_unknown`. Подробности не считываются из выполняющегося native call. После отмены старый callback не дополняет статистику задним числом. Неизвестность возможна и у уже отменённого запроса, поэтому эти два поля независимы.

События самого запроса принадлежат токену записи при его допуске; потери существующего трека относятся к токену входного кадра. Начало записи посреди работы не создаёт попытку, принятую коррекцию операции или потерю. Последующие реальные потери кадров учитываются. JSON формируется при экспорте, все таблицы причин ограничены набором enum. Изображения и native-ресурсы в статистику не передаются.

## Сигнал текущего кадра: payload v2 в 0.5.1

Внешний формат диагностики остаётся `schema_version=1`; версия вложенного сигнала — `target_signal_schema_version=2`. Поля прежней диагностики сохранены. `frames[].target_signal` — object/null, в памяти это `FrameMeasurement.targetSignal` и `LiveState.target`. Сигналы усекаются вместе с кадровым рядом.

`application_stale_frames_discarded: integer` считает пропуски приложения до ORT из-за подтверждённого возраста или ожидания в очереди больше 250 мс, отдельно от accepted callbacks и неизвестных drops CameraX. `timing_summary_ms` дополнен сводками `capture_to_signal`, `capture_to_analyzer`, `analyzer_to_signal`; каждая включает только ненулевые метрики сохранённых сигналов. Во всех сводках `p50` — явный псевдоним `median`; прежние `median` и `p95_nearest_rank` сохранены.

| Поля `target_signal` | Типы и смысл |
|---|---|
| `schema_version`, `frame_id`, `source_id` | integer; версия payload 2, положительный номер сигнала в контроллере и номер активации analyzer; не ID объекта |
| `capture_ns`, `analyzer_entry_ns`, `signal_dispatch_ns` | integer в нс; capture_ns может быть null; базы нельзя смешивать |
| `timestamp_source`, `timing_issue` | `elapsed_realtime`/`unknown`; причина неизвестной задержки — string/null |
| `capture_to_signal_ms`, `capture_to_analyzer_ms`, `analyzer_to_signal_ms` | number/null, в мс |
| `status`, `width`, `height`, `coordinate_space` | `detected`/`no_target`, положительные integer размеров upright crop, `upright_crop_pixels` |
| `center`, `pixel`, `confidence` | object с числовыми x/y центра самого уверенного обнаружения текущего кадра, object с целочисленными индексами x/y, number `[0,1]`; при no_target все три null |

`capture_timing_availability` относится только к сохранённым кадрам: `scope="stored_frames"`, `stored_frames` — размер frames, `signals_recorded` — число ненулевых сигналов, `available_frames` — число сигналов с корректной capture-to-signal, `unavailable_frames=stored_frames-available_frames`. Доля `available_fraction=available_frames/stored_frames` либо null для пустой записи. Устаревшие входы и усечённые кадры не входят в знаменатель; наличие raw timestamp при UNKNOWN не считается доступным измерением.

Метрики Camera2 корректны только с сопоставимой временной базой; причины null, граница внутренней публикации и ручная проверка описаны в [инструкции задержки](../guides/latency-and-prediction.md). Экспорт не содержит изображения или все рамки. Анализатор пересчитывает задержки по исходным ns и проверяет сводки. В потребителях сохраняйте точность Long-меток; JavaScript Number может терять младшие разряды больших ns.

### Совместимость прежних отчётов

Отчёты без target_signal_schema_version читаются как прежде. Анализатор также читает payload v1 из 0.5.0: `observed` и `observed_pixel` соответствуют новым `center` и `pixel`, статус `observed` означает обнаружение, `lost`/`no_target` — отсутствие. Старые дополнительные поля допускаются на входе, но их расчёты не выполняются и в новом экспорте их нет. Потребитель v1 должен проверить marker 2 и перейти на новые названия/статусы; молча интерпретировать v2 как v1 нельзя. Старые файлы не переписываются. Сводки без поля p50 допустимы.

## Сборка и конфигурация записи

Новые сведения необязательны для исторических файлов; прежние схемы сохранены. Отсутствующее остаётся null, без восстановления по установленному приложению. Источник идентификатора исходников един для интерфейса и экспортов: [поля сборки](configuration.md#модель-и-сборка-apk).

| Где | Сведения |
|---|---|
| Диагностический NDJSON | Header содержит полный `git_sha`, `git_dirty`, `app_version`, `version_code`, `build_type`; событие `metadata` содержит также снимок настроек и камеры. Итоговый `diagnostic_report.metadata` сохраняет снимок именно этой записи. |
| NDJSON стенда движения | Начальное событие `metadata` содержит ту же сборку, модель, параметры детектора и `camera_context`. |
| JSON инвентаря камер | `metadata` содержит сборку и настройки на момент экспорта; `camera_context` и совместимый `current_camera` описывают текущую камеру. `metadata.frame_geometry` содержит последнюю измеренную геометрию текущего поколения/источника либо null. |

Общий набор metadata: полный `git_sha` (string/null), `git_dirty` (boolean/null), `app_version`, `version_code`, `build_type`; `mode` (`yolo`/`yolo_lk`), `confidence`, `nms_iou`, `nms_max_detections`, `intra_op_threads`, `backend`; `model_asset` (идентификатор модели), `model_sha256`, `model_input_size`. Размер входа берётся из последнего сохранённого результата инференса; если результата ещё нет или он очищен, значение равно null; источник указан в `model_input_size_source`. Параметры LK и времена подтверждения сохраняются существующими полями. Снимок создаётся при старте записи, хранится в её владельце и не копируется в каждый кадр. Новые сведения не добавляют сериализацию в обработку кадров; `frame_geometry` сериализуется на writer или при экспорте инвентаря.

`camera_context.scope=latest_context_not_frame_bound`: это снимок последних доступных сведений при старте записи или экспорте инвентаря, а не измерение каждого кадра. `logical_id` приходит из Camera2CameraInfo; `requested_physical_id` и `requested_zoom` описывают выбор UI. `confirmed_zoom` приходит только из CameraX ZoomState, `latest_capture_zoom` и `latest_active_physical_id` только из Camera2 CaptureResult. Null физического запроса означает auto; null результата означает отсутствие подтверждения. AF, AE и видеостабилизация разделены на `requested_*` из CaptureRequest, `actual_*` из CaptureResult и `available_*` из CameraCharacteristics выбранного physical либо logical ID. Поле `sources` поясняет происхождение и причины null. При новой привязке старые сведения очищаются.

Измеренные `source_width`, `source_height`, `crop`, `rotation_degrees` сохраняются в событиях `frame_geometry` обоих NDJSON вместе с generation/source и analyzer_entry_ns. Их нельзя распространять на остальные кадры. Инвентарь хранит только последнюю такую геометрию и явное пояснение `frame_geometry_source`; invalidation её очищает.

Python-анализаторы сохраняют `provenance` с `fields`, `conflicts`, `records`; отчёт браузерного стенда хранит аналогичные сведения в `provenance.android`. Метаданные сохраняются после штатного импорта, сборка и конфигурация показаны в браузерном отчёте. Это действует для прежнего `dronecv-motion-report-4` и сценарного `dronecv-motion-scenario-report-1`. Если источники расходятся, согласованное поле равно null, варианты остаются в `conflicts`, а интерфейс сообщает о противоречии. Исторические вложения в camera_context и прежний корневой JSON поддерживаются. Анализаторы не приписывают текущую сборку старым файлам.

## JSON инвентаря камер: schema_version 1

Источник — [CameraInventory.collect](../../app/src/main/java/ru/university/dronecv/camera/CameraInventory.kt), текущий выбор добавляет [exportCameraInventory](../../app/src/main/java/ru/university/dronecv/camera/CameraInventoryPanel.kt) в момент сохранения. Характеристики снимаются при обновлении списка, текущие параметры — позже при экспорте; единой атомарной пробы всего устройства нет.

| Группа | Поля |
|---|---|
| Корень | schema_version, manufacturer/model/android_release (string), android_sdk (integer), camera2_ids (array<string>), cameras (array), camerax (object), note (string) |
| `camerax` | `ids: array<string>` либо `error: string` при неудаче получения CameraX provider/IDs |
| `cameras[]` | `id`, lens_facing (`back/front/external/unknown`), physical_ids, physical_cameras, logical_multi_camera (boolean), focal_lengths_mm (array<number>), zoom_min/zoom_max, zoom_range_source, preview_sizes/yuv_sizes/jpeg_sizes (array объектов width/height integer) |
| `physical_cameras[]` | id, focal_lengths_mm и при доступности sensor_width_mm/sensor_height_mm; при ошибке — error |
| `current_camera` | logical_id/requested_physical_id/active_physical_id (string/null), physical_ids, requested_zoom_ratio (number), current_zoom_ratio (number/null), switching (boolean), warning (string/null) |

При ошибке отдельного Camera2 ID элемент может содержать только `id`/`error`. Отсутствующие метаданные не обещаны одинаково оформленными: часть значений null, часть полей не добавляется, списки могут быть пустыми. Fallback zoom_min=1 явно помечен как предположение источника range. Инвентарь не доказывает поддержку комбинации потоков и фактическую оптику.

## Лабораторная галерея

Отдельная проверка чтения использует браузерный JSON `dronecv-sync-check-1`: run_id, геометрию, viewport, фактические смены `steps[]`, конец показа и завершённость. Она хранится отдельно от эталонов движения; Android-форматы не меняются. Подробный контракт — [проверка sync](../../lab/monitor_test/PROTOCOL.md#проверка-чтения-sync-кода). Браузерный импорт NDJSON дополнительно возвращает `event_integrity` с числом отсутствующих event_id, исходным dropped_count, признаками footer и нарушения последовательности; это производные данные импорта, не новый формат телефона.

Полноэкранный режим движения сохраняет эталоны в IndexedDB и выгружает отдельные JSON. Новый `dronecv-motion-run-3` разделяет покадровую траекторию `samples[]` и интервалы `sync_intervals[]`, сохраняет период кода и границу снятия. `scenario.version=simple-motion-v1`, геометрия и Android payload сохранены. Серия `dronecv-motion-series-1` объединяет версионированные эталоны в `runs[]`. Новый отчёт `dronecv-motion-scenario-report-2` использует `motion-scenario-v5` с оценкой рамок на времени экспозиции; временные доли учитывают движение по всей траектории. Для v2 сохраняются `motion-scenario-v4` и `dronecv-motion-scenario-report-1`. Схемы, единицы, интервалы часов и правила неизвестности канонически описаны в [протоколе движения](../../lab/monitor_test/PROTOCOL.md#7-движущаяся-цель).

Прежние `dronecv-motion-run-1`, Android JSON `dronecv-motion-android-1` и NDJSON читаются без переписывания метаданных. Для старых эталонов сохраняются критерий `motion-retention-v3` и отчёт `dronecv-motion-report-4`, описанный ниже. В новом сценарии режим берётся из Android-журнала; старые `maxima[]` не применяются. Отдельный модуль A/B хранит `dronecv-motion-ab-series-1` и комплект `dronecv-motion-ab-bundle-1`; он проверяет условия и сравнивает парные результаты без общего балла. [Схемы, метаданные, статусы и контрольные суммы A/B](../../lab/monitor_test/AB_COMPARISON.md). Данные фото/разметки и настройки формы используют прежнее хранилище галереи, а IndexedDB `dronecv-motion` хранит метаданные, порции шагов, сценарий повторения и состояние A/B. Экспорт эталонов служит резервной копией и переносом между браузерами.

Готовый импорт сохраняется атомарно в одной транзакции `runs`/`chunks`; текущий прогон использует отдельные начало, порции шагов и финализацию с начальным `complete:false`. Оболочка хранения содержит `key`, `source: local/import`, для новых локальных запусков `local_sequence`; `settings.lastLocalKey` указывает последний локальный запуск. Эти поля отделены от экспортируемого `run`, не участвуют в сравнении содержимого эталонов и не меняются импортом файла. Для прежних записей без порядка `history().chronology_unknown` показывает неизвестную хронологию, `last_local_run` остаётся null, если надёжного указателя нет. Записи доступны через общий экспорт и автоматически не удаляются. Канонические правила сохранения и восстановления: [протокол](../../lab/monitor_test/PROTOCOL.md#сохранение-и-подбор-эталона).

`MotionJournalStatus.codeReadability(journal)` считает кадры, прочитанные/отсутствующие коды и `run_ids` без JPEG и эталона. `timing(run,journal)` отдельно выдаёт соответствия шагам, чужие ID, нарушения порядка, зависшие шаги и `offset_lower_ms/offset_upper_ms/offset_uncertainty_ms`; `timing_status` равен `compatible`, `incompatible` или `insufficient_capture`. Неполнота записи и опыта хранится отдельно от фактически найденных временных ограничений. Эти результаты не требуют пространственных точек. В готовом отчёте `runs[].calibration_method` различает `automatic` и `manual`; при нескольких журналах калибровка и причины недоступности сохраняются раздельно. Определения трёх проверок находятся в [разделе синхронизации](../../lab/monitor_test/PROTOCOL.md#журнал-android-и-синхронизация).

### Ошибка центра в отчёте движения v4

Расширение `dronecv-motion-report-4` сохраняет `runs[]` и `maxima[]`, все прежние поля удержания и `criterion_version=motion-retention-v3`. Каждый элемент `runs[]` дополнен следующими объектами. Входы не меняются. Алгоритм и аппаратная приёмка описаны в [протоколе](../../lab/monitor_test/PROTOCOL.md#ошибка-центра-во-времени).

| Поле `center_error` | Смысл |
|---|---|
| `version` | `motion-center-error-v1`, независимо от версии критерия удержания. |
| `coordinate_space`, `units` | `upright_crop`, `camera_px`; оси вправо и вниз, W и H применяются отдельно. |
| `reference_center` | `center_of_aabb_of_four_projected_corners`: середина прямоугольника, охватывающего четыре проецированных угла экранной рамки. |
| `domain` | `visible_accelerate_cruise_brake`; длительности записанных шагов, без остановок и пустых фаз. |
| `weighting`, `quantile` | `duration_ns`, `inverse_weighted_cdf`: минимальная ошибка с накопленным весом не меньше q от оценённой длительности. |
| `uncertainty_method` | `invariant_over_all_common_offsets`: учитываются только значения, одинаковые при всех допустимых общих смещениях. |
| `statistics_scope` | `conditional_on_evaluated_time`; сводка относится только к оценённой части. |
| `mean_px`, `p50_px`, `p95_px`, `max_observed_px` | Среднее, взвешенные квантили, наблюдавшийся максимум в пикселях камеры; `null` при отсутствии оценённых интервалов. |
| `expected_ms`, `evaluated_ms`, `absent_ms`, `unknown_ms` | Область T, однозначно оценённое E, однозначное отсутствие координат A и неизвестность U; T=E+A+U, с погрешностью чисел JavaScript. A не выводится из порога IoU. |
| `coverage` | E/T, 0 при T=0; отображается рядом со статистикой. |
| `whole_run_statistics` | Те же четыре статистики только при A=U=0; иначе `null`. Численная ошибка отсутствующей рамки не определена. |
| `unavailable_reason` | Причина отсутствия численной сводки, иначе `null`. |
| `unknown_reasons_ms` | Непересекающиеся длительности по кодам причин: `offset_ambiguity`, `untrusted_interval`, `outside_capture_coverage`, `missing_frame_dimensions`, `conflicting_frame_geometry`, `invalid_reference_geometry`, `incompatible`, `insufficient_capture`. При нескольких возможных исходах используется `offset_ambiguity`. |

`provenance.source` хранит исходную схему журнала, `session_id`, `run_id`, `series_id`, `pair_index`, `slot`, `order`; недоступные идентификаторы равны `null`. Имя загруженного файла остаётся в `runs[].journal`. `geometry` сохраняет размеры upright crop. `calibration` содержит `screen_points` в пикселях canvas и `camera_normalized_points`; `scenario`, `conditions`, `photo` сохраняют условия эталона без вывода настроек камеры из текста оператора.

`provenance.android.records[]` сохраняет исходные `header`, `metadata`, `diagnostic_report`, `frame_geometry` с `event_id` и абсолютным строковым `event_ns`. Служебные массивы `frames`, `resources`, `tracking` исключены из диагностического отчёта; из калибровочного изображения сохраняются только размеры. Это происхождение настроек, не копия всей записи. Для старого JSON сохраняются корневые метаданные без массивов наблюдений и изображения. Временные строки не преобразуются в неточные числа; для расчёта по-прежнему вычитается начало через `BigInt`.

`android.fields` содержит доступные Git SHA/dirty, версию приложения, модель/asset/SHA, режим, confidence/NMS, backend/потоки, LK/периоды/TTL, устройство/Android и `camera_context`. Незаписанное поле равно `null`. Единственное непротиворечивое значение переносится из исходных структур, включая `diagnostic_report.model`; при разных ненулевых значениях поле равно `null`, а `android.conflicts` сохраняет варианты с типом источника и ID события. Все исходные варианты остаются в `records`, конфликт не разрешается выбором последнего. `camera_context_scope=latest_context_not_frame_bound`: requested/confirmed/latest параметры, идентификаторы камер, zoom, AF/AE и стабилизация сохраняют исходные имена и смысл; этот снимок не приписывается каждому кадру. `frame_geometry` остаётся отдельным источником crop/rotation/source dimensions; изменение сигнатуры геометрии или несовпадение размеров кадра делает ошибку центра неизвестной. Отсутствие этих дополнительных полей у старых файлов не создаёт выдуманных значений.

Галерея хранит выборку, settings, runs, trial и results в браузерном `localStorage` с префиксом `dronecv66v2.`. Это отдельное хранилище, не связанное с Android ViewModel. Экспорт JSON имеет `format="dronecv66-session-2"`. Порядок полей CSV задан в [results_template.csv](../../lab/monitor_test/results_template.csv). Назначение полей, единицы, null и правила TP/FN/FP/TN описаны в [протоколе](../../lab/monitor_test/PROTOCOL.md#5-размеры-и-экспорт).

В `runs[].trial` новых прогонов пилота сохраняются `pilot_condition` с условиями камеры при старте и `pilot_display` с размером окна в CSS px и DPR. Оба поля необязательны при чтении прежних записей. [Правила сравнения пилота](../../lab/monitor_test/PROTOCOL.md#сравнение-двух-прогонов-пилота).

Выборка содержит фиксированные image IDs; повторный прогон сохраняет порядок. Результат показа заменяется по паре `(run_id, step)` в массиве JavaScript; это программное правило, не SQL-ключ. Перед очисткой браузера экспортируйте JSON. Импорт восстанавливает подходящую sample и trial, сливает отсутствующие runs/results (результаты после подтверждения), не перезаписывает существующие ключи и не применяет корневые settings. Изображения/manifest не переносятся; перед новым прогоном настройки проверяются вручную. В quick-режиме `app_conf_threshold_pct` в записи равен null даже при наличии значения в скрытом поле настроек.

## Проверка файлов и ограничения

Сохранённый JSON можно синтаксически проверить `python3 -m json.tool /absolute/path/to/report.json` (рабочий каталог не важен). Анализатор Android дополнительно проверяет счётчики, агрегаты и сопоставимость, см. [тестирование](../development/testing.md). Unit/instrumented JSON tests проверяют serializer; они не подтверждают точность системных датчиков, отсутствие кадровых потерь или полевое качество детекции.

## Поток диагностической сессии `dronecv-session-timeline-1`

Итоговый отчёт `dronecv-coordinate-continuity-1`, JSON/CSV и определения метрик описаны в [анализе непрерывности](../guides/timeline-continuity.md). Формат входного журнала этим анализом не меняется.
Файловая идентичность, служебные Properties-метаданные, статусы и политика квот описаны в [архиве журналов](../guides/journal-archive.md). Они не добавляют полей в NDJSON.

Экспорт — UTF-8 NDJSON: один JSON-объект на строку с `schema`, `session_id`, `event_id`, `event_ns`, `type`, `data`. Все 64-битные идентификаторы и времена — десятичные строки; недоступные значения — `null`. `event_id` задаёт порядок приёма внутри сессии. `event_ns` является временем события в наносекундах `elapsedRealtime` и может идти не по порядку при асинхронной доставке. Его нельзя смешивать с календарным временем или неизвестными часами камеры. Заголовок `header` содержит `start_ns`, режим и базу часов; `session_end` содержит `stop_ns`, `recording_complete`, `experiment_status`, причину, число принятых и пропущенных записей и известные границы пропуска. Отсутствие корректного конца означает неполный файл.

Подготовка `state` и `discard` проверяет два независимых получателя: стенд и диагностику. `frame_geometry` хранит последний скалярный снимок для инвентаря и отправляется в timeline стенда/диагностики только по действующему токену соответствующей записи; tracking без timeline продолжает накапливать счётчики и ограниченную выборку, но не готовит потоковый JSON. Последнее состояние сохраняется независимо от записей, поэтому поздний `initial_snapshot` содержит исходные времена изображения, generation/source, текущую рамку либо `null` и сведения о последнем подтверждении YOLO.

Для `state`, `discard`, `frame_geometry`, `tracking` и `diagnostic_frame` событие принимается в существующую ограниченную очередь writer под прежними блокировками, а его JSON создаётся на потоке writer из неизменяемых метаданных. Очередь не удерживает кадры, пиксельные массивы или трекеры. Проверка токена повторяется при приёме; принятые события принадлежат конкретному writer, а Stop ставит конец после них. Переполнение учитывает пропуск без вызова сериализации. Предел очереди остаётся 4096 событий; границы пропуска не удерживают payload. Метки готовности и публикации фиксируются до отложенной сериализации: ожидание writer, JSON и диск не входят в задержку публикации. Прежний JSON диагностики сохраняет числовые Long; все времена в наносекундах и идентификаторы NDJSON записываются десятичными строками.

Экспериментальная запись стенда B из [QNN Camera LK](../guides/qnn-camera.md#парный-прогон-b-yolo--lk) использует существующие типы событий. В её `diagnostic_frame` время `completed_ns` относится к `elapsedRealtimeNanos` и совпадает с `event_ns`, `offset_ns` отсчитывается от `header.start_ns`, а опциональный `motion_frame_id` указывает на исходный `frame` той же записи. `ort_ms` содержит длительность инференса с копированием тензоров. Перед `session_end` дополнительное `metadata` содержит `tracking.track_updates` и `tracking.updates_fps_session`. В счётчик входят обычные публикации LK с координатами. Частота рассчитана за всю запись, включая участки поиска. Коррекции по YOLO, очистки рамки и начальный снимок в счётчик не входят.

В новом диагностическом отчёте `model.execution_provider` согласован с `metadata.execution_provider`. Значения `CPU` и `QNNExecutionProvider` относятся к YOLO. Для эксперимента до первого выполненного инференса провайдер неизвестен. LK остаётся на CPU.

`state` фиксирует публикуемое приложением состояние: `publication_ns`, причину, поколение и источник камеры, идентификаторы кадра, нормализованный `box` или `null`, источник результата, время изображения, базу часов, время входа, причину непригодности времени, идентификаторы и время изображения принятого подтверждения YOLO, время его принятия и кадр детектора. Начальный снимок относится к моменту начала записи, а его изображение может быть старше записи. Повторная публикация сохраняет исходное время изображения. Таймерная очистка может не иметь кадра. Запись состояния — наблюдение за состоянием внутри приложения; подтверждение идентичности физической цели требует независимого эталона.

### Границы публикации StateFlow

Новые `state` с `timing_semantics="stateflow_assignment_v1"` разделяют границы на шкале `elapsedRealtimeNanos`:

| Поле | Граница |
|---|---|
| `result_ready_ns` | Готовность результата обработки до подготовки публикации; `null` для очистки |
| `signal_publication_ns` | Метка непосредственно перед присваиванием YOLO-сигнала в `signals`; `null` для LK и очистки |
| `state_publication_ns` | Метка непосредственно перед присваиванием соответствующего результата в `state` |
| `observation_publication_ns` | Исходная публикация наблюдаемого состояния; равна `state_publication_ns` |
| `publication_ns` | Граница события состояния для восстановления интервалов; для обычного обновления равна `state_publication_ns`, для `initial_snapshot` равна времени снимка |

Метка перед присваиванием учитывает предшествующую подготовку. Она не включает выполнение подписчиков, вызванных этим присваиванием, и не измеряет отрисовку. Каналы `signals` и `state` могут обновляться в разное время: синхронные подписчики `signals` и подготовка последующего LiveState входят в задержку до `state`, но не до `signals`. Задержки до сигнала используют границу `signals` у YOLO и границу `state` у LK; они не являются задержками отображения. В `initial_snapshot` времена готовности и исходных публикаций сохраняются вместе с исходными `capture_ns`, `analyzer_entry_ns`, `last_yolo_capture_ns` и `last_yolo_analyzer_entry_ns`; начало записи не омолаживает изображение или подтверждение YOLO. Для коррекции времена текущего наблюдения LK и кадра запроса YOLO остаются разными полями.

Управляющие вызовы из синхронного подписчика StateFlow выполняются после завершения внешней транзакции публикации контроллера под тем же монитором. Это относится к началу записи, изменению конфигурации и Stop, истечению срока координат, закрытию и смене источника. Сначала завершается обновление состояния и сохранение его метаданных, затем выполняются отложенные запросы. Поэтому update сохраняется перед вызванной подписчиком очисткой, а новая запись получает `initial_snapshot` уже опубликованного наблюдения. Более раннее событие обновления не попадает после снимка в новую запись. `newSource()` резервирует уникальный идентификатор до применения отложенного переключения; очередь завершается до выхода из внешней транзакции. При выполнении отложенного начала записи повторно проверяются `closed` и `active`. Изменение порога сохраняет запрошенное значение, но читает `active` при исполнении команды на её месте в FIFO; применение конфигурации не ставится повторно в конец очереди. Для принятой актуальной ошибки детектора сначала инвалидируются прежние результаты и готовится ERROR, затем фиксируется граница присваивания `state`, публикуется ERROR и принимается очистка `detector_error` в текущую сессию. Только после этого вызывается `onFailure`, который может завершить диагностику; ожидание writer под монитором не требуется. Устаревшая ошибка не вызывает обработчик завершения новой сессии. В CameraScreen завершение диагностики при ошибке детектора принадлежит только этому `onFailure`: наблюдение ERROR в Compose не вызывает независимый `diagnostics.stop()`, поскольку оно может опередить приём очистки. Пользовательская остановка, Stop/restart, смена порога, ошибка камеры, lifecycle pause и уход с экрана сохраняют свои отдельные пути завершения.

Без `timing_semantics` анализаторы читают историческую границу `publication_ns` по прежним правилам. Отсутствующие времена готовности и присваивания не восстанавливаются из неё или `event_ns`; старым журналам не приписывается точность нового контракта. Новые явные метки проверяются как целые наносекунды до относительного преобразования. Неизвестная экспозиция и несовместимая база часов сохраняют `null` и причину; смещение между часами не подбирается.

В диагностическом `target_signal` тот же маркер сопровождается `result_ready_ns` и `signal_publication_ns`; последний равен `signal_dispatch_ns`. В tracking sample маркер сопровождается `result_ready_ns` и `state_publication_ns`, равным его `signal_dispatch_ns`. Маркер присутствует только при наличии измерения. Анализатор диагностики проверяет их порядок и выводит `timing_semantics_counts`: число измерений `stateflow_assignment_v1` отдельно от `historical_dispatch_boundary`. Общие сводки задержек сохраняют прежние имена; эти счётчики позволяют отличить журналы с прежней границей от новых.

`frame` и `detection` содержат данные стенда; `publication` поддерживает его прежний расчёт и может дублировать `state`. `metadata` содержит доступные метаданные и калибровочный кадр, если он получен. Время публикации регистрируется при изменении внутреннего состояния контроллера, не является временем отображения на экране. Полнота записи, завершение опыта и пригодность метрики различны: `recording_complete` не означает успешного сопровождения, `experiment_status=interrupted` допускает полный записанный префикс; `not_observed` означает, что приложение не определяет завершение внешнего опыта, а задержка экспозиции требует совместимой базы времени. Пропуски или отсутствие конца исключают подтверждение полного прогона.

Новые диагностические заголовки содержат `diagnostic_report_required=true`, `android_sdk`, `build_type` и фактический `warmup`; завершение сохраняет одну запись `diagnostic_report` с полным объектом `schema_version=1` перед `session_end`. Она включает `camera_input`, параметры сборки/прогрева, кадровые сигналы с confidence, стадии и ресурсы. Запись сериализуется в фоне вне ограниченной очереди; её отсутствие или повтор при явном требовании делает журнал неполным. Это тот же архивный файл, поэтому размер, квоты, удаление и защита экспорта общие. Старые и аварийные файлы без отчёта сохраняют неизвестность; отсутствующие поля не заменяются нулями.

Writer атомарно относительно `finish()` выбирает следующую завершающую операцию: итоговый отчёт или footer после опустошения очереди. Отчёт остаётся ожидающим до успешной записи; сериализация и I/O выполняются вне монитора. Footer допускается только после отчёта и при `accepted_count == written_count`; оба счётчика включают итоговый отчёт, но исключают footer. Пропуски делают `recording_complete=false`. Архив получает `onClosed(complete=true)` только после записи footer и успешного закрытия потока без ошибок. Ошибка закрытия может возникнуть после записи footer: сохранённая строка `recording_failure` отменяет его признак полноты при экспорте и чтении.

Python-анализатор принимает корневой `schema_version=1` и новые NDJSON с полным `diagnostic_report` для анализа производительности и `--compare-threads`, в том числе совместно. Он проверяет полноту, единственность отчёта и совпадение его метаданных с заголовком/концом выбранной сессии. Исторические и motion-NDJSON без отчёта допускают только анализ временной шкалы. Он выдаёт интервалы `state` до конца записи и явные ошибки целостности. До первого снимка состояние неизвестно. При пропусках переходы могут находиться в неизвестных местах: анализатор консервативно помечает все интервалы как неизвестные и отдельно сохраняет наблюдённые координаты. Строка `recording_failure` после завершающей строки также делает запись неполной. Стенд продолжает принимать `dronecv-motion-android-1` и дополнительно читает этот поток, выполняя вычитание времён в `BigInt` до преобразования разностей; исходные идентификаторы сохраняются строками. Критерий `motion-retention-v3` не изменён.

Стенд восстанавливает переходы из `state`, включая `initial_snapshot` и результаты работы, начатой до записи. Совпадающие по `publication_ns` и координатам `publication` учитываются один раз. Начальный снимок не создаёт детекцию или захват. До первого состояния координаты неизвестны; явный `box=null` означает известное отсутствие рамки. В `state.frame_id` находится идентификатор контроллера, а `motion_frame_id` ссылается на `frame.frame_id` журнала. Для начального снимка ссылка на кадр текущей записи отсутствует; другие ссылки вне записи сохраняются с `frame_reference=outside_recording`, без подстановки идентификатора контроллера.

До вычисления относительного `capture_ns` импортёр проверяет `timebase=elapsed_realtime`, положительность метки и её положение не позже `analyzer_entry_ns`. Затем вычитает `start_ns` через `BigInt`. Непригодная экспозиция даёт `null`; исходная строка остаётся в `raw_capture_ns`. Вход в анализатор не заменяет экспозицию при сопоставлении часов.

`resource` содержит `offset_ns` (строка, наносекунды относительно начала измерений), `pss_kb` (KiB), `thermal_status` (код Android), `battery_percent` (проценты), `battery_status` (код Android BatteryManager) и `battery_temperature_c` (градусы Цельсия батареи, не CPU). Недоступные измерения представлены `null`.

Аварийный экспорт добавляет `recording_failure` с причиной после последней строки, в том числе после `session_end`; разделитель строки добавляется только при необходимости. Python читает все исходные байты для SHA-256, сохраняет ошибки пустых, повреждённых и обрезанных строк и продолжает чтение доступных полных строк. Восстановление читаемой части не восстанавливает полноту: при повреждении, разрыве идентификаторов или отказе записи интервалы консервативно неизвестны. Наблюдённая рамка сохраняется отдельно как `observed_box`.

Предупреждение о целостности в Android хранится отдельно от результата экспорта. Потери очереди и ошибки writer сохраняют предупреждение после Stop и повторных сохранений; сообщение «Журнал экспортирован» в архиве означает успешное копирование и закрытие назначения с сохранением подтверждения, а не полноту NDJSON. Атомарные обновления UI проверяют идентификатор сессии и не берут блокировки владельца из callback writer. Новая сессия сбрасывает предупреждение предыдущей.

## Стендовая запись `bench_measurement` v1

Экспорт — UTF-8 NDJSON одного измерения. Первая строка `type="bench_measurement"`, `version=1` содержит `id` записи, `clock="elapsed_realtime_ns"`, описание `sensor` и `device`, `started_ns`, `stopped_ns`, `end_reason`, `dropped`, `usb_start_total`, `usb_end_total`, `usb_recording_dropped`, `pre_start_gyro_excluded` и `pre_start_visual_excluded`. `dropped` считает переполнение отдельного ограниченного буфера IMU/B. Счётчики `pre_start_*_excluded` учитывают положительные timestamps до начала записи; нулевые и отрицательные timestamps остаются для отказа проверки. `end_reason` отличает завершение оператором от прерывания.

Времена и идентификаторы сериализуются числовыми целыми JSON, включая 64-битные `Long`; при разборе нужно сохранять их точность. Наносекунды относятся к монотонной шкале Android `elapsedRealtimeNanos`, не к календарному времени. Порядок строк буфера отражает доставку и не обязан совпадать с порядком timestamps между разными источниками.

| `type` | Поля и единицы |
|---|---|
| `gyro` | `timestamp_ns` — время SensorEvent, `receive_ns` — время получения; `x_rad_s`, `y_rad_s`, `z_rad_s` — угловая скорость в радианах/с, `accuracy` — код Android. |
| `visual` | `timestamp_ns`, `receive_ns`, `source`, `generation`, `sequence`, `track`, `x`, `width`, `height`, `timebase`, `issue`, `last_yolo_ns`, `normalized_error`, `reason`, `geometry`; неизвестные значения — `null`. `x` в пикселях, ошибка `(centerX−width/2)/width` безразмерна. `geometry` содержит `logical_id`, `physical_id`, `zoom`, `sensor_crop`, `stabilization_off`, `crop`, `rotation`, `width`, `height` снимка экспозиции; rotation — градусы. |
| `loss` | `receive_ns` и `source` сообщают о потере визуального потока или ошибке гироскопа; такие события не скрываются при анализе. |

После этих строк добавляется заголовок `usb_trace` и удержанный суффикс исходных USB/bench-событий в [формате USB-трассы](#usb-трасса-и-djifollow), включая raw-байты как `hex`, длины и усечения. Заголовок USB сохраняет глобальный `dropped` кольца. Значения `usb_start_total` и `usb_end_total` — глобальные `dropped + размер кольца` в начале и конце; `usb_recording_dropped` — потери за время этой записи с учётом удержанного суффикса, либо `null` при недостоверном счёте. Старые глобальные потери не означают автоматически потери новой записи. Неполные байты, потери или прерывание не подтверждают опыт. [Порядок серии ± и пределы интерпретации](../development/dji-follow-prototype.md#практический-профиль-неподвижного-стенда).

## USB-трасса и DjiFollow

Существующий debug-экспорт «Экспорт трассы USB» сохраняет UTF-8 NDJSON с заголовком `type="usb_trace"`, `version=1`, `clock`, `dropped`. Это отдельный ограниченный снимок памяти, без `session_end` архивного timeline. Android указывает `clock="elapsed_realtime_ns"`; старые Android-файлы и общий JVM-экспорт по умолчанию указывают `monotonic_ns`. Новая метка не меняет базу старых файлов.

USB-строка содержит числовые целые `start_ns`, `end_ns`, `operation_id`, `fragment`, `dji_sequence`, `requested`, `actual`, а также `kind`, `phase`, `hex`, `truncated_bytes`, `detail`; необязательные значения равны `null`. Метки OUT/IN ограничивают вызов USB, а не физическую передачу CAN или движение. `actual` и полнота SDK-пакета проверяются отдельно от попытки OUT. Значения ns следует читать без потери целочисленной точности.

События стендового импульса DjiBench дополнительно помещаются в то же кольцо как `kind="bench"`; `bench_end` включает `phase` и ограниченное `message` ошибки. Их время внутри `detail` и исходный RX не являются временем физического движения или sensor timestamp. События logcat DjiFollow дополнительно помещаются в то же кольцо как `kind="follow"`, без байтов USB. `detail` сохраняет исходную строку `time_ns=<целые ns> event=<имя> ...`. Внешние `start_ns`/`end_ns` такой строки означают вставку в кольцо после доставки сообщения; время события берётся из `time_ns`. Поля FOLLOW:

| Событие | Поля и единицы |
|---|---|
| `observation` | `sequence`, `source`, `generation`, `track`, `revision`; `capture_ns`, `publication_ns`, `confirmation_ns`; `error=(centerX−width/2)/width`, `error_y=(centerY−height/2)/height`: безразмерные смещения upright crop, вправо/вниз положительные; `error_y=null`, если `verticalError` не передан; BAdapter передаёт Y и в legacy yaw режиме |
| `tx_commit` | SDK `sequence`, `yaw_tenths` и для 2D также `pitch_tenths` в 0,1 degree/s; `roll=0`; для команды по наблюдению также `capture_ns`, `observation_sequence`; для zero после отзыва `reason=revocation` |
| `first_out` | SDK `sequence`, номер фрагмента и размер; отмечает границу перед вызовом write, не подтверждает доставку |
| `ack`, `zero_ack`, `tx_result`, `tx_uncertain`, `revoke` | SDK sequence там, где он известен; исход/причина; не содержат подтверждения физического покоя |
| `yaw_received` | SDK `sequence`, `received_ns` после возврата полного пакета из транспорта, `yaw` и `unwrapped` в degree; время датчика неизвестно |

FOLLOW передаёт yaw speed, а в 2D также pitch speed; roll всегда нулевой, в legacy yaw режиме pitch тоже нулевой, `focal=false`. Все три оси входят в команду. История команд восстанавливается из отдельных `tx_commit`; прежний длинный список `history` в `yaw_received` больше не дублируется. Логическое начало не доказывает фактический OUT, а нули не доказывают удержание остальных осей.

Кольцо удерживает 2048 записей; USB payload ограничен 512 байтами, `detail` 512 символами. `dropped` считает вытесненные записи, `truncated_bytes` усечённый payload. Усечение detail не имеет отдельного счётчика; критичные FOLLOW-сообщения должны помещаться в лимит. Очередь FOLLOW допускает 1024 события; `event=log_overflow dropped=...` сообщает о её потерях. При потере, критичном усечении или отсутствии исходного/конечного участка полный опыт не подтверждается. Кольцо общее для байтов и сообщений, поэтому длительность сохраняемого окна зависит от нагрузки; файловая долговечность появляется только после успешного экспорта.

Порядок строк отражает доставку, а не обязательно порядок физических событий. Камеру сопоставляют по исходным временам и идентификаторам одного source/generation. SDK sequence чтения yaw связывает только запрос с его ответом; это другой номер, чем у команды speed. С командами yaw сопоставляют по `received_ns` и временной истории, сохраняя неизвестный возраст измерения датчика. Время получения не используется как метка измерения. [Достаточность записей, часы, блокер скорости и ручной протокол](../development/dji-follow-prototype.md#достаточность-записей-для-калибровки-dji).

## События одноразового поворота

Ручной поворот DJI в debug-сборке может добавить событие `dji_turn_framing`: `x_before_percent`, `x_after_percent`, `yaw_delta_degrees`, `reason` (недоступные значения — null). Событие относится только к записи, активной при нажатии. Правила пары — [ручной поворот](../guides/read-dji-attitude-vivo.md#один-поворот-dji).

Локальный debug-опыт добавляет необязательные `one_turn` в NDJSON. Источник координат остаётся `state`; дополнительный аудит не меняет расчёт его интервалов. [Поля и исходы](../guides/one-turn-yolo.md#диагностика-и-протокол).

## Сеанс автоцентрирования в симуляторе

Отладочный сеанс записывается отдельным диагностическим файлом NDJSON. В `header.data` указаны `mode="centering_simulation"`, `simulation=true`, строковое `start_ns` и `clock="elapsed_realtime_ns"`, `dead_zone_percent` и `step_limit`. Для источника задаются `target_source="yolo"` или `"yolo_lk"` и `max_frame_age_ms`.

События `centering_simulation` содержат `simulation=true` и `kind`. В `frame` записана исходная метка `captured_ns` строкой или `null`. Смещение `offset_percent` равно `(center.x / width - 0.5) * 100` или `null` при отсутствии координат. При событии потери LK во время шага сеанс завершается с `target_lost` и `offset_percent=null` в `finished`, даже если отдельная строка `frame` для потери не записана. Для обоих источников дополнительно записываются строковые `frame_id`, `source_id`, `signal_publication_ns` и `capture_to_signal_ms` числом или `null`. `frame_ignored` содержит те же поля, `reason` и строковое `required_after_ns` с границей времени захвата. `step_requested` добавляет номер `step` и `direction` к полям кадра. В `step_completed` указаны номер шага и строковое `completed_ns`, а для сеансов с YOLO также позиция симулятора `simulated_position_steps` в шагах от начала сеанса. В `finished` записываются `reason`, `completed_steps` и последнее смещение. Сразу за ним идёт `session_end`. Ручная остановка и смена источника или настроек завершают сеанс с `interrupted=true`. [Запуск и проверка](../development/testing.md#автоцентрирование-в-симуляторе-dji).

По `header.data.mode` браузерный стенд и Python распознают запись как «Симуляция DJI». В сводке `completed_steps` считает записанные события `step_completed`. `offset_percent` берётся из `finished` и остаётся `null`, если его нельзя прочитать из единственного `finished`. `stop_reason` хранит код из `finished` или `session_end`, а `stop_label` содержит его подпись. Последовательность событий, пропуски и завершение записи проверяются общим импортёром NDJSON. Браузер выводит такие сводки в массиве `simulations`. Python включает сводку в `centering_simulation`.

В целой записи симуляции единственный `finished` стоит непосредственно перед `session_end`. Оба события должны содержать одинаковый непустой `reason`. В `finished.completed_steps` ожидается целое неотрицательное число, равное числу записанных `step_completed`. При нарушении импортёр выставляет `recording_complete=false`, помечает сводку `confirmed=false` и сохраняет конкретные причины в `integrity_errors`. Согласованная ручная остановка сохраняет целостность записи с `interrupted=true`.

## Импорт калибровочного пакета FOLLOW

Текстовый формат debug-импорта, ограничения источника и шаблон без измерений описаны в [прототипе FOLLOW](../development/dji-follow-prototype.md#импорт-пакета-и-привязка-к-экспозиции). Значения пакета и SHA-256 не удостоверяют физический опыт.
