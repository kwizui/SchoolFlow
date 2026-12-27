# SchoolFlow 2.9.0 Beta — Технический отчёт

**Версия клиента:** `2.9.0-beta` (`versionCode = 93`) · Developer Edition: `2.9.0-beta-dev` (`versionCode = 93`)  
**Версия сервера:** `SERVER_VERSION = "2.9.0-beta"` ([server/schoolflow_server.py](server/schoolflow_server.py), пробрасывается в `V18Application`)  
**Дата сборки:** 2026-12-27  
**Статус:** **Клиентские release APK собраны, подписаны v2 и проверены на `emulator-5580` поверх `2.8.1-alpha (v92)`. Деплой и живая проверка VPS — `BLOCKED` (тайм-аут `/v1/health`).**

> [!NOTE]
> Это исключительно техническое обновление: новые пользовательские функции не добавлялись, визуальная концепция **AMOLED Minimal Dark** и существующий ребрендинг **SchoolFlow** полностью сохранены.

---

## 1. Сравнительная таблица: до и после оптимизации

| Показатель | До (`2.8.1-alpha`, v92) | После (`2.9.0-beta`, v93) | Улучшение |
| --- | --- | --- | --- |
| Размер APK (`arm64-v8a`) | 9 691 773 Б (9.24 МБ) | **9 536 678 Б (9.09 МБ)** | **-155 095 Б (-1.6%)**; raw: **-543.2 КБ** |
| Размер APK (`armeabi-v7a`) | 9 401 193 Б (8.97 МБ) | **9 246 098 Б (8.82 МБ)** | **-155 095 Б (-1.6%)** |
| Размер APK (`x86_64`) | 9 916 891 Б (9.46 МБ) | **9 761 800 Б (9.31 МБ)** | **-155 091 Б (-1.6%)** |
| Размер APK (`universal`) | 15 985 475 Б (15.24 МБ) | **15 830 384 Б (15.10 МБ)** | **-155 091 Б (-1.0%)** |
| `classes.dex` (`arm64-v8a`) | 7 808.3 КБ raw / 3 823.5 КБ comp | **7 289.7 КБ raw / 3 680.0 КБ comp** | **-518.7 КБ raw (-6.6%) / -143.4 КБ comp** |
| R8 `seeds.txt` | 9 165 строк | **2 748 строк** | **-6 417 (-70.0%)** |
| Размер `base.apk + lib` на устройстве (`x86_64`, без `oat`) | 17 564 КБ (`25 600 - 8 036`) | **17 412 КБ** (`oat`: `Permission denied`) | **-152 КБ** |
| Потребление RAM (fresh uncompiled, PSS) | 31 234 КБ (Native 9 732 / Dalvik 3 880) | **32 813 КБ** (Native 9 760 / Dalvik 3 896) | Без роста кучи (+0.3% Native / +0.4% Dalvik) |
| Потребление RAM после `speed-profile` (PSS) | не измерялось отдельно | 39 305 КБ (Native 9 768 КБ) | Ожидаемый mmap скомпилированного `.odex/.art` |
| Фоновая нагрузка CPU (3 с после старта) | не измерялась | **0% user + 0% kernel** (`dumpsys cpuinfo`) | Минимальная нагрузка в покое |
| Холодный запуск (`x86_64`, 3 прогона) | 1 155 / 722 / 683 мс (среднее 853 мс) | **477 / 623 / 633 мс (среднее 578 мс)** | **-275 мс (-32.3% среднее, -58.7% Run 1)** |
| Время авторизации МЭШ | не измерялось (`BLOCKED` без live-учётных данных) | Убран 1 лишний TLS pre-flight (`isMosClientValid`) | **-1 сетевой RTT** (живое время: `BLOCKED`) |
| Количество сетевых запросов | 60s вечный polling квоты, N×N 30-мин `updatePeriodMillis`, повторные GET | `repeatOnLifecycle` + backoff в квоте, `updatePeriodMillis="0"`, `SupervisorJob`-дедупликация | Исключён фоновый polling |
| Энергопотребление (mAh / Battery Historian) | Не измерялось (нет долгого прогона на физ. устройстве) | Исправлены `conserve`/`AllowWhileIdle`, убран screen-off 300с `WIDGET_TICK`, `repeatOnLifecycle` на таймерах | **Замер mAh: `BLOCKED`** (недоступен стенд длительного профиля) |
| Количество зависимостей (`libs.versions.toml`) | 24 библиотеки (runtime + test) | 24 (сохранены все функции; сужены R8 keep-правила) | **0** удалённых runtime-зависимостей без потери функций |
| Android Lint (`lintStandardDebug`) | 1 ошибка (`WrongConstant`), 323 предупреждения | **0 ошибок**, 328 предупреждений | **-1 ошибка (0 ошибок)** |
| `dev-api.example.com` в `standardRelease` DEX | `True` | **`False`** | Утечка dev-хоста устранена |
| `baseline.prof` | 9 044 Б (только библиотеки) | **11 630 Б** (библиотеки + SchoolFlow) | Покрыт старт и ключевые экраны |

> [!NOTE]
> `du -sk` для `2.9.0-beta` вернул `Permission denied` на подкаталоге `oat/`, поэтому итоговый размер установленного приложения указан строго apples-to-apples по `base.apk + lib/` (**17 564 → 17 412 КБ**).

---

## 2. Выполненные изменения по подсистемам

### Авторизация, безопасность и изоляция аккаунтов
- **Защита cookies/токенов от редиректов и `fetch`:** `MeshCookieRefresh.kt` и `MeshQrLogin.kt` проверяют `isAllowedAuthUrl` (`https://`, без userinfo, порт 443, точный `mos.ru`/`*.mos.ru`, либо локальный тестовый override), читают ответы с лимитом 2 МБ и удаляют cookies при `Max-Age=0`. `MeshCdzApiClient.kt` и `MeshCdzSessionManager.kt` ограничивают отправку `Authorization`, `Auth-Token` и `Cookie` только разрешёнными HTTPS-хостами `mos.ru`; `downloadAuthorizedImageBytes` переведён на потоковый счётчик байтов.
- **Стабильность сессий:** `DiaryOAuthManager.kt` и `DiaryAuthLayer.kt` больше не сбрасывают активное OAuth-рукопожатие при поддельном/пустом `state`, не инвалидируют refresh-токен на непрозрачный HTTP `403` или не-401 HTML, а также пропускают лишний GET `isMosClientValid` перед открытием браузера.
- **Изоляция rate-limit и cooldown:** `RequestCoordinator.kt` и `MeshAntiFraudGuard.kt` разделяют `accountRestriction` и `cookieRefreshBlockedUntil` по `accountId`, а `SchoolDataProvider.kt` передаёт хост в проверку/запись `HTTP 429`, исключая отравление `school.mos.ru` ошибками `authedu.mosreg.ru`. `MeshAuthorizedHttp.kt` проверяет `isAccountRestrictionResponse` на повторном запросе, допускает один коалесцированный refresh на `401`, проверяет `providerId` аккаунта и не подменяет выбранного ученика первым ребёнком из списка.
- **WebView и логирование:** `MeshAuthSheet.kt` ограничивает переходы в WebView схемой `https://`, отключает `file://`/`content://`/popups, очищает cookies/`WebStorage` при открытии и закрытии, скрывает query-параметры в SSL-ошибках, валидирует `https://` в `openLink`, переносит генерацию QR 1024×1024 на `Dispatchers.Default`. `SafeEducationalWebViewDialog` (`DigitalAssignmentScreen.kt`) получил `onRelease` с `destroy()`. `SessionDiagnostics.logcatEnabled` по умолчанию `false` (включается только в `BuildConfig.DEBUG`).
- **Очистка и изоляция кешей:** `SchoolApp.kt` использует `dagger.Lazy`, последовательно восстанавливает облачную сессию перед дневниковой и при удалении аккаунта очищает `meals`, `olympiads`, `workbook`, `classRating`, `meshAuthorizedHttp`, `meshCdzSessionManager`, `digitalAssignmentRepository` и `digitalAssignmentAiAssistant`. `ClassRatingRepository.kt` получил `clearForAccount`/`clearForOwner` и точечную очистку в `disableOptIn`. `WorkbookRepository.kt` перевёл `draftsDir` на хешированный `ownerKey|accountId`, удаляет черновики при очистке и откатывает скопированные файлы при ошибке. `CdzClassificationCoordinator` изолирует классификации по `ownerKey` (без fallback к чужому не-изолированному ключу). `CloudSessionManager.clearLocalSessionOnly` очищает `devSimulationToken`, `lastActiveSessionId`, `cloudSyncLocalChatsConsent`, preview-флаги и WebView cookies. `DiarySyncCoordinator.deleteImportedPersonalData` проверяет `ownerKey`.

### Сеть, синхронизация, Room и функциональные модули
- `SchoolRepository.kt` + `SchoolDatabase.kt`: `onDataChanged` вынесен за пределы `db.withTransaction`; `restoreFromCloud` переведён с разрушительного `replace()` на diff-основу `write()` (не затирает `study_materials.homeworkId`/`lessonId`); при замене конфликтующего `override` выживающие уроки предварительно отсоединяются (`UPDATE lessons SET overrideId = NULL`), сохраняя `grades.lessonId` и `study_materials.lessonId`; добавлен `isEntityLinkedForOwner` (убран N+1 в `setHomeworkDone`).
- `CloudSyncEngine.kt`: добавлен dirty-флаг `pendingBackgroundResync` при занятом `syncMutex`; удаления чатов и сообщений в `applyDeltaBatch` ограничены `ownerKey`.
- `MealsRepository.kt`, `OlympiadsRepository.kt`, `ClassRatingRepository.kt`: дедупликация переведена на `SupervisorJob` + 2-аргументный `remove(key, deferred)`; атомарная замена файлов кеша; в `MealsRepository.ensureOrdersForDate` убрано ложное покрытие незагруженных недель при скачке по датам.
- `SchoolDataProvider.kt`: остаточные таймауты (`call.timeout()`) в `enrichHomeworksWithAdditionalMaterials` и повторная загрузка `curriculum`/`visitsRes` при ротации токена во время параллельного батча.
- `CloudBackendClient.kt`: `activeCalls` set для отмены всех параллельных запросов, проверка `ownerKey` при записи квоты из ошибок, ограничение `http://` в Developer Edition адресами loopback.
- `CyrillicOcrEngine.kt`: `Mutex`, атомарная запись `rus.traineddata.tmp` с проверкой размера и ограничение максимальной стороны до `2200 px` в `preprocessForOcr`. `AttachmentStore.kt`: `bmp.recycle()` в `finally` и более ранний `inSampleSize`.
- `DigitalQuestionRenderer.kt`: потоковое чтение изображений с лимитом 8 МБ и `conn.disconnect()` в `finally`.
- `DigitalAssignmentViewModel.kt`: `LruCache` 10 МБ вместо 64 МБ, флаг `completedFlag` против перезаписи финального ответа ЦДЗ опоздавшим частичным сохранением.
- `DigitalAssignmentScreen.kt`: `TypedAnswerEditDialog` защищает сложные типы заданий от порчи в `DigitalAnswer.Text`; `requestFullClose` останавливает обработку/таймер только после подтверждения.
- `AutoRequestRouter.kt`: регулярные выражения с границами слов вместо ложных совпадений подстрок (`подробно`, `промокод`, `школьная программа`).
- `Grades.kt`: `extractPeriodOrdinal` сначала ищет цифру перед названием периода (`«Модуль 2, 1 полугодие» → 1`).
- `DigitalAssignmentMapper.kt`: дедупликация по заголовку только для материалов без собственных ID/URL.
- `MeshTeachers.kt`: сохранение имён учителей при частичном пересечении наборов ID со-преподавателей.
- `ClassRatingViewModel.kt` / `ClassRatingScreen.kt`: вычитание `hiddenSlotIds` после слияния и устойчивый ключ `itemsIndexed`.
- `DelayedSubmitTimer.kt`: `mutableIntStateOf`, убрана тавтология в `confirmValueChange`, исправлена опечатка «чтобы».

### Батарея, RAM, CPU, Compose UI и размер APK
- `WidgetTypography.kt`: исправлена единственная предсуществующая ошибка Lint (`WrongConstant`).
- `widget_*_info.xml`: `android:updatePeriodMillis="0"`. `SchoolWidgets.kt`: `force = false` на `onUpdate`, повторное использование `appScope`, очистка логов. `BackgroundUpdates.kt`: исправлена инверсия `conserve`/`AllowWhileIdle` и отключён бесконечный 300с `WIDGET_TICK` при выключенном экране.
- `AiQuotaCaption.kt`, `Homework.kt`, `DigitalAssignmentScreen.kt`: циклы переведены на `repeatOnLifecycle(Lifecycle.State.STARTED)`; для квоты добавлен backoff 60с → 300с и лимит попыток.
- `StyledWidgetRenderer.kt`: выделен `progressHeightDp` (ноль одноразовых битовых карт при замере) и переиспользован `WHITESPACE_REGEX`. `WidgetPreferences.kt`: `flowOn(Dispatchers.IO)` и однократный парсинг JSON в `edit()`.
- `AiChatScreen.kt`: split streaming Markdown (отделены готовые абзацы от активного хвоста). `Root.kt`: мемоизация `liveScheduleInput` и lambda-`offset` индикатора. `Controls.kt`: `drawWithCache` в `FlowCheckmarkToggle`. `HapticEngine.kt`: 5-секундный кеш системного флага вибрации. `WidgetPreview.kt`: `LifecycleResumeEffect` для `canScheduleExact`. `Settings.kt`: `remember` вместо 250 КБ JSON в `rememberSaveable`.
- `app/proguard-rules.pro`: удалены blanket `-keep` правила для `credentials`, `googleid`, `**$$serializer`, `ListenableWorker`, `@EntryPoint`, `RoomDatabase { *; }`, `AppWidgetProvider { *; }`.
- `app/src/main/baseline-prof.txt`: добавлен собственный ART-профиль запуска и горячих экранов.
- Удалены: `social_media` в `file_paths.xml`, неиспользуемые импорты в `AiAccountAndSettingsScreens.kt`, повтор предложения в `openai_gpt_6_2_sol.txt`. Строка `dev-api.example.com` перенесена за `BuildConfig.IS_DEVELOPER_EDITION`.

### Сервер (`server/`, `SERVER_VERSION = "2.9.0-beta"`)
- `schoolflow_server.py`: `resolved_client_ip()` за локальным Nginx (при `SCHOOLFLOW_CALL_TRUST_LOCAL_TLS_PROXY=true`), проверка `len(SCHOOLFLOW_TOKEN_SECRET) >= 32` в `production`, `GEMINI_UPSTREAM_BASE` в `call_gemini`, проброс `SERVER_VERSION` в `V18Application`, `Connection: close` при некорректном размере тела, устранена двойная нормализация тела Gemini через флаг экземпляра, rate-limit на legacy `register`/`login`/`promo`.
- `v18_router.py`: проверка непустого `token_secret` в `production`, `server_version=self.server_version`, `api_limiter` на `/v1/developer/subscriptions/lookup`, прямой SQL для `GET /v1/ai/chats`.
- `auth_service.py`: атомарные `AND consumed_at IS NULL` и `AND revoked_at IS NULL` с проверкой `rowcount`, полный `_build_user_dto` на `/v1/auth/refresh`, `recovery_email_verified = 0`, единая квота `FREE = 25`.
- `class_rating_service.py`: удалён избыточный N+1 `SELECT` и write-on-GET `_can_hide_rating`.
- `sync_service.py`: детекция конфликтов по `client_version < server_version` (не зависит от смещённых часов клиента), ограничение `updated_at`, валидация диапазона `value` и конечного положительного `weight`.
- `google_auth.py`: 60с cooldown принудительного обновления JWKS и `User-Agent: SchoolFlow-Backend/2.9-beta`.
- `.env.example`: `SCHOOLFLOW_HOST=127.0.0.1`.

---

## 3. Результаты проверок

| Проверка | Результат |
| --- | --- |
| Python backend (`python -B -m unittest discover -s server`) | **30 тестов, OK** (0 ошибок, 0 пропусков) |
| Android JVM (`testStandardDebugUnitTest`) | **439 тестов, 0 ошибок, 0 пропусков** (включая новый `Release290BetaTest.kt`) |
| Android JVM (`testDeveloperDebugUnitTest`) | **440 тестов, 0 ошибок, 0 пропусков** |
| Android Lint (`lintStandardDebug`) | **0 ошибок**, 328 предупреждений |
| `assembleStandardRelease` (R8 + Resource Shrinking + ArtProfile + LintVital) | **BUILD SUCCESSFUL** |
| `apksigner verify --verbose` | **APK Signature Scheme v2 = `true`** для всех 4 APK |
| `aapt2 dump badging` (`universal`) | `app.schoolflow`, `versionCode='93'`, `versionName='2.9.0-beta'`, `minSdk='28'`, `targetSdk='37'` |
| Обновление `2.8.1-alpha (v92) → 2.9.0-beta (v93)` на `emulator-5580` (API 36) | `Success`, `firstInstallTime` сохранён (`2026-12-27 20:05:48`), чистый рендер стартового экрана AMOLED Minimal Dark, **0** `AndroidRuntime:E`, **0** строк `SkullFlowSession` в logcat (проверка 5 авторизованных вкладок — `BLOCKED`, т.к. эмулятор не авторизован в МЭШ) |

---

## 4. Собранные APK (`qa/2.9/`)

Контрольные суммы сохранены в [qa/2.9/SHA256SUMS.txt](qa/2.9/SHA256SUMS.txt).

| Файл | Размер | SHA-256 | v2 |
| --- | --- | --- | --- |
| `qa/2.9/SchoolFlow-2.9.0-beta-v93-arm64-v8a-release.apk` | **9.09 МБ** (`9 536 678` Б) | `b166ce0d51fbe662ff59571c2d76a22a155c06ddb649a55f10e7f49b371dcb2d` | `true` |
| `qa/2.9/SchoolFlow-2.9.0-beta-v93-armeabi-v7a-release.apk` | **8.82 МБ** (`9 246 098` Б) | `5b01a3f8f627f84017320675802a73e39651d86a86d73c890275b14e6eefda81` | `true` |
| `qa/2.9/SchoolFlow-2.9.0-beta-v93-x86_64-release.apk` | **9.31 МБ** (`9 761 800` Б) | `9f7d3237d0ea589c5b0d2be3f1f1b04c1ec3f15523d1e8f46ec626713583de36` | `true` |
| `qa/2.9/SchoolFlow-2.9.0-beta-v93-universal-release.apk` | **15.10 МБ** (`15 830 384` Б) | `83b3b00aec8e2e9ce647a5f7d2df60151025ef9d9060dc39444ff0bb04192540` | `true` |

---

## 5. `BLOCKED` и оставшиеся архитектурные задачи перед 3.0

### `BLOCKED` (требуются внешние доступы / стенды)
- **`BLOCKED` — Деплой и живая проверка VPS (`https://api.example.com/v1/health` и `https://dev-api.example.com/v1/health`):** оба адреса завершились тайм-аутом из текущей среды. Деплой через `server/deploy/deploy_v19.sh` и живая проверка `server/deploy/verify_live_v19.py` не выполнялись.
- **`BLOCKED` — Живые тесты МЭШ / «Моей школы» / Google Sign-In / реального Gemini через VPS:** отсутствуют реальные тестовые учётные данные и сеть до VPS.
- **`BLOCKED` — Профилирование mAh / Perfetto / Macrobenchmark и проверка Android 9–15 / 17:** в текущей среде доступен только `emulator-5580` (API 36, `x86_64`).

### Открытые решения для владельца (намеренно НЕ ломались в 2.9 Beta)
1. **Release keystore (`app/build.gradle.kts`):** `release` подписан `signingConfigs.getByName("debug")` для совместимости обновлений поверх `2.8.1-alpha`. Для публичного релиза 3.0 необходим отдельный релизный keystore.
2. **Встроенные RFC 7591 OAuth-токены (`DiaryAuthLayer.kt`):** сохранены, чтобы не сломать живой вход МЭШ / «Моей школы»; для публичного 3.0 рекомендуется регистрация собственного `MESH_OAUTH_CLIENT_ID` и `schoolflow://oauth/mesh`.
3. **Крупнейшие резервы размера APK (без потерь функциональности):**
   - `tesseract4android` + `assets/tessdata/rus.traineddata` (`4.56 MiB` comp на `arm64-v8a` / `10.54 MiB` на `universal` + двойная копия `3.86 МБ` в `filesDir`): перевести в Dynamic Feature Module или загрузку с VPS с проверкой SHA-256 после включения VPS.
   - `app/src/main/res/font/inter.ttf` (`447.1 KiB` comp / `856 KB` raw, используется только в виджетах): сделать subset (кириллица + латиница + `tnum`, `wght=300..700`, фиксированный `opsz=14`) — в текущей среде отсутствует `fontTools`.
   - `kotlin/**/*.kotlin_builtins` (`~12 KiB` comp): исключение добавлено в `app/build.gradle.kts`, однако AGP упаковывает ресурс из kotlin stdlib другим путём (`True -> True`).
4. **Средний приоритет для 3.0:** пул соединений PostgreSQL (`psycopg_pool`), миграция сервера на колонки Room v11–v16 (`sync_service.py`), единый JWT-middleware для legacy `/v1/ai/chat*` маршрутов, `ownerKey` на базовых таблицах Room (`subjects`/`lessons`/`grades`/`homework`), очистка осиротевших файлов `task_attachments`/`ai_attachments`, а также исправление `HAPTIC_FEEDBACK_ENABLED` deprecation и вынесение `kotlin-gradle-plugin` classpath в `build.gradle.kts`.
5. **Примечание по Git:** в текущей копии рабочей папки отсутствует каталог `.git`, поэтому аудит `git status` / `git ls-files` недоступен. Сборки и исходный код никуда не публиковались.
