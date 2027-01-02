# SkyTaps — рабочий журнал проекта

Последнее обновление: 2026-12-23
Основная ветка работы: `next-integrated-assistant`
Репозиторий: https://github.com/vadimik1969-coder/skytaps
Текущий интеграционный план: `NEXT_INTEGRATED_RELEASE.md`

Этот файл — постоянный журнал проекта. Перед продолжением работы после перерыва сначала читать его, затем сверять фактическое состояние ветки, коммиты и GitHub Actions. После каждого существенного изменения, обнаруженного дефекта, теста или сборки обновлять журнал отдельным коммитом.

## 1. Цель проекта

Сделать один полноценный Android-помощник на Redmi Note 9 (Android 12):
- Gemini — единственный разговорный интеллект, голос и понимание естественной русской речи/экрана в режиме Gemini.
- Контроллер SkyTaps — владелец состояния задачи, очереди, отмены, проверки результата и памяти опыта.
- SkyTaps executor — подчинённый исполнитель действий на телефоне через Accessibility; не конкурирует с Gemini за речь.
- Русский язык поддерживается наравне с английским.
- Помощник не заявляет об успехе без подтверждения фактического результата.
- Помощник учится на проверенном опыте, ошибках и исправлениях пользователя; не закрепляет неудачи как успешные инструкции.

## 2. Обязательные ограничения работы

- Работать только в `next-integrated-assistant`.
- `main` не менять, не делать merge.
- Не подписывать APK и не публиковать Release.
- Пользователь хочет один полноценный unsigned/debug APK, а не серию промежуточных сборок.
- Не просить пользователя выполнять действия, пока это не требуется для установки/проверки готовой сборки.
- Не объявлять изменение, тест, сборку или действие завершёнными, пока это не подтверждено фактическим результатом.
- При прерывании сессии продолжать по этому журналу и сверять реальное состояние репозитория, а не полагаться только на историю чата.

## 3. Диагностические дефекты из пользовательского журнала

Журнал голосовой сессии от 2026-12-23 (временные метки в исходном логе):
1. Много `speech final unmatched`: распознанная речь часто не связывается с понятной командой/ходом.
2. Много `spoken action had no tool`: Gemini говорит об действии, но соответствующий tool call отсутствует.
3. Много `tool needs current controls`: команды TYPE/TAP/DOWN/BACK не проходят проверку свежести controls; последовательности останавливаются.
4. После `tool stopped UserNotice` встречаются поздние tool calls с `active=false`; возможна обработка запоздавших команд после отмены/завершения хода.
5. Повторяются `manual takeover event 4096`; 4096 соответствует Accessibility scroll event. Нужно отличать пользовательскую прокрутку от жестов/обновлений, вызванных самим помощником. Не считать одно событие доказательством реального перехвата управления.
6. Много `provider interruption` и reconnect/resumed; требуется безопасное восстановление задачи после разрыва связи без потери контекста и без повторения старых действий.
7. Встречаются повторные launch и tool-вызовы; необходимо исключить дублирование/устаревшие действия.
8. Главный риск правдивости: модельный `DONE` мог приводить к ответу `Done.` после любого ранее выполненного шага, хотя конечный результат задачи не подтверждён.

## 4. Что уже изменено в коде

Изменения внесены в `next-integrated-assistant`; проверить по фактической истории коммитов перед дальнейшими правками.

- `PhoneService.kt`: пассивный Accessibility `TYPE_VIEW_SCROLLED` больше сам по себе не считается ручным перехватом и не отменяет задачу. Явные click/long-click события по-прежнему могут считаться takeover. **Требует проверки на устройстве:** пользовательская прокрутка во время работы теперь не прерывает задачу автоматически; нужно убедиться, что это не мешает безопасному ручному вмешательству.
- `PhoneService.kt`: ответ Gemini `Kind.DONE` больше не принимается как доказательство выполнения; при нём фиксируется `attempted_unverified/model_claim_only` и возвращается сообщение о неподтверждённом результате.
- `ExperienceBook.kt` добавлен как отдельная модель памяти опыта. Хранит package приложения, обобщённую категорию задачи, допустимые типы действий, исход и категорию доказательства; не хранит продиктованный текст и дерево экрана.
- `MemoryStore.kt`: опыт хранится отдельно от user facts через отдельный `AccountFile` с encryption namespace `skytaps.experience.v1`; добавлены чтение, запись, recall, reject, forget и clear.
- `PhoneService.kt`: уроки передаются visual planner; ошибки/неподтверждённые действия сохраняются как неуспех; подтверждённый запуск приложения может сохраняться как verified; фразы пользователя о том, что действие не сделано/сделано неверно, направляются в rejection path.
- Добавлены unit tests для приватности, областей применения уроков, сериализации, фильтрации неизвестных действий/исходов, отклонения и удаления уроков.
- `NEXT_INTEGRATED_RELEASE.md` содержит общий список требований и критериев приёмки.

Важно: наличие изменений в ветке не означает, что они уже прошли компиляцию, тесты или проверку на телефоне. Статус каждой проверки вести отдельно ниже.

## 5. Последняя известная сборка

- GitHub Actions run: #54, run ID `51445510217`
- Ссылка: https://github.com/vadimik1969-coder/skytaps/actions/runs/51445510217
- Branch: `next-integrated-assistant`
- Head commit: `1177a893a86a8c9138a13010c7236347cf48765a`
- Последний проверенный статус на момент записи: `in_progress` (2026-12-23 21:45:50 UTC).
- APK ещё не подтверждён как собранный/доступный. Не давать ссылку на артефакт, пока не получены завершённый workflow и точный artifact.
- После завершения проверить job conclusion, тесты, APK artifact и его тип (unsigned/debug). Если ошибка — записать полный существенный фрагмент лога, исправить причину и дождаться новой сборки.

## 6. Что ещё нужно сделать

### Критически важно до выдачи APK
- [ ] Проверить результат run #54: workflow завершён, все необходимые тесты зелёные, debug APK реально опубликован как artifact.
- [ ] Исправить любые ошибки компиляции/тестов, найденные в run #54.
- [ ] Реализовать полноценную controller-owned truth gate: отдельные состояния requested / attempted / dispatched / screen-changed / outcome-verified; конечное completed=true только после проверки конечного результата.
- [ ] Убрать возможность, чтобы модельный текст, `DONE`, tool response или единичный tap приводили к голосовому заявлению об успехе.
- [ ] Для форм: проверить точное значение поля до отправки и фактическую сохранённую запись/значение после отправки.
- [ ] Проверить поздние tool calls: отменённый/закрытый epoch не должен исполнять команды; все инструменты должны быть привязаны к актуальному идентификатору хода/эпохи и свежему observation.
- [ ] Проверить поведение при provider interruption/reconnect: не повторять автоматически неясные действия; восстановить состояние по новому экрану и текущей задаче.
- [ ] Проверить, что распознанная команда не теряется между speech transcript и Gemini tool call; изучить причины `speech final unmatched` и `spoken action had no tool`.
- [ ] Пересмотреть модель takeover: различать пользовательские действия и scroll, инициированный самим приложением/исполнителем; проверить ручную прокрутку и ручной tap на телефоне.
- [ ] Проверить, что experience lessons не подсказывают повторять rejected/failed действия; verified lessons всегда требуют нового осмотра и валидации target.
- [ ] Провести тесты на Redmi Note 9 / Android 12 после получения готового APK.

### Другие требования общего релиза
- [ ] Русские команды отключения: короткое прощание, остановка live session, прослушивания и освобождение микрофона.
- [ ] Улучшить запуск приложений по установленному launcher inventory, русским/английским именам и вариантам произношения.
- [ ] Screen observation по запросу; без постоянной передачи кадров по умолчанию.
- [ ] Камера по запросу, переключение фронтальная/задняя, явное включение/выключение.
- [ ] Проверить восстановление разрешений/служб после перезагрузки Xiaomi/Android 12.
- [ ] Проверить сценарий приложения «Траты»: ввод данных, проверка поля, добавление, наличие новой строки в таблице.

## 7. Журнал изменений и проверок

### 2026-12-23 — анализ диагностического лога
- Получен большой лог Gemini voice session.
- Зафиксированы дефекты: unmatched speech, spoken action without tool, stale controls, поздние inactive tool calls, scroll takeover event 4096, provider interruptions, дублирующиеся действия и потенциальный ложный DONE.
- Сверено с текущим `PhoneService.kt`, `PhoneTurn.kt`, памятью и release plan.

### 2026-12-23 — первая серия исправлений
- Убрана трактовка одного scroll event как автоматического manual takeover.
- Модельный DONE переведён в attempted_unverified, а не success.
- Добавлена отдельная зашифрованная память опыта и путь для user correction/rejection.
- Добавлены тесты ExperienceBook.
- Commit, связанный с запуском workflow #54: `1177a893a86a8c9138a13010c7236347cf48765a`.
- Проверка: workflow #54 был `in_progress` на момент записи; результат ещё не подтверждён.

### 2026-12-23 — создание постоянного журнала
- Создан `PROJECT_JOURNAL.md` в корне репозитория.
- Дальнейшая работа должна обновлять этот файл по итогам каждой существенной задачи/теста/сборки.

## 8. Правило обновления журнала

Каждое новое изменение фиксировать в формате:
- дата;
- обнаруженный дефект или требование;
- причина (только если подтверждена);
- что изменено (файлы/коммиты);
- что проверено и точный результат;
- что осталось проверить;
- ссылка на workflow/artifact при наличии.

Не переносить задачу в «сделано» только потому, что код написан. Статусы:
- **Implemented** — изменение внесено в код;
- **Build passed** — сборка прошла;
- **Tests passed** — соответствующие тесты прошли;
- **Device verified** — пользователь проверил на телефоне и подтвердил;
- **Blocked** — указать конкретную причину.

Ни один пункт не считать Device verified без обратной связи пользователя.

### 2026-12-23 — разбор и исправление workflow #56
- Run #56: `51446232319`, commit на входе `69c549ba25b6138f60e0f7b1c821e3a1177b5fdd`; conclusion: `failure`.
- Автоматические проверки release planning прошли; Gradle дошёл до unit tests. Падение: `ExperienceBookTest.lessonsAreScopedByAppAndIntent`, строка 34; 235 тестов, 1 failed. APK не создан, upload debug/release APK пропущен.
- Причина в классификаторе `ExperienceBook.intentOf()`: общее слово `запись` содержало подстроку `запис`, поэтому поисковая команда «Найди запись» ошибочно классифицировалась как `data_entry` раньше, чем проверялся поисковый глагол.
- Исправлено в `ExperienceBook.kt`: поисковые глаголы проверяются раньше существительных/глаголов ввода; добавлены «найти» и «ищи».
- В `ExperienceBookTest.kt` добавлен отдельный тест приоритета поискового глагола: «Найди запись»/«Поиск записи» → `search`, «Добавь запись» → `data_entry`.
- Коммиты исправления: `d2836502226e17a1015d56345caa6d13665aa30f`; тест: `59dfca4ae9923ef053979e6abffee9f919e77d1a`.
- Статус: **Implemented**. Повторная CI-сборка после исправления ещё не подтверждена. Не выдавать APK и не считать тесты пройденными до зелёного workflow.


### 2026-12-24 — workflow #59 and explicit Gemini↔executor contract
- Проверен workflow #59 (run ID `51447645778`, head `f233ac00a43148d39c6f405c60fb415818a7d7fa`): `completed/success`. Успешно завершились автоматические checks, lint и сборка APK.
- Получены артефакты: `skytaps-debug`, `skytaps-unsigned`, `reports`. Это подтверждает сборку, но не проверку на устройстве.
- Уточнён контракт инструмента Gemini: phone tool прямо описан как «руки» Gemini; контроллер возвращает отдельные `actionStatus` и `taskStatus`. Обычный tap/type/point action явно возвращает `completed=false`, пока сама пользовательская цель не подтверждена. В ответе coordinate action также добавлены те же статусы.
- В `Realtime.kt` добавлено требование продолжать задачу по свежему экрану и не путать успешную отправку отдельного действия с выполнением всей просьбы.
- В `PhoneService.kt` обычные действия теперь возвращают структурированный незавершённый статус вместе со свежим observation; это помогает Gemini понимать, что исполнитель выполнил только один шаг и ждёт следующего решения.
- В `.github/workflows/android.yml` отключена отмена предыдущего CI-run при новом push (`cancel-in-progress: false`), чтобы новая правка не прерывала текущую проверку.
- Статус изменений: **Implemented**. Новый CI ещё не запускался; сборка и unit tests для этих изменений ожидаются в следующем workflow. Device verification — **не выполнена**.


### 2026-12-24 — close two false-completion paths
- Обнаружено: подтверждённое пользователем действие (`confirm`) завершало весь ход со значением `completed=true`, хотя подтверждалось только само действие, не конечная цель.
- Исправлено: после `confirm` контроллер возвращает свежий экран, `actionStatus=action_verified`, `taskStatus=in_progress`, `completed=false`; Gemini должен проверить цель.
- Обнаружено: ветка отправки сообщения выставляла `completed=true`, даже когда `sendDraft()` прямо возвращал `Delivery is unverified` либо только факт очистки черновика.
- Исправлено: отправка теперь возвращает `completed=false`, `taskStatus=attempted_unverified`, `deliveryStatus=unverified`, запрещает автоматический повтор и требует честно сообщить о неподтверждённой доставке.
- Статус: **Implemented**; автоматическая проверка этих правок ожидает CI. Реальная проверка устройства не выполнена.

## 2026-12-24 — audit after build #61

- Verified branch head before edits: `9cefd56770efa079fbae037f3435d69a22afcbd6`; GitHub Actions run #61 (`51449743166`) completed successfully on `next-integrated-assistant`. The test/lint/build job passed; release-signing job was skipped. CI produced debug and unsigned artifacts automatically, but no APK was handed to the user and no device test was requested.
- Confirmed `main` was not modified. The integration branch was 98 commits ahead of main at the time of comparison; no merge was performed.
- Audit finding: the Gemini `watch` tool path previously returned `completed=true` immediately after sending a media pause key, without checking playback state.
- Fix committed on this branch: `230bcd6a94d020decc510433c9f8b655e05b2b35`. After finding the requested moment and dispatching pause, the controller now captures a fresh screen, returns `completed=false`, marks `attempted_unverified / pause_dispatched`, and instructs Gemini to verify actual paused state before claiming success. It no longer ends the turn or speaks a success claim at dispatch time.
- Validation status for this fix: source update confirmed on the target branch; automated tests/build not yet run. Do not create/share an intermediate APK. Continue auditing special completion paths (media activation, panel transitions, photo capture, launch, sendDraft, approval) before the single final CI build.
- Further audit finding: `activateMedia(PLAY_VIDEO)` previously returned “Video playback requested” even when it had not confirmed playback; after a second Play tap it did not inspect the final state. Added `Screen.videoPlaybackActive()` based on an explicit clickable Pause control/known pause view IDs, then re-reads the screen after activation and fails truthfully if playback cannot be confirmed. Commit: `397d27e5057f09b5bbe1cb95125346b08b589aae`.
- Added unit coverage for explicit playback evidence (Pause label/ID accepted; Play-only and disabled Pause rejected). Commit: `d0e34eea63e1937fc7897a7e42a9f634ee6ba4a7`. These commits have not yet been compiled or tested by CI; final verification remains pending.
- Further audit finding: the voice-approved action runner could return `completed=true` immediately after the approved tap changed the screen. This was too strong for sensitive actions (including sending) because approval plus an immediate UI change is not proof of the requested final outcome. Updated `runApproved` to return a fresh controller observation with `completed=false`, `taskStatus=in_progress`, and `actionStatus=action_verified`; the tool bridge now preserves that observation instead of converting it into a terminal result. Gemini must inspect and verify the requested outcome. Commit: `445bdc02e0b087a75e9c43a4b83cf033ffc6557d`.
- Camera audit: the current implementation uses Android's external `ACTION_IMAGE_CAPTURE` flow and Accessibility shutter detection. The Gemini `PhoneTool.actions` list does not expose camera start/stop or lens selection, the manifest has no `CAMERA` permission, and `FrameHub` is screen capture rather than a phone-camera stream. Therefore front/rear camera switching and on-demand camera-frame sharing are NOT implemented in the integrated Gemini path. This needs a dedicated, permission-gated CameraX/Camera2 session design with explicit start/stop and no background capture; do not treat the existing shutter helper as satisfying the camera requirement.
- Remaining audit: inspect the exact photo-capture result path and any direct completion shortcuts; inspect provider interruption/session ownership; inspect task cancellation/manual takeover and the screen-sharing opt-in lifecycle. No CI/build has been started for the new commits; the only verified build remains #61 at its pre-audit commit.
- Disconnect-flow audit: `VoiceTurns.accept` recognizes `отключись` / `disconnect` as `End`, and `ListeningService` immediately calls `finishSession()`. The microphone is released through coroutine/service cleanup, but there is no Gemini-spoken goodbye before shutdown. This requirement remains open; a future implementation should let Gemini speak one short farewell, then stop the session after the response completes, without introducing a second TTS voice.
- Interruption/session audit: the current live path cancels queued tool-call jobs on server interruption/reconnect, invokes `PhoneService.interruptTools()`, invalidates the controller epoch, and drops audio/frame chunks while the socket reference is null rather than replaying stale buffered input. This is structurally safe; device-level reconnect acceptance remains untested.

### 2026-12-24 — active-camera capture truth gate
- Audit finding: when the user was already in the Android system camera, `PhotoSession.capture()` returned "Camera shutter pressed." immediately after Accessibility dispatched the shutter. The direct command runner then wrapped that text in `completed=true`, although the camera app owns the save operation and Skytaps had not verified that a photo was saved.
- Changed `PhotoSession.kt` to report "Camera shutter dispatched; photo saving is not verified." for this path. Changed `PhoneService.kt` to return a fresh screen observation with `completed=false`, `taskStatus=attempted_unverified`, `actionStatus=shutter_dispatched`, and explicit no-auto-repeat guidance. The separate Skytaps-owned ACTION_IMAGE_CAPTURE path still validates the returned file before storing a recent-photo reference.
- Commits: `6111723da875769292d760041a3c953feb97efd4` (PhotoSession) and `4362a564387b0700b781908596be9bea0c1f252c` (PhoneService).
- Status: **Implemented** only. No tests or build have yet verified these commits. This closes a false-success path in the existing local/device-command capture flow; it does NOT implement Gemini camera tool support, front/rear lens switching, or live camera frames. Those remain open requirements.
- Camera integration remains a separate task: current Gemini phone tool has no capture/start/stop/lens actions; manifest lacks CAMERA permission and the project has no CameraX camera session. Add explicit runtime permission, on-demand start, front/rear selection, stop/release, and only share frames while the user has requested visual help. Never start capture in the background.


### 2026-12-24 — direct-action truth gate and Gemini-owned goodbye
- Обнаружен дополнительный путь ложного завершения: Gemini Live мог получить `completed=true` после того, как локальный direct executor просто вернул текстовое резюме последовательности. Для обычных действий это не доказывает пользовательский результат.
- В `PhoneService.kt` этот путь изменён: после завершения direct sequence контроллер читает свежий экран и возвращает `completed=false`, `taskStatus=attempted_unverified`, `verificationRequired=true`. Для съёмки отдельно сохраняется статус `shutter_dispatched`; контроллер запрещает утверждать, что фото сохранено, и не повторяет спуск затвора автоматически.
- В `Realtime.kt` удалено вводящее в заблуждение утверждение, что Gemini phone tool уже умеет делать фотографии. Пока реальная интеграция камеры не реализована, Gemini не должен заявлять о съёмке или просмотре через камеру.
- Реализован поток голосового отключения Gemini: распознанная команда завершения прерывает активные действия; дальнейший звук пользователя не передаётся модели (в аудиопоток подаются нулевые PCM-данные), чтобы Gemini мог произнести короткое прощание; после завершения модельного хода приложение ожидает фактическое воспроизведение буфера через `VoicePlayback.drain()`, затем завершает сессию и освобождает микрофон. Добавлен 9-секундный fallback на случай отсутствия ответа. Другие провайдеры сохраняют немедленную остановку.
- Изменены файлы: `PhoneService.kt`, `Realtime.kt`, `ListeningService.kt`, `VoicePlayback.kt`, `NEXT_INTEGRATED_RELEASE.md`.
- Коммиты серии: `d88fef2`, `6141f92`, `d8c533f`, `d89196c`, `8646a13`, `5da14d8`, `746c9b9`.
- Статус: **Implemented**. CI для актуальной серии ещё ожидает запуска/завершения; компиляция и тесты не подтверждены. Прощание и освобождение микрофона на Redmi Note 9 не проверены.
- Камера front/rear, runtime permission, запуск/остановка сессии и передача кадров Gemini остаются **не реализованы**. Не выдавать это за готовую функцию.
- APK не передавать. До полной проверки пользователем допускаются только проверочные debug/unsigned APK; подписанные APK и Release запрещены.


## 2026-12-24 — visual input made opt-in
- Voice entry (`VoiceStartActivity`) and the Home start action (`MainActivity`) now start the Gemini voice session without requesting MediaProjection. Screen sharing is initiated only by the Nimbus panel through `VisualSourceActivity`.
- Nimbus visual controls remain available during Gemini sessions: explicit screen-share start/stop and explicit rear-camera start/stop. The camera implementation is rear-only; front-camera selection/switching has been removed.
- Nimbus panel background is more translucent. A live-session `Скрыть значок` action removes the overlay without stopping Gemini; opening Skytaps and invoking Show controls can restore it.
- Gemini instructions now explicitly state that screen/camera are OFF at session start and that it must not claim visual access until the user starts a source. This is code-complete but still awaiting CI and Redmi Note 9 device verification.
- No APK was delivered and no signed release was created. All changes remain on `next-integrated-assistant`; `main` is untouched.


### 2026-12-24 — Nimbus visibility and camera lint correction
- The floating Nimbus bubble remains visible and draggable throughout an active Gemini session. Tapping it opens the compact control panel; the existing captions/text-window preference remains in app settings and is not duplicated in the panel.
- Removed the in-session `Скрыть значок` action and the idle `Hide Nimbus` action. Screen sharing and rear-camera capture remain independent opt-in controls; Pause and the optional Stop button remain available. Full stop continues to use Gemini's spoken `Отключись` flow; after farewell playback drains, `liveEnded()` removes the overlay along with the session. The user can start again through Android's assistant invocation or by opening Skytaps.
- CI #121 failure was lint-only: CAMERA permission lacked the optional `android.hardware.camera` feature declaration. Added `uses-feature` with `required=false`; no camera hardware is made mandatory.
- Automated build/test rerun and Redmi Note 9 device acceptance are pending. No APK delivered.


### 2026-12-24 — voice stop phrase and persistent live controls
- The live Nimbus menu now exposes screen-share and rear-camera start/stop controls in listening, busy/tool-running, approval, and paused states, not only while idle-listening. The existing captions setting remains separate.
- The stop parser now strips the optional English/Russian SkyTaps wake-name prefix before matching disconnect phrases, so both `Отключись` and `SkyTaps, отключись` enter the same Gemini-owned farewell flow. Added unit coverage for English and Russian wake-name variants.
- CI and device verification are pending; do not claim the new parser or panel state transitions are tested until the new workflow finishes and the Redmi Note 9 checks are performed.

- Follow-up panel audit: the same screen-share and rear-camera controls are also shown during the review/confirmation panel state.


### 2026-12-24 — numeric entry reliability
- Updated the visual phone-action planner instructions for calculator and numeric-entry tasks: spoken Russian number phrases are interpreted as complete values (e.g. `пятьсот семьдесят четыре` = `574`), keypad digits are entered in order, operands are checked on screen, and the final result is inspected before reporting completion. Text fields receive the complete number as text.
- This is a planner instruction, not a device-verified fix yet. Calculator tests on the Redmi Note 9 remain part of the required acceptance check.


## 2026-12-24 — Nimbus training controls and natural Russian ledger commands
- Added an always-available `Обучение` / `Стоп обучение` toggle to the expanded Nimbus floating panel. It is shown alongside the existing panel controls in idle and live states; tapping it starts or finishes only the local recorder and does not stop Gemini, the assistant session, camera, screen sharing, or the floating bubble.
- Added voice stop aliases `стоп`, `стоп обучение`, `остановить обучение`, and `обучение закончено`. Bare `стоп` is intercepted only while training is active, so it does not swallow ordinary commands outside training.
- Voice-started training may span app boundaries; lessons explicitly scoped to an app remain scoped. This reconciles a real multi-app demonstration with rejecting unrelated app events when the recorder was started for a known app.
- Gemini's session instructions and learned-workflow prompt now explain semantic Russian quick-entry interpretation: expense/расход/трата vs income/приход/доход, description/name, final numeric amount, decimal comma, synonyms and inflections. Examples include `добавь трату сахар 38` and `добавь приход подарок 100`. Gemini is instructed to use the learned workflow, inspect fresh controls, verify values before submission and verify the saved record afterward; it must ask rather than guess missing values.
- Fixed the three TrainingBook test assertions: action taps are legitimate steps with an empty variable slot, and cross-app capture is allowed only for voice-started lessons whose initial app is intentionally blank.
- CI run #155 (commit `4d03df1`) failed in `:app:testDebugUnitTest` because the new test expectations omitted the initial tap step and app-boundary behavior was not yet scoped. The follow-up code and test changes are on this branch; the subsequent CI run is pending/in progress. No APK was shared. Device acceptance remains pending.
- Important limitation: learned workflows are currently supplied to Gemini as semantic UI guidance; deterministic end-to-end replay and device verification are not yet proven. Do not describe the workflow replay as fully verified until it passes the Redmi Note 9 acceptance test.


## 2026-12-24 — dynamic trained-workflow lookup
- Found an important same-session gap: the Gemini system instructions are loaded when the live session starts, so a workflow recorded afterward would not be present in that session's initial prompt. The training narration is intentionally intercepted locally and is not sent to Gemini.
- Fixed this by adding a `workflows` action to the existing encrypted on-device memory tool. Gemini is instructed to request the latest saved workflow immediately before using a learned action, so it can retrieve lessons created earlier in the same live session without restarting or adding a second voice/executor.
- The lookup returns only the semantic training prompt and selectors; it does not expose entered field values or raw screen trees. Fresh controls and outcome verification remain mandatory.
- Added a unit test confirming that the dynamic `workflows` action is declared and described for current-session use. CI/device verification pending.


## 2026-12-24 — reboot / screen-restoration audit

- Reviewed the two supplied voice traces. They show normal Gemini sessions, repeated tool observations/actions and one explicit `live screen sharing started` event in the newer trace. They do **not** contain a reboot, Accessibility-service disconnect/rebind, or MediaProjection revocation event; therefore they cannot identify the reboot failure by themselves.
- Reviewed GitHub branch `next-integrated-assistant` at `a63c81fddf3e60d017e1edf0b60bdcdb9df02f1e`. Workflow #200 completed successfully (unit tests/lint/build). This is the current verified CI baseline; no user-device acceptance is implied.
- Confirmed two separate Android mechanisms were being conflated:
  1. Accessibility enablement is persistent system state. `MainActivity.hasAccessibilityAccess()` correctly reads Android's enabled-service setting; `PhoneService.current` is only the live bound instance and may temporarily be null while Android rebinds it.
  2. Screen sharing is a MediaProjection session, not a permanent permission. The current design intentionally starts it only after an explicit Nimbus tap and Android consent. Android ends the projection when the process dies / screen locks / user stops it. A previous projection token cannot be silently restored after reboot; a new consent session is required. See Android's MediaProjection requirements.
- The supplied trace's `live screen sharing started` confirms the opt-in flow did work during that session. It does not show a failure event afterwards. No code should attempt to persist or replay a MediaProjection token, or silently restart capture after reboot.
- Created isolated branch `reboot-accessibility-diagnostics` from `next-integrated-assistant`; `main` and the integration branch remain untouched.
- Added privacy-safe lifecycle diagnostics:
  - Accessibility service connected / unbound / interrupted / destroyed.
  - Listening service start, including null restart intent and whether an instance was already running.
  - Explicit screen-share consent received, user stop, and Android projection stop callback.
- These diagnostics are intended to distinguish: (a) Android has Accessibility enabled but has not rebound the service; (b) the live service was restarted with no projection consent; (c) Android revoked an active projection. They do not claim to repair Android/OEM policy or make screen sharing persistent.
- Next: run CI on this diagnostics branch. Then use one post-reboot trace from the Redmi Note 9 to identify which lifecycle path occurs. If Accessibility is enabled but no `accessibility service connected` event appears after reboot, investigate Xiaomi's background/accessibility startup restrictions; if service reconnects but projection is absent, show an explicit one-tap re-consent state in Nimbus rather than trying to auto-restore it.
- No APK delivered; no signed release; no merge to `main`. User device test remains pending.


### 2026-12-24 — исправление CI диагностики

- Проверен workflow #201: run ID `51577766118`, commit `0704c4a758ad8f32bba5d979337a33aa38635a56`; статус `completed/failure`.
- Получен полный лог job. Причина падения подтверждена: Kotlin compilation errors, а не тесты и не Android permissions. Вызовы extension-функции `Context.voiceTrace()` находились внутри callback/companion без корректного Context receiver:
  - `FrameHub.kt:112` — callback MediaProjection;
  - `ListeningService.kt:106,109,114` — companion methods.
- Исправлено:
  - в `FrameHub.kt` callback использует захваченный `context.voiceTrace(...)`;
  - в `ListeningService.kt` получение grant без live service логируется через переданный `context`, успешный grant — через `service`, остановка — через доступный `running` instance.
- Коммиты:
  - `5d4c681ce0c8bf3fb7cb4cc9d54f4aff3c08c5b5` — FrameHub receiver;
  - `b9b18d934fab8b6ffd4f9533c45d5b2354301b6c` — ListeningService receivers.
- Следующая проверка: CI автоматически запускается на каждом push в эту ветку. Нужно подтвердить compile, tests, lint и сборку; до этого APK не выдавать.
- Это исправление только диагностических вызовов. Оно не меняет поведение Accessibility, MediaProjection, голосового управления или калькулятора.


### 2026-12-24 — diagnostics CI #204 and APK artifact audit
- Workflow #204 completed successfully on commit `a70599f97f6cc35ea4c57324d3cbf0fa1cac943c` (`reboot-accessibility-diagnostics`). The job completed the release-version unit checks, `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`, and `:app:assembleRelease`; both APK artifact upload steps succeeded. The signing/release job was skipped, as expected for a branch push.
- Artifacts: `skytaps-debug` (artifact ID `17764634317`) and `skytaps-unsigned` (artifact ID `17764668993`); reports artifact ID `17765177739`.
- Downloaded and unpacked the debug artifact for integrity inspection. It contains one `app-debug.apk` (147,117,183 bytes); SHA-256: `0f32f527f60e7b9a187a5a6c774a9a0cde137937594101ca065c1d8ede93edbf`. ZIP archive size: 60,264,150 bytes. This verifies artifact retrieval and archive integrity, not installation or runtime behavior on a phone.
- Manifest/build configuration confirms application ID `io.github.himanshujain112.skytaps`, minSdk 30 (Android 11), targetSdk 37; Redmi Note 9 on Android 12 meets the declared minimum. Device installation, upgrade/signature compatibility with any previously installed signed build, and post-reboot trace collection remain unverified.
- The branch remains isolated and is 8 commits ahead of `next-integrated-assistant`, with no commits behind; the file diff is limited to the workflow branch filter, this journal, and lifecycle trace additions in `PhoneService.kt`, `FrameHub.kt`, and `ListeningService.kt`. No merge or signed release was made.
- Next: inspect the emitted lifecycle events on the Redmi Note 9 after a controlled reboot and one explicit screen-share session. Use that trace to decide whether a code fix is warranted; do not infer a runtime repair from CI success alone.


### 2026-12-24 — voice/task handoff audit and barge-in cancellation fix
- User confirmed that recent builds have not shown reboot or Accessibility failures. Those topics are explicitly out of the current work scope; do not investigate them unless the user reports a new incident.
- Reviewed the latest uploaded voice traces (`voice-trace(1).txt` and `voice-trace (2).txt`). Repeated patterns: `speech final unmatched`, `spoken action had no tool`, provider interruptions, repeated `tool needs current controls`, `tool stopped UserNotice`, and queued `tool ... active=false` calls after a task was stopped. In the later trace, Gemini also dispatches long runs of repeated TAP calls before stopping.
- Code audit found a concrete turn-boundary race: on VAD `ACTIVITY_START`, Gemini previously reset transcript timing but left already queued phone-tool jobs alive. A queued tool call could wait behind the phone mutex and then be delivered after a newer utterance began; controller-side epoch capture occurs when the tool finally enters the lock, so an old call could be associated with a newer task.
- Fix on this diagnostics branch: cancel outstanding Gemini tool jobs immediately when a new user utterance starts; clear the pending VAD finalization job; make the controller close any active/unfinished prior task before accepting the new utterance. This prevents old queued taps/actions from crossing into a new spoken request while keeping the Gemini connection alive.
- Added a regression test that queues a slow phone action and a second stale action, starts a new utterance, asserts both old jobs are cancelled before the next request, and confirms a fresh tool call still works.
- This is a targeted voice/task lifecycle fix. It does not change Accessibility service behavior or reboot handling. Await CI before treating the code change as build-verified; no APK is being offered yet.


## 2026-12-24 — Russian question classification and audio-path diagnostics
- Latest user trace confirms a repeated interruption loop: transcription events continue while Gemini is speaking, followed by provider interruptions and cancellation of in-flight phone work. The trace alone cannot prove acoustic echo; the cloud microphone path already requests VOICE_COMMUNICATION and attempts platform AEC.
- Added explicit privacy-safe microphone diagnostics recording the selected AudioRecord source and whether Android reports AEC available and enabled. This distinguishes an unavailable/failed echo canceller from a working one before changing audio routing or sacrificing barge-in.
- Fixed a deterministic classifier defect: multiword Russian questions without a trailing question mark were treated as phone-action requests by the generic non-English fallback. Added Russian question prefixes and regression tests while preserving imperative requests such as Открой Viber, Добавь трату сахар 38 and polite action phrasing such as Можешь открыть Viber?
- CI and runtime verification for this change are pending. No APK delivered; no signed release.


## 2026-12-24 — stop cascading queued phone actions and training queue audit
- The latest trace shows many tool tap active=false / tool tap_point active=false events continuing after tool stopped UserNotice. Root cause: GeminiLive serializes calls through phoneLock, but a terminal stopped/error result from PhoneService did not cancel sibling calls already queued in the same Gemini tool batch. Those calls then drained one by one against a controller whose turn had already been reset, creating noise and extra work that could poison subsequent interaction.
- GeminiLive now cancels queued sibling phone calls as soon as a phone tool returns a structured terminal error/stopped result, while preserving the current call response. Added regression test terminalPhoneFailureCancelsQueuedSiblingActions.
- Training recorder audit: captured control writes were retained in trainingWrites even after their jobs completed. Prune completed handles during capture and record aggregate start/finish diagnostics (step count and pending write count), without storing typed content. This bounds retained job references during long training sessions.
- CI/runtime verification pending. No APK delivered; no signed release.

## 2026-12-24 — Russian action phrasing and bounded Gemini context

- Fixed polite Russian action classification (for example, "Можешь открыть Viber?" and "Не мог бы ты открыть Viber?") while retaining a negative test for ordinary Russian questions.
- Confirmed that the previous `take(14_000)` applied to the entire assembled instruction string and could discard the most recent conversation tail.
- Changed learned-workflow prompt generation to a character budget and complete workflow blocks, selecting recent workflows first instead of allowing an unbounded prompt.
- Added configurable memory/training prompt limits and reserved instruction space for the most recent conversation turns before assembling the final Gemini prompt.
- Added a regression test that checks bounded learned-workflow output and retention of the newest complete workflow.
- CI status: validation pending on the latest diagnostic branch commit; no APK is approved until unit tests, lint, and debug assembly all pass.

## 2026-12-24 — wake phrase, initial component
- User chose "Привет, Бабл"; screen-on operation only. Standby audio should stay local; "Отключись" should return to standby.
- Added Russian phrase matching and an offline Vosk detector using the existing Russian model. This is a component only: not yet connected to the microphone/service lifecycle or live session. No APK ready for testing.
- Remaining: foreground-service standby lifecycle, release microphone before live session, return to standby after disconnect, UI enable/disable and screen-off stop, tests and CI. Android background microphone restrictions require starting the service from a visible user action.

## 2026-12-24 — screen-on Russian wake phrase integration (debug branch)
- Added a Home control to enable/disable "Привет, Бабл". If the Russian Vosk model is absent, the first press downloads it; the user presses again to enable standby. Wake mode is limited to Gemini.
- Integrated local Vosk standby into ListeningService. Standby audio is decoded on-device and is not forwarded to Gemini. A confirmed phrase releases the standby AudioRecord before the same foreground service hands over to the normal Gemini Live session.
- Standby stops on screen-off, screen lock, notification Stop, or microphone/model failure. It requires the screen to be on and unlocked; no screen-off listening.
- Added exact phrase and finalized-result tests. The custom phrase is decoded without a constrained grammar because "Бабл" may be out of vocabulary in the Russian model.
- Important implementation detail: keep the microphone foreground service alive during the standby-to-Gemini handoff; do not drop foreground status while the app is backgrounded.
- CI is still pending on the latest branch commit; no APK is approved or offered until unit tests, lint and debug assembly pass and the handoff is reviewed on-device.

## 2026-12-24 — Hi Bubble wake flow and screen-state lifecycle

- User confirmed the target flow: say `Hi Bubble` to start Gemini; say `Отключись` to end the Gemini conversation, hide Nimbus and return to local hotword standby without reopening the app or pressing a button.
- Screen-off behavior: pause local AudioRecord capture while keeping the already-started microphone foreground service alive; resume local recognition on screen-on/unlock. The service should not continuously sample audio while the screen is off.
- Replaced the wake detector's Russian Vosk model with the existing small English Vosk model, and changed the exact finalized-result matcher to `hi bubble` (plus the common Vosk transcription `high bubble`). The normal conversation language remains independently configured; Russian Gemini commands are unchanged.
- The Home wake control now downloads the English model for this test build if it is missing. The model remains a separate download for now; bundling it in the final APK is deferred until the release packaging stage, as agreed.
- Updated the foreground notification to identify `Hi Bubble` and provide a full-stop action. Changed the ListeningService task behavior so dismissing the app's recent-task card does not intentionally stop the enabled standby service.
- Implemented the Gemini farewell handoff to clear the live session/Nimbus state, renew the service coroutine scope, retain foreground status, and return to hotword standby.
- This is code-level implementation only. CI compile/tests/lint/debug APK and Redmi Note 9 acceptance are pending. In particular, confirm offline recognition after the English model is installed, that screen-off pauses the mic without stopping standby, that unlock resumes it, and that `Отключись` returns to standby. No signed release and no merge to the integration branch.


## 2026-12-24 — offline Hi Bubble feedback and network handoff

- User specified the offline feedback exactly: no text/captions on the Nimbus bubble; when the local phrase is recognized without internet, speak the fixed Russian phrase “Нет интернета” and turn the cloud red.
- Added a dedicated OFFLINE Nimbus mood. Its cloud fill and outline turn red; the floating control explicitly suppresses captions in this state, regardless of the captions preference. Normal moods and the existing bubble appearance remain unchanged.
- Added a wake handoff branch based on Android's validated default network (INTERNET + VALIDATED). If the phrase is recognized offline, the local Vosk microphone is released, the red Nimbus state is shown, and Android TTS is asked to speak “Нет интернета” using only a Russian voice marked as not requiring network access.
- The helper remains in a pending-wake state while waiting for validated connectivity. When connectivity returns, Gemini starts automatically after the offline phrase finishes; if the screen is locked/off, launch waits until the user unlocks. The full-stop notification action still cancels the pending state.
- Added bounded microphone retry delays (1, 2, 4, 8, then 15 seconds) instead of terminating standby on the first AudioRecord exception. The trace now records exception class and message.
- This is implementation, not device verification. Confirm on the Redmi Note 9 that a local Russian offline TTS voice is installed and actually speaks, Nimbus turns red with captions disabled, the pending wake launches Gemini after network restoration/unlock, and standby recovers from a transient microphone error. CI compile/tests/lint/debug APK are pending. No APK delivered, no signed release, no merge.

- Follow-up lifecycle hardening: the Home control remains in its active “disable Hi Bubble” state while the offline wake is waiting for connectivity, so the user can cancel it normally. A bounded-cost 3-second connectivity poll backs up Android's network callback and launches only when connectivity is validated and the screen is unlocked.

## 2026-12-24 — расширенная диагностика действий Gemini / Accessibility

- По просьбе пользователя добавлена диагностическая телеметрия в отдельную тестовую ветку `reboot-accessibility-diagnostics`.
- Для каждого вызова phone tool фиксируются имя действия, номер эпохи задачи и номер ревизии экрана; для `observe` — пакет приложения, окно, количество доступных/нажимаемых/редактируемых/прокручиваемых элементов и краткая карта элементов управления.
- Для TAP/TYPE/SEARCH фиксируются тип действия, индекс цели, роль, Android resource ID, экранные границы, доступность элемента и длина вводимого текста. Сам текст команды, подписи полей и вводимые значения не записываются.
- После действия фиксируется новый снимок экрана и проверка: совпало ли введённое значение с полем (только true/false), осталась ли на экране кнопка/цель, изменилось ли окно или приложение.
- Для запроса свежих элементов управления фиксируется причина: отсутствующий снимок, смена приложения/окна, изменение дерева элементов или несовпадение ревизии.
- Для остановки/отмены фиксируются класс исключения, тип причины и состояние эпохи. Текст ошибок, речевые транскрипты, содержимое полей и скриншоты в журнал не добавляются.
- Цель следующего теста: повторить «Добавь в траты сахар 38» и один поиск трека в AIMP, затем передать новый журнал. Эти события позволят отличить: Gemini не вызвала следующий tool; исполнитель не нашёл/не смог нажать кнопку; экран изменился; поле не подтвердило ввод; действие было прервано новой речью или отменой задачи.
- Изменения пока не проверены CI и на устройстве; APK не выдаётся до успешной сборки. Не сливать ветку с интеграционной.


## 2026-12-24 — Gemini tool errors no longer terminate the spoken turn

- The latest user-provided voice trace showed that after a tool returned `UserNotice`, subsequent Gemini tool calls often arrived with `active=false`. The previous `PhoneService.tool()` catch path called `interruptTools()` for every `UserNotice`, which ended the entire turn, cleared the observation/task state, and made recovery calls impossible.
- Changed the `UserNotice` path to return a structured recoverable tool error while the same spoken turn is still active. It clears the action pointer but does not cancel the turn, speak a competing error reply, or dispatch another input. Gemini is instructed to obtain a fresh observation and verify whether a possibly dispatched action already took effect before deciding what to do next.
- Unexpected exceptions and turn/epoch changes remain terminal and retain the existing cancellation path. Stale-screen validation and one-use observation checks are unchanged; no stale action is permitted.
- This is a targeted correction based on the available trace and current source. It does not yet prove that every provider interruption or AIMP interaction is fixed. Device verification and the full remaining voice trace are still pending.
- Commit: `6c43a0c8670f2002fa1be9bed50b63076ff835e0` (`Keep Gemini tool turns alive after recoverable action errors`).
- Build status: pending CI at the time of this journal entry. Debug APK only; no signed release.


## 2026-12-24 — повторный анализ полного доступного лога Budget

- Пользователь повторно прислал журнал; он совпадает с ранее полученным фрагментом и снова заканчивается на `1798145133769 tool needs current controls reason=missing_sn`. Продолжение после этой строки отсутствует.
- Gemini распознала русские фразы и инициировала tool calls. `speech final unmatched` вместе с `gemini owns phone actions; transcript executor skipped` в этом режиме само по себе не доказывает потерю команды: телефонными действиями владеет Gemini.
- Приложение Budget запущено; переключение на тип дохода подтверждено. Ввод `зарплата 185` в поле `note` подтверждён (`fieldMatched=true`, `typedLength=12`). Однако нажатие `addBtn` не подтверждено: последующий `tap_point` был только отправлен, затем следующая попытка TYPE не прошла проверку свежести. Сохранение дохода не доказано.
- Для команд удаления «сахар» и «подарок» Accessibility snapshot показывает кнопки с пустыми resource ID и без семантической связи с текстом строки. Выполнено пять TAP по таким анонимным кнопкам. Проверка `targetIdStillVisible=false` доказывает лишь исчезновение конкретной кнопки/изменение дерева, но не то, что удалена именно строка с запрошенным описанием. Конкретные удалённые записи неизвестны; это небезопасное поведение.
- Команда `Добавь траты сахар 85` распознана, но журнал обрывается на запросе TAP с `missing_sn`; дальнейшее выполнение и результат неизвестны.
- Повторяются `revision_mismatch`, `controls_changed`, `missing_snapshot`. После появления клавиатуры координаты и индексы элементов меняются; нужен свежий snapshot/revision перед каждым следующим действием.
- Приоритеты исправлений:
  1. Для Budget извлекать семантические данные строк (описание, сумма, тип) и связывать delete action с конкретной строкой; если строка не распознана однозначно — не удалять.
  2. Для добавления записи проверять фактическое появление новой строки/записи после нажатия `addBtn`; успешный TAP не равен успешному сохранению.
  3. После клавиатуры, прокрутки, изменения WebView и любого действия, меняющего дерево, получать новый snapshot и использовать его revision; не применять старые индексы/координаты.
  4. Устранить пропуски/потерю snapshot (`missing_sn` / `missing_snapshot`) и выяснить, почему свежий observation иногда сразу становится недействительным.
  5. Повторно протестировать короткие русские команды «Добавь трату сахар 38» и «Добавь приход подарок 100»; отдельно проверять итоговые записи, не удалять данные наугад.
- Статус: диагностические выводы подтверждены журналом; исправления ещё не внесены и не проверены. Не выдавать новую сборку только на основании этого лога. Оставаться на `reboot-accessibility-diagnostics`; не вливать в `next-integrated-assistant` до проверки.

## 2026-12-25 — итоговые изменения ветки и проверка CI

- После предыдущей записи от 2026-12-24 в `reboot-accessibility-diagnostics` добавлены изменения для безопасной работы с записями: передача идентичности строки в screen observation, сопоставление команды удаления с конкретной строкой и запрет coordinate-only TAP при явном запросе удаления. Добавлены проверки нормализации русских формулировок и неоднозначных целей.
- Дополнительно обновлены контракт ревизии экрана для phone tool, обработка границы прокрутки как проверяемого no-op и определение окна экранной клавиатуры; перед проверкой ввода предусмотрено скрытие клавиатуры. Добавлено чтение экрана Android Settings.
- В голосовом цикле разделены обычная команда «Отключись» (возврат к Hi Bubble standby) и отдельная команда полного отключения; добавлены тесты на это различие. Последние коммиты: `de2466a5036448ca2cd2d890273ce9908c245944` (защита удаления), `b21b7d2ed379ad2d9de1bd74e284881daf24fba6` (проверка после скрытия клавиатуры), `06dfa10fa3d38be1f45fd86e178f740f9f70a134` и `58e3de7fa0ecccf8a62e4fac99e30bfcddbacf34` (завершение голосового сеанса и отдельный полный stop).
- CI для последнего коммита `58e3de7fa0ecccf8a62e4fac99e30bfcddbacf34`: workflow run [#290](https://github.com/vadimik1969-coder/skytaps/actions/runs/51679889454) завершился успешно 2026-12-24 22:39 UTC. Job `Test, lint and build` — success; проверки, lint и сборка APK выполнены. Шаг `Sign and verify release` пропущен.
- Для run #290 опубликованы артефакты `skytaps-debug` (ID `17807715033`) и `reports` (ID `17806528319`); также имеется `skytaps-unsigned` (ID `17807367024`). Это результаты CI-сборки, не подтверждение установки или приёмочного теста на телефоне.
- Нового пользовательского журнала устройства в этом интервале не приложено; выводы о фактической работе на телефоне не добавляются. Исходный код этой записью не изменялся.


## 2026-12-25 — проверка модели Gemini Live и CI

- В ветке `reboot-accessibility-diagnostics` проверена серия коммитов по модели Gemini Live: первоначально значение по умолчанию изменено на `gemini-4-live` (коммит `613b29c86a`), затем после отмеченной в сообщении коммита регрессии транскрипции возвращено `gemini-3.8-live` (`dd820467b6`). Ожидаемое значение теста обновлено в `1485283e8c` и `7cc556cf96`; пример в настройках обновлён в `d08f4de75a`.
- Для HEAD `d08f4de75a6eeb00f59005402e503487e654bd06` workflow run [#297](https://github.com/vadimik1969-coder/skytaps/actions/runs/51701381172) завершился с ошибкой 2026-12-25 01:28 UTC (run ID `51701381172`; номер run в актуальном ответе GitHub — #297). Job `Test, lint and build` остановился при разрешении Gradle plugin `org.jetbrains.kotlin.plugin.compose:2.5.0`: Gradle не нашёл marker artifact в Google, MavenRepo и Gradle Plugin Portal. Проверки, lint и сборка APK не завершены; debug/unsigned APK artifacts пропущены. Job `Sign and verify release` также пропущен. Предыдущий run #291 не заменяет эту неуспешную проверку HEAD.
- Подтверждения успешного CI для этих последних изменений и новой APK-сборки нет; установка и проверка на устройстве не подтверждены. Исходный код в рамках проверки журнала не изменялся.

## 2026-12-26 — успешная повторная проверка CI и APK artifacts

- Для коммита `bf11e7ddfe38ea899f3ba9a800ddc2f3420d31a1` (HEAD на момент запуска; изменения журнала о проверке Gemini Live) workflow run [#300](https://github.com/vadimik1969-coder/skytaps/actions/runs/51863614926) завершился успешно 2026-12-25 23:28 UTC. Job `Test, lint and build` — success: шаг `Run checks and assemble both APKs` завершён успешно, сохранены результаты проверок/lint, installable debug APK и unsigned release APK. Job `Sign and verify release` пропущен.
- В run #300 опубликованы artifacts: `skytaps-debug` (ID `17879326654`), `skytaps-unsigned` (ID `17879440680`) и `reports` (ID `17879386565`). Это подтверждает успешную сборку в CI, но не установку или приёмочный тест на устройстве.
- Последующий docs-only commit `8f6e6fdf779050dcf96ab1f95a39811fc709f98b` уточнил в предыдущей записи номер неудачного workflow: #297 вместо #292. Для него workflow run [#301](https://github.com/vadimik1969-coder/skytaps/actions/runs/51942913552) завершился успешно 2026-12-26 11:49 UTC; исходный код не менялся.
- Проверка журнала и CI не включает новых пользовательских логов или результатов испытаний на телефоне. В рамках этой записи исходный код не изменялся; ветка `reboot-accessibility-diagnostics` не сливалась.

## 2026-12-27 — проверка CI после обновления журнала

- Для коммита `cbd39749c5026987c2232118226994f7b4be2f05` (обновление только `PROJECT_JOURNAL.md`) workflow [#366](https://github.com/vadimik1969-coder/skytaps/actions/runs/52026940137) завершился `completed/success` 2026-12-26 23:51 UTC.
- Job `Test, lint and build` завершился успешно: release-version checks, `:app:testDebugUnitTest`, lint и сборка debug/unsigned APK прошли; сохранены artifacts `skytaps-debug` (ID `17942723903`), `skytaps-unsigned` (ID `17942888413`) и `reports` (ID `17942923077`). Job `Sign and verify release` пропущен.
- Run проверял состояние ветки на docs-only коммите; исходный код этим коммитом не менялся. CI подтверждает сборку, но не установку и не проверку на устройстве. Новых пользовательских логов или device-результатов этим запуском не получено.


## 2026-12-28 — Grafana diagnostics, recent PR and CI review

- В репозитории добавлен отдельный read-only workflow для сбора диагностических данных Grafana: коммит `7797d23013b17cee40d33a2d528189b55bbcd3c7` (2026-12-27); затем исправлен checkout целевой ветки workflow — `9d956ee86112de29634cd8e552662be4a2855dc4`. Для bridge-ветки проверка JavaScript завершилась успешно (run [#35](https://github.com/vadimik1969-coder/skytaps/actions/runs/52172332257)).
- Ручной сбор Grafana diagnostics завершился успешно (run [#21](https://github.com/vadimik1969-coder/skytaps/actions/runs/52172326743)): MCP подключён, Loki-запрос вернул 500 stream entries (1 055 строк в статистике запроса), поиск Tempo — 43 trace; ошибок выполнения инструментов не зарегистрировано. Полученный набор логов содержит события двух версий приложения (`0.1.0-dev.426` и `0.1.0-dev.460`). В выборке встречаются отказы безопасной остановки при неоднозначной цели/неподтверждённом результате; это диагностические события, а не подтверждение успешного выполнения соответствующих пользовательских действий.
- В PR [#12](https://github.com/vadimik1969-coder/skytaps/pull/12) `Fix spoken disconnect and diagnose camera startup` добавлены диагностика этапов запуска камеры и завершение сессии после голосового отключения. PR остаётся открытым и не слит; базовая ветка — `accessibility-network-recovery`. Для коммита `04c9b8155ecf18f98af55144b85c754933d2ffe5` run [#479](https://github.com/vadimik1969-coder/skytaps/actions/runs/52187412441) завершился `success`: unit tests, lint и сборка debug/unsigned APK прошли; release signing job пропущен. Артефакты debug, unsigned и reports опубликованы. При повторной проверке run #480 оставался `in_progress`, run #481 завершился `cancelled`; итог run #480 на момент записи ещё не получен.
- HEAD ветки `reboot-accessibility-diagnostics` на момент проверки — `18fc022fb0a047325ace1dbe4fc23b9612832df5` (документационный коммит от 2026-12-27). Изменения других веток и PR #12 не считаются влитыми в эту ветку. CI и диагностические данные не подтверждают установку или приёмочное тестирование APK на телефоне. Исходный код в рамках этой записи не изменялся.


## 2026-12-28 — уточнение результатов CI и проверка новых запусков

- Для PR [#12](https://github.com/vadimik1969-coder/skytaps/pull/12) итоговый статус ранее отмеченного run [#480](https://github.com/vadimik1969-coder/skytaps/actions/runs/52189138845) изменился с промежуточного на `completed/success` (2026-12-27 23:42 UTC). Job `Test, lint and build` — success; job подписания Release пропущен. В предыдущей записи статус на момент её составления был указан как ещё выполняющийся.
- Для docs-only коммита `e0849fb73a52323ea57b4e37d22db88ef475caa4` в `reboot-accessibility-diagnostics` run [#485](https://github.com/vadimik1969-coder/skytaps/actions/runs/52189558213) завершился `success` 2026-12-27 23:40 UTC. Job `Test, lint and build` — success; signing job пропущен. Коммит исправляет запись о статусе Grafana-related CI.
- В ветке `grafana-read-bridge` run Android [#486](https://github.com/vadimik1969-coder/skytaps/actions/runs/52209709650) и проверки Grafana MCP bridge [#36](https://github.com/vadimik1969-coder/skytaps/actions/runs/52209703334) / [#37](https://github.com/vadimik1969-coder/skytaps/actions/runs/52209709611) завершились `success` 2026-12-28. Это отдельная ветка; её изменения не считаются влитыми в `reboot-accessibility-diagnostics`.
- В PR #12, ветка `camera-startup-diagnostics`, последовательно добавлены коммиты для диагностики запуска камеры, обработки голосового отключения/скрытия Nimbus и подавления эха динамика. Последний коммит на момент проверки — `4ecbda82cb671ada7b2d724d5f8e68cf440efa4b`; Android run [#489](https://github.com/vadimik1969-coder/skytaps/actions/runs/52210334986) завершился `success` 2026-12-28 02:33 UTC. Unit tests, lint и сборка debug/unsigned APK прошли; опубликованы artifacts `skytaps-debug` (ID `18016781197`), `skytaps-unsigned` (ID `18016890966`) и `reports` (ID `18017365076`). Signing job пропущен.
- PR #12 на момент проверки остаётся открытым; его изменения не слиты в рабочую ветку. Успешный CI подтверждает тесты и сборку, но не установку или проверку на телефоне. Новых пользовательских логов устройства в этой проверке не анализировалось.
- Исходный код в рамках обновления журнала не изменялся.


## 2026-12-28 — интеграция исправлений после сборки №490

- Базой следующей сборки выбран фактически установленный пользователем HEAD `d6ec091d184189d3193a177300489eb831fbefbb` ветки `reboot-accessibility-diagnostics`; `main` не меняется.
- Перенесена защита Nimbus из PR #12 в текущую архитектуру: после «Отключись» панель скрывается и блокирует поздние UI callbacks; повторно активируется при старте новой сессии; офлайн-индикация остаётся доступной.
- Добавлено подавление акустической обратной связи: во время воспроизведения голоса Gemini в модель поступает тишина, чтобы динамик не запускал самоперебивания. Это может временно отключать перебивание ассистента пользователем во время его реплики.
- Исправлена известная некорректная настройка TextureView: удалён вызов `setBackgroundColor`, который Android не поддерживает для TextureView. Добавлены этап и стек ошибки запуска камеры в voice trace.
- Wake phrase matcher теперь принимает точную русскую транскрипцию «хай бабл» наряду с «hi bubble»/«high bubble»; добавлены unit tests.
- Автоматическая проверка, lint, сборка unsigned APK и проверка установки на Redmi Note 9 ещё не выполнены для этого коммита. Не считать дефекты окончательно закрытыми до device-теста и повторного анализа bridge-лога.



## 2026-12-29 — persistent action journal and per-app experience hints

- В memory/ActionJournal.kt добавлен журнал окончательных действий. Он хранит только SHA-256 хеши фразы-намерения, целевого селектора и структуры экрана, а также package/version, тип действия, состояние и время. Текст команды, видимые подписи, содержимое полей, координаты и дерево экрана в журнал не записываются.
- Журнал использует существующий AccountFile: отдельный файл actions.bin в noBackupFilesDir, шифрование AES-GCM ключом Android Keystore. Он работает независимо от переключателя пользовательской памяти, чтобы отключение обычной памяти не выключало защиту от дублей.
- В PhoneService.act() перед отправкой финального Accessibility-действия теперь выполняется долговременное резервирование DISPATCHED. Если запись не удалась или та же нормализованная команда уже имеет неразрешённое действие, нажатие блокируется. После получения нового экрана состояние переводится в UNCERTAIN; изменение экрана само по себе не считается успехом. Снять блокировку можно только положительным подтверждением результата; неподтверждённое состояние не освобождает повтор.
- Для голосовых и введённых вручную команд сохраняется текущая фраза только в оперативной памяти контроллера; на диск попадает исключительно её хеш. Защита охватывает и повтор после перезапуска процесса, если повторена та же команда.
- observe теперь добавляет Gemini раздел appLearning: прошлые уроки конкретного приложения и инструкцию сверять их с текущим экраном; неизвестные/неоднозначные действия должны приводить к вопросу пользователю, а не к угадыванию. После финального действия сохраняется только coarse outcome attempted_unverified.
- Добавлены ActionJournalTest: восстановление после сериализации, блокировка повторной команды, нормализация ё/пунктуации, независимые намерения, требование положительной проверки и отсутствие исходного текста в хранилище.
- Рабочая ветка: reboot-accessibility-diagnostics. Последний коммит на момент записи: 652989014e9b019a160db7ed3a8c5ba657b32a76. Draft PR #13 создан для CI/review; не слит, main не изменён.
- Android run #548 завершился success, но он проверял предыдущий коммит 7cf74bd... и НЕ включает ActionJournal. Для текущего HEAD 6529890... запуск CI пока не получен; считать новые изменения непроверенными. APK не выдавать до успешных unit tests, lint и debug build.
- Остаётся следующий обязательный этап: связать проверку результата с переходом UNCERTAIN -> VERIFIED, дополнить универсальный профиль приложения версией/структурой экранов и проверенными переходами, проверить все пути dispatch (включая voice approval и custom action), затем получить свежий CI и провести device acceptance на Redmi Note 9 / Android 12.


## 2026-12-29 — action verification feedback and trained app workflows

- Журнал действий дополнен явным пользовательским подтверждением: только конкретные положительные формулировки (например, «запись добавилась», «вижу запись», «всё правильно», «it worked») могут снять состояние UNCERTAIN; подтверждение относится только к последнему действию того же приложения и не старше 10 минут. Общее «да» не используется.
- Неоднозначное/отрицательное состояние не освобождает блокировку. При недоступности или ошибке записи encrypted action journal финальное нажатие останавливается ДО Accessibility dispatch; причина теперь отделена от случая «эта же команда уже отправлялась».
- В ответе observe теперь передаются не только прошлые coarse lessons, но и подходящий user-taught workflow из TrainingBook для текущего приложения. Шаги включают semantic selectors (resource ID/label/role/variable); Gemini обязан сопоставить их с текущими контролами, не повторять старые индексы/координаты и спрашивать пользователя при неоднозначности.
- Последний кодовый коммит на момент записи: e30b7e6bacf8eda50d4721d513ea2ae0e4d8c20a. PR #13 остаётся draft, не слит; main не менялся.
- Для HEAD e30b7e6... GitHub Actions runs по событиям push и pull_request не возвращены. Run #548 относится к старому коммиту 7cf74bd... и не проверяет новые изменения. Текущая реализация остаётся непроверенной; APK не публиковать/не предлагать устанавливать.
- Следующая проверка: получить CI для точного HEAD, исправить найденные compile/test/lint ошибки, проверить, что все final-action dispatch пути проходят через журнал, затем проверить установку и сценарии на Redmi Note 9 / Android 12.


## 2026-12-29 — final safety review before CI

- Дополнительно проверены пути записи журнала: ошибки чтения/сохранения резервирования и обновления состояния теперь переводят журнал в fail-closed режим; после ошибки сохранения нельзя продолжить финальные нажатия на основании только оперативного состояния.
- Уточнён позитивный feedback gate: широкие фразы «получилось»/«всё правильно» исключены. Для перехода UNCERTAIN -> VERIFIED нужны более конкретные подтверждения результата в том же приложении и в пределах 10 минут (например, «запись появилась», «вижу запись», «сохранилось»).
- Последний кодовый коммит: eb4079ce77e03815b5044b6495c772484784809a. Последний проверенный CI по-прежнему только run #548 на старом коммите 7cf74bd...; свежего CI для этой серии коммитов нет. Никакой APK из старого run не подходит для проверки текущего кода.
- Перед передачей APK требуется свежий CI точного HEAD, а затем пользовательская проверка на телефоне. Ничего не сливать и не подписывать.


## 2026-12-29 — CI #572 and debug artifact verification

- Exact tested HEAD: `a649ab33d4b89fb3c9e5228645fc44ad384c821c` on `reboot-accessibility-diagnostics`; PR #13 remains draft/open and is not merged.
- GitHub Actions run [#572](https://github.com/vadimik1969-coder/skytaps/actions/runs/52398190757) completed successfully. Job `Test, lint and build` passed; `:app:testDebugUnitTest`, `:app:lintDebug`, `:app:assembleDebug`, and `:app:assembleRelease` all completed. Test report: 280 tests, 0 failures, 0 skipped. Android lint: 0 errors, 17 warnings. The release-signing job was skipped.
- Debug artifact ID: `18093783103` (`skytaps-debug`). Downloaded ZIP SHA-256: `dbb36d860fb3529638b96ecdb7fd9a2350284450c6797bd5074ac3acbfa9c437`. Extracted APK: `app-debug.apk`, 147,346,559 bytes; SHA-256: `4bdb4f1e018ecc8aeaf110b4581eb2b7cf4fa8434e5184140c67b0f4a0b50d5d`. This is the installable CI debug APK, not a signed Release APK.
- No device acceptance test has yet been performed for this exact build. Keep PR #13 unmerged and do not publish a signed release. Next required step is installation and targeted acceptance on Redmi Note 9 / Android 12, especially persistent final-action duplicate blocking, independent new requests, Budget entry/result verification, Gemini disconnect/Nimbus hiding, and network-restoration handoff.
- Code-review note for the next pass: verify training-trigger privacy (TrainingBook currently persists a bounded trigger string) and confirm the persistent action journal's resolution/retention behavior under long-running use. Do not claim these runtime properties are device-verified.

## 2026-12-29 — restore detailed telemetry and session-correlated tracing (PR #14)

- Создан PR [#14](https://github.com/vadimik1969-coder/skytaps/pull/14) из ветки `restore-full-telemetry-20261229`, HEAD `a1e9ed7f4ccc93367c73d2b497bbc58a6d9eadf0`; PR открыт, не слит. Изменены 4 файла диагностики/сервиса, 343 добавления и 30 удалений.
- Восстановлена расширенная типизированная телеметрия событий; добавлены session/turn correlation, sanitization/redaction ограниченных технических деталей, диагностические события wake/provider/speech/phone-tool/microphone/camera, а также повторные попытки выгрузки Grafana после временных ошибок.
- В описании PR зафиксировано ограничение: аудио, изображения, текст речи, prompts, значения аргументов инструментов и содержимое экрана не должны экспортироваться. Это заявленное свойство изменений; отдельная проверка на устройстве ещё не выполнена.
- Android workflow run [#576](https://github.com/vadimik1969-coder/skytaps/actions/runs/52411126504) для точного HEAD PR #14 на момент записи находится `in_progress`; job `Test, lint and build` выполняет шаг `Run checks and assemble both APKs`. Итог CI и артефакты пока не подтверждены. Не считать PR проверенным и не выдавать APK из этой попытки до завершения CI.
- Базовая ветка `reboot-accessibility-diagnostics` остаётся на `a2697649c2d1291c1d632c2503ae038cfc3682bd`; PR #13 и PR #14 открыты, не слиты. Исходный код базовой ветки в рамках этой записи не менялся.

## 2026-12-29 — build #600 follow-up: correlated Grafana telemetry and safe sequential deletion

- Fresh read-only bridge check completed before source changes. Artifact 18107851839 from Grafana workflow run 52405734034 was present and successful; MCP connected, Loki returned 500 streams, Tempo search returned 50 traces. No newer Grafana artifact existed at the start of this work.
- The #600 trace evidence remains insufficient to identify individual actions: spans lacked session/turn correlation, app/action identity, target fingerprint, control counts and failure reasons. No source change is represented as a fix for the unverified Notebook click or the reported Nimbus persistence yet.
- Expanded the existing allowlisted DiagnosticEvent protocol with random session_id/turn_id, app package, action kind, SHA-256 target fingerprint, before/after control counts, dispatch acceptance and a short allowlisted reason code. No command text, visible labels, field values, screen tree, screenshots or camera frames are uploaded.
- Exported the new fields as OTLP attributes in both Loki log records and Tempo spans. The existing Render MCP bridge and its read-only queries need no architecture change.
- Added action-request/result instrumentation around the Accessibility tool path, including explicit failure reasons such as screen_unchanged, accessibility_rejected, target_moved and screen_changed; added a separate post-action observation event.
- Added NIMBUS_HIDE_REQUESTED and NIMBUS_HIDDEN events. These will show whether the goodbye shutdown path calls the overlay hide routine and whether its floating row was actually detached. The #600 issue is not claimed fixed until device verification.
- Fixed the specific multi-delete guard path conservatively: within an explicit delete-all request only, a next final action is unlocked after a fresh same-app/same-window Accessibility snapshot shows a visible list-row count reduction. The persistent encrypted action journal must also successfully resolve that exact prior action before the in-turn guard is reset. A tap, focus outline or generic screen change is not enough; ordinary single deletes and all other final actions remain at-most-once.
- Added unit coverage for diagnostic correlation fields and redaction. Existing ActionJournal persistence/duplicate protection tests remain in place.
- Source commits in this work: 5507a714, 36efd7a4, c2c8cf25, 512d11d4, 54f9dbb4, 95589d88, c95eeaf4, ee3aa682. Latest code HEAD before this journal update: ee3aa682cab550c49daf7f91aaee95d35616f50b.
- CI for this exact code HEAD has not yet completed. Do not offer the APK until unit tests, lint and debug build pass. PR #13 remains draft/open; main is untouched; no signed/release APK is being produced.
- Device acceptance still required on Redmi Note 9 / Android 12: test two sequential deletions in a delete-all request, verify a second unrelated commit remains blocked, verify Notebook launch actually opens, and check that Nimbus disappears after Отключись. After that test, collect another fresh Grafana artifact through the same bridge and inspect the new correlated fields.

## 2026-12-29 — CI #600 завершён для текущей рабочей ветки

- Ранее отмеченный Android workflow [#576](https://github.com/vadimik1969-coder/skytaps/actions/runs/52411126504) для PR #14 завершился `success`. Job `Test, lint and build` прошёл; job подписания релиза пропущен. Опубликованы артефакты `skytaps-debug` (ID `18097849276`), `skytaps-unsigned` (ID `18098027829`) и `reports` (ID `18099795246`). Запуск проверял HEAD `a1e9ed7f4ccc93367c73d2b497bbc58a6d9eadf0` ветки `restore-full-telemetry-20261229`, а не базовую рабочую ветку.
- Android workflow [#600](https://github.com/vadimik1969-coder/skytaps/actions/runs/52428138044) для точного HEAD `d4873a26ba668856208c1272dca600f98ec975ef` ветки `reboot-accessibility-diagnostics` завершился `success` 2026-12-29. Job `Test, lint and build` прошёл; job подписания релиза пропущен. Опубликованы `skytaps-debug` (ID `18105457346`), `skytaps-unsigned` (ID `18106230836`) и `reports` (ID `18103894779`).
- Успешный CI подтверждает выполнение настроенных проверок и сборку артефактов; установка и пользовательская проверка этого APK на Redmi Note 9 отдельно не подтверждены. PR #14 остаётся отдельной открытой веткой; его изменения не считать слитыми в `reboot-accessibility-diagnostics`.
- Исходный код в рамках этой записи не изменялся.

## 2026-12-30 — voice wake diagnostics and OTLP upload follow-up

- После предыдущей записи в рабочей ветке `reboot-accessibility-diagnostics` появились коммиты от 2026-12-29: добавлены диагностика standby-распознавания wake phrase и кандидатов Vosk, 500 ms audio pre-roll с фиксацией пропущенного аудио, тесты сегментации фразы и фильтрации диагностических событий; затем модель распознавания wake phrase зафиксирована на `en-US`. Также сохранено наблюдение результата после отправленного финального действия и добавлено сжатие повторяющихся speech diagnostics вместе с gzip для OTLP uploads.
- Подтверждённые коммиты в этой последовательности включают `58f8bb68`, `1781a205`, `ac9321d0`, `a1a7b65c` и `418df4ce`. Текущий HEAD ветки при проверке: `418df4ce466a188b01f2794f615a80bdb93b8715`.
- Android workflow [#717](https://github.com/vadimik1969-coder/skytaps/actions/runs/52633039761) для точного HEAD `418df4ce` завершился `success`: job `Test, lint and build` прошёл, debug APK подписан постоянным debug key и сохранён как артефакт; unsigned APK и reports также сохранены. Артефакты: `skytaps-debug` ID `18191659306`, `skytaps-unsigned` ID `18191328303`, `reports` ID `18191659291`. Job `Sign and verify release` пропущен.
- Предшествующий Android workflow [#716](https://github.com/vadimik1969-coder/skytaps/actions/runs/52631893342) для `a1a7b65c` завершился `success`; workflow [#712](https://github.com/vadimik1969-coder/skytaps/actions/runs/52609152983) для `ac9321d0` также завершился `success`. Более ранние промежуточные попытки #708 и #700 завершились `failure`; последующие исправленные проверки #707 и #701 завершились `success`. Эти статусы относятся к соответствующим отдельным коммитам, не к единому непрерывному прогону.
- PR #13 остаётся открытым и не слитым; PR #14 также остаётся отдельной открытой веткой. Успешная CI-сборка подтверждает настроенные проверки и наличие артефактов, но установка и проверка APK на устройстве отдельно не подтверждены. В рамках этой записи исходный код не изменялся.


## 2026-12-30 — CI #738 для Gemini Live negotiation test

- После предыдущей записи добавлен коммит `3aa8c6d76be1746972f706fc01fd8471a86b0b5f`: тест Gemini Live обновлён под фактическую конфигурацию `models/gemini-live-1` и проверяет сохранение `ru-RU` в speech generation config.
- Android workflow [#738](https://github.com/vadimik1969-coder/skytaps/actions/runs/52665082837) для точного HEAD `3aa8c6d76be1746972f706fc01fd8471a86b0b5f` завершился `success` 2026-12-30. Job `Test, lint and build` прошёл; job `Sign and verify release` пропущен.
- Опубликованы артефакты: `skytaps-debug` (ID `18204444131`), `skytaps-unsigned` (ID `18205801264`) и `reports` (ID `18205491847`). Наличие артефактов подтверждено; установка и проверка APK на устройстве не подтверждены.
- В рамках этой записи исходный код не изменялся.

## 2026-12-31 — Gemini Live baseline follow-up and CI verification

- После записи о CI #738 в рабочей ветке добавлены изменения для возврата к baseline build #290: сохранённый экспериментальный режим Gemini Duplex мигрируется на Gemini Live; экспериментальные значения live-model очищаются. Коммит `6174cdd07aab0ce252f124b42c011b545e7761d3`.
- Default Gemini Live model установлен в `models/gemini-live-1` (коммит `cb038da28ac7fecac152821661e22773cc5b34aa`). Затем восстановлена передача `speechConfig.languageCode` в generation config при сохранении явного языка входной транскрипции (коммит `1acf913a6b8cc0103f8b9bfab4621f1f4e542f96`).
- Для этих последовательных изменений Android workflow #735 завершился `success`; #736 был `cancelled`; #737 завершился `failure` на шаге `Run checks and assemble both APKs`. Причина сбоя по доступной сводке job не устанавливается, поэтому не приписывается конкретной ошибке.
- Коммит `3aa8c6d76be1746972f706fc01fd8471a86b0b5f` обновил Gemini Live negotiation test под `models/gemini-live-1` и проверку сохранения `ru-RU` в speech generation config. Android workflow #738 для этого точного HEAD завершился `success`; результаты и артефакты #738 записаны выше.
- Документационный коммит `c49f171536711db11ef4938ea45bcd99578dd7a8` зафиксировал результат #738; Android workflow #739 для точного HEAD завершился `success`. Текущий HEAD рабочей ветки при проверке — `c49f171536711db11ef4938ea45bcd99578dd7a8`.
- Успешные CI подтверждают настроенные проверки и сборку артефактов, но не установку и проверку APK на устройстве. В рамках этой записи исходный код не изменялся.


## 2026-12-31 — Viber/Notes outcome verification and success-response gating

- После предыдущей записи в рабочей ветке добавлена серия изменений для подтверждения реального результата телефонных действий: отправка текстового сообщения Viber привязана к неизменённому черновику и явному русскому подтверждению; голосовая запись не должна подменять запрос на текст. Для Xiaomi Notes уточнено распознавание сохранения/выхода и проверка появления новой заметки в списке. Также добавлены проверки очистки composer Viber и блокировка сообщения об успехе после ошибки исполнителя или неподтверждённого сохранения. Последние коммиты серии: `b75f341bfb`, `6ba84d63a7`, `0adb9e16d8`, `0ed58f7a30`, `3c8a262b36`, `15f878a6cc`, `5b3c47fbda`, `4488f2e022`, `96476c8425`, `8d4460a43d`, `8a0da212d3`, `a8b8c1f0ae`, `c8bace8f96` и `f1bebed9cb`.
- Отдельно добавлено однократное приветствие Nimbus после готовности Gemini Live (коммиты `835e7dc100` и `271ee514e2`); промежуточный коммит `3c8a262b36` исправил компиляцию/отправку приветствия после настройки Gemini. Также обновлены тесты русскоязычного подтверждения отправки и выбора текстовой заметки.
- Android workflow [#777](https://github.com/vadimik1969-coder/skytaps/actions/runs/52895498835) для коммита `8d4460a43d`, [#779](https://github.com/vadimik1969-coder/skytaps/actions/runs/52895741209) для `8a0da212d3`, [#781](https://github.com/vadimik1969-coder/skytaps/actions/runs/52896430216) для `a8b8c1f0ae` и [#782](https://github.com/vadimik1969-coder/skytaps/actions/runs/52896698887) для точного текущего HEAD `f1bebed9cb4698444dd7d9805f4887cf3cda52bc` завершились `success`. В каждом из этих запусков job `Test, lint and build` прошёл, а `Sign and verify release` был пропущен. Промежуточные запуски #769, #771 и #772 завершились `failure`; последующие успешные запуски относятся к исправленным более поздним коммитам.
- Для CI #782 подтверждены артефакты: `skytaps-debug` (ID `18302545777`), `skytaps-unsigned` (ID `18302545792`) и `reports` (ID `18302460498`). Установка и проверка этой сборки на устройстве не подтверждены.
- Текущий HEAD рабочей ветки при проверке: `f1bebed9cb4698444dd7d9805f4887cf3cda52bc`. Эта запись фиксирует уже существующие коммиты и CI; исходный код в рамках обновления журнала не изменялся.

## 2027-01-01 — interruption handling and rear-camera-only policy follow-up

- После предыдущей записи в рабочую ветку добавлены изменения для разделения остановки текущей задачи и полного завершения голосовой сессии. Добавлена обработка тихой ранней отмены и сброс состояния interruption на границах локальных utterance; добавлены тесты отдельных речевых ходов и различения task cancellation от session shutdown. Подтверждённые коммиты: `10e67c112aa5`, `523aa4c17cec`, `9e99051e35a7`, `5352295e3b46`, `7d4ecc59b080`, `8e2cd42d8dd8`, `f028c64b9260`, `9e1cbc57cdd6`.
- Дополнительно закреплена политика только задней камеры: удалён выбор фронтальной камеры из Nimbus и assistant policy, исключена фронтальная камера из discovery, добавлены ограничения lens policy и проверка отклонения front-camera requests. Также добавлена голосовая обратная связь об ограничении камеры. Коммиты серии включают `1817fcb7d9ab`, `bd2e9e7d61a9`, `522a67eb5c76`, `fca862cd6c24`, `73132f5c2a57`, `7d7d5c5fc10f`, `f91ea1ff0ff3`, `36a0703b63be`, `680b95cce42c`, `95e9d1947d85` и `6d5b9d0ec34c`.
- Android workflow runs #866, #867, #868, #869, #870, #871, #872, #873, #874, #875 и #876 для последовательных коммитов этой серии завершились с сочетанием `failure` и `cancelled`; успешного CI для текущего HEAD `6d5b9d0ec34cdcd20dd352c55c4ce9a1af6fe9d9` не подтверждено. В логе run [#876](https://github.com/vadimik1969-coder/skytaps/actions/runs/53041656367) установлена конкретная причина: `CameraLensFacingTest.kt` ссылается на неразрешённый символ `FRONT` в трёх местах; задача `:app:compileDebugUnitTestKotlin` завершилась ошибкой. APK-артефакты этим запуском не опубликованы.
- Текущий HEAD рабочей ветки при проверке: `6d5b9d0ec34cdcd20dd352c55c4ce9a1af6fe9d9`. Изменения исходного кода уже присутствуют в перечисленных коммитах; в рамках этой записи обновлён только журнал. Установка и проверка APK на устройстве не подтверждены.


## 2027-01-01 — app launch hand-off: avoid false failures while Accessibility loads

- Before source changes, checked the Grafana → Render → GitHub bridge. Render health returned HTTP 200 and MCP connected. The latest artifact (created 2027-01-01 01:46 UTC) reported Tempo search completed with 50 traces and no bridge failures. Loki returned zero entries, but the query result carried `unsupported_query`; this is a query-compatibility limitation, not evidence that the phone emitted no logs. The Tempo results were legacy `NIMBUS_HIDDEN` traces and did not represent a new phone test.
- In `PhoneService.kt`, changed the app-launch hand-off after Android has already confirmed the target foreground package. The controller now retries obtaining the destination Accessibility root without treating a transient null/protected/unready root as a launch failure. If controls are still unavailable after the bounded wait, it returns `launchVerified=true`, `screenReady=false`, and `launch_verified_controls_pending`, instructing Gemini to observe again rather than launch twice or tell the user the app failed to open.
- Source commit: `c52d9806a62e4504f5014ef00909e7313b586d58`. Android workflow #886 for this exact commit subsequently completed successfully; the result and artifact IDs are recorded in the following journal entry. Device behavior remains unverified.

## 2027-01-01 — CI #886 completed for app-launch hand-off

- Android workflow [#886](https://github.com/vadimik1969-coder/skytaps/actions/runs/53071998095) for exact HEAD `c52d9806a62e4504f5014ef00909e7313b586d58` on `reboot-accessibility-diagnostics` completed with `success` on 2027-01-01. Job `Test, lint and build` passed, including checks and assembly of both APKs; debug signing and artifact-save steps passed. `Sign and verify release` was skipped.
- Published artifacts: `skytaps-debug` (ID `18374406070`), `skytaps-unsigned` (ID `18373822611`) and `reports` (ID `18374595695`). Artifact presence is confirmed; installation and device testing are not confirmed.
- The source change remains limited to the app-launch hand-off described above: it distinguishes a verified foreground launch from destination controls that are not ready yet, and instructs the next observation rather than reporting a false launch failure or launching again. No further source change is represented by this journal update.


## 2027-01-02 — Gemini Live recovery, wake rearming and Notes verification

- После предыдущей записи от 2027-01-01 в рабочей ветке добавлены изменения для восстановления голосового цикла после штатного закрытия Gemini Live: фиксируется причина завершения сессии, выполняется безопасное повторное подключение без повторного запуска уже отправленных телефонных действий, а после live notice сохраняется активность ассистента и повторно вооружается локальный wake listener. Добавлена обработка распространённого варианта русской транскрипции wake phrase Vosk. Для Xiaomi Notes добавлено ожидание обновления списка перед проверкой сохранённой заметки. Подтверждённые коммиты включают `5c97ea16c310`, `a605d800666d`, `314eab730ff5`, `f9a8fe5d5d43`, `9467103e23ea`, `d6cba4511ba8`, `7fecace4f02a`, `b5466ddb2746` и текущий HEAD `8a6086631832`.
- Android workflow [#915](https://github.com/vadimik1969-coder/skytaps/actions/runs/53212925001) и [#914](https://github.com/vadimik1969-coder/skytaps/actions/runs/53212920401) для точного HEAD `8a60866318326db935361daace761c9f40736d95` завершились `success` 2027-01-01. В обоих запусках job `Test, lint and build` прошёл, debug APK был подписан постоянным debug key и оба APK сохранены как артефакты; `Sign and verify release` пропущен. Артефакты #915: `skytaps-debug` ID `18429838884`, `skytaps-unsigned` ID `18431151054`, `reports` ID `18430791797`. Артефакты #914: `skytaps-debug` ID `18429449931`, `skytaps-unsigned` ID `18431096144`, `reports` ID `18429973508`.
- Дополнительные Android workflow #912 для `b5466ddb2746`, #907 для `d6cba4511ba8`, #904 для `9467103e23ea` и #902 для `5c97ea16c310` также завершились `success`. Некоторые промежуточные запуски (#908–#910) были отменены; их статус не смешивается с успешными проверками последующих коммитов.
- Текущий HEAD рабочей ветки при проверке: `8a60866318326db935361daace761c9f40736d95`. CI подтверждает прохождение настроенных проверок и наличие APK-артефактов; установка и проверка этой сборки на телефоне отдельно не подтверждены. В рамках этой записи исходный код не изменялся.
