# История изменений SchoolFlow

## 2.9.2 Beta — Quiet Quartz виджеты, полный anti-slop редизайн и оптимизация

Сборка 95, Standard Edition и сервер (`SERVER_VERSION = "2.9.2-beta"`, полная синхронизация версий клиента и бэкенда). Техническое и дизайн-обновление в рамках Beta без новых пользовательских функций.

### Виджеты (Quiet Quartz) и энергопотребление
- Исправлен критический пропуск в `res/xml-v31/widget_*_info.xml`: на всех 5 виджетах (`day`, `wide`, `small`, `strip`, `grades`) установлено `android:updatePeriodMillis="0"` вместо `1800000` (подтверждено внутри бинарного release APK и через `dumpsys appwidget`).
- Внедрён продакшен-рендерер `QuietQuartzWidgetRenderer.kt` (+15 компактных макетов `res/layout/qq_*.xml`) для пресетов по умолчанию (`AMOLED`, `TRANSPARENT`, `TRANSPARENT_DARK`, `TRANSPARENT_LIGHT`, `SNOW`) с полным сохранением пользовательских тем, glow, Liquid Glass и AI-кастомизатора.
- Чистый `#000000`, концентрические скругления (`24dp` / `8dp`, `20dp` на 4×1 полосах), спокойная типографика `Inter 400/500`, живой Android `Chronometer` с `tnum` (без `WakeLock` и фоновых сервисов; при `allowLive = false` отображает `X мин`), нулевое дублирование активного урока и видимость всех 7 уроков на `DAY 4×4`.
- Обновлены `WidgetStyle.kt`, `WidgetPalette.kt`, `WidgetDimensions.kt`, `WidgetPreferences.kt` (миграция v4 → v5: `height = 2, radius = 14`), `WidgetRenderer.kt` (байтовый `LruCache` для бейджей, `zone.id` в `renderFingerprint`, уникальный `requestCode` в `PendingIntent`).
- В `StyledWidgetRenderer.kt` добавлены байтовые `LruCache` для `clockHalos` (512 КБ), `progressBitmaps` (512 КБ) и `badges` (1 МБ) с очисткой в `clearCaches()`/`trimCaches()`.
- Создана debug-only система предпросмотра виджетов (`app/src/debug/` — 0 байт в release APK): галерея, Compose `@Preview`, фикстуры, 3 ранних варианта (`A/B/C`) и 3 премиальных (`P1 Quiet Quartz`, `P2 Swiss Paper`, `P3 Linear Slate`).

### Полный anti-slop редизайн всего приложения
- Применены документированные правила `anthropics/skills · frontend-design`, `pbakaus/impeccable`, `heydamir/unslop`, `Nutlope/hallmark`, `Vanszs/AntiSlopUI`, `developer.android.com` (App Widgets) и Apple HIG / Linear (концентрические скругления `Inner R = Outer R − Padding`).
- `Theme.kt`: гармонизированные нейтрали и WCAG AA палитры (`amoledColors` поверх `#000000` и `lightColors`), `FlowShape.sheet = 24.dp`, веса `schoolTypography` строго `Normal (400)` и `Medium (500)`.
- Выполнена замена 69 вызовов `Bold`/`ExtraBold`/`Black`/`SemiBold` на `FontWeight.Medium` в 19 UI-файлах (сохранены enum-маппер `WidgetVisualStudio.kt` и HTML-парсер `<strong>` в `DigitalQuestionRenderer.kt`).
- `Components.kt`, `JournalComponents.kt`, `SegmentedControls.kt`, `GradeComponents.kt`, `Root.kt`, `Today.kt`, `MealsScreen.kt`, `SchoolHubScreen.kt`, `WorkbookScreens.kt`: волосяные границы `0.75.dp` `c.line`, прогресс `2.dp`, скругления оценок `8.dp`, концентрический сегментный переключатель `12 / 4 / 8 dp`, спокойный `UniformAiTriggerButton` в стиле `selectedSurface`, убраны жёсткие оранжевые/жёлтые/неоновые акценты и ALL-CAPS даты.
- Финальная полировка по живым скриншотам:
  - `MeshScheduleScreen.kt`: убраны зелёная внешняя рамка и зелёная заливка активной карточки (`0.75.dp` `c.line`, `c.raised` + текст `Идёт сейчас` в `c.green`), убрана повторяющаяся янтарная пилюля `Н · План` (спокойная типографика `c.amber`/`c.red`).
  - `GradesScreen.kt`: убран `.uppercase(ru)` на заголовках дат; убрано дублирование названия и дат `Аттестационный период` из каждой карточки предмета — диапазон дат выводится один раз под фильтром периода.

### Мелкие оптимизации и тесты
- `DiarySyncCoordinator.kt`: вынесен `backupJson` и убран лишний `?.`. Исправлены предупреждения компилятора в `Root.kt:1047` и `StyledWidgetRenderer.kt:1382`.
- Добавлен `Release291BetaTest.kt`; обновлены версии в 30 `Release*Test.kt` и осознанные дизайн-контракты в `BackupTest.kt`, `WidgetCustomizationTest.kt`, `DesignSystemTest.kt`, `ThemePaletteTest.kt`, `StyledWidgetViewsTest.kt`.

[Отчёт 2.9.2 Beta](REPORT-2.9.2-BETA.md)

## 2.9.0 Beta — Глобальная оптимизация, безопасность и стабилизация

Сборка 93, Standard Edition и Developer Edition (`SERVER_VERSION = "2.9.0-beta"`). Чисто техническое обновление без новых пользовательских функций и без редизайна (сохранён AMOLED Minimal Dark).

### Авторизация, безопасность и изоляция аккаунтов
- Строгий allowlist `https://*.mos.ru` (без userinfo и нестандартных портов), ограничение размера тела ответа (2 МБ) и корректное удаление cookies (`Max-Age=0`) в `MeshCookieRefresh` и `MeshQrLogin`.
- В `MeshCdzApiClient` и `MeshCdzSessionManager` отправка `Authorization`, `Auth-Token` и `Cookie` строго ограничена разрешёнными HTTPS-хостами `mos.ru` (устранён риск утечки сессионных данных через параметр `fetch` и внешние редиректы), а загрузка изображений переведена на потоковое чтение с жёстким лимитом.
- Защита OAuth-рукопожатия от сброса поддельным redirect (`DiaryOAuthManager`, `DiaryAuthLayer.consumePendingHandshake`) и отказ от сброса сессии на непрозрачный HTTP `403` / нестандартный HTML.
- Пропущен лишний сетевой pre-flight `isMosClientValid` перед открытием браузера (-1 TLS RTT на каждый вход).
- Усилена изоляция rate-limit и cooldown по `accountId` и хосту (`RequestCoordinator`, `MeshAntiFraudGuard`, `MeshAuthorizedHttp`): ограничение одного аккаунта или хоста `authedu.mosreg.ru` больше не блокирует другие аккаунты и `school.mos.ru`.
- Защищён `MeshInAppWebViewDialog`: запрещены `file://`/`content://`, cleartext `http://`, сторонние схемы и всплывающие окна, очищаются WebView cookies и `WebStorage` при старте и закрытии, SSL-ошибки отображают безопасный путь без query-параметров. Добавлен `onRelease` в `SafeEducationalWebViewDialog`.
- Отключено рефлективное Logcat-логирование в release-сборках (`SessionDiagnostics.logcatEnabled = false`, в `SchoolApp.onCreate` включается только при `BuildConfig.DEBUG`).
- Устранены межаккаунтные утечки кешей: добавлены `clearForAccount`/`clearForOwner` в `ClassRatingRepository`, расширена очистка `WorkbookRepository` (включая `draftsDir`), `DigitalAssignmentRepository`, `MeshCdzSessionManager`, `DigitalAssignmentAiAssistant`, `MeshAuthorizedHttp`, `CloudSessionManager` и `CdzClassificationCoordinator` (строгое разделение по `ownerKey`).

### Размер APK, R8 и производительность
- Сужены правила `app/proguard-rules.pro` (убраны избыточные `-keep` для `androidx.credentials.**`, `googleid.**`, `**$$serializer`, `ListenableWorker`, `@EntryPoint`, `RoomDatabase { *; }`, `AppWidgetProvider { *; }`): количество `seeds.txt` снижено на **70%** (`9 165 → 2 748`), размер `classes.dex` (`arm64-v8a`) снижен на **518.7 КБ raw / 143.4 КБ comp**, итоговый APK `arm64-v8a` уменьшен с **9.24 до 9.09 МБ** (`universal`: **15.24 → 15.10 МБ**).
- Удалены устаревший `social_media` из `file_paths.xml`, неиспользуемые импорты в `AiAccountAndSettingsScreens.kt`, дубль предложения в `openai_gpt_6_2_sol.txt`. Строка dev-хоста `dev-api.example.com` полностью исключена из `standardRelease` DEX.
- Добавлен `app/src/main/baseline-prof.txt` (`baseline.prof`: `9 044 → 11 630 Б`), ленивые `dagger.Lazy` зависимости в `SchoolApp` и последовательный запуск восстановления cloud/diary-сессий.

### Энергопотребление, память, сеть и интерфейс
- Устранена предсуществующая ошибка Android Lint `WrongConstant` в `WidgetTypography.kt` (`lintStandardDebug`: **0 ошибок**).
- Виджеты: `android:updatePeriodMillis="0"`, `force = false` на периодических обновлениях и `onConfigurationChanged`, повторное использование `appScope` в `SchoolWidgets`, исправлена инверсия `conserve`/`AllowWhileIdle` и отключён бесконечный 300-секундный цикл `WIDGET_TICK` при выключенном экране.
- Ограничены жизненным циклом (`repeatOnLifecycle(STARTED)`) опрос квоты в `AiQuotaCaption` (с exponential backoff) и таймеры отложенной отправки в `Homework` / `DigitalAssignmentScreen`.
- `StyledWidgetRenderer`: добавлен чистый расчёт `progressHeightDp` (без выделения одноразовых `ARGB_8888` битовых карт при замере) и переиспользование `WHITESPACE_REGEX`.
- `WidgetPreferences`: разбор JSON переведён на `Dispatchers.IO` без двойного декодирования.
- `DigitalAssignmentViewModel`: неограниченный до 64 МБ кеш изображений заменён на байтовый `LruCache` (10 МБ) и устранён race condition перезаписи финального ответа ЦДЗ частичным сохранением.
- `AiChatScreen`: оптимизирован streaming Markdown (разделение готовых абзацев и хвоста вместо O(N²) перепарсинга на каждом токене). `Root`: мемоизирован `liveScheduleInput` и переведён `offset` индикатора на lambda-перегрузку. `Controls`: `drawWithCache` в `FlowCheckmarkToggle`. `HapticEngine`: кеширование IPC-настройки вибрации. `WidgetPreview`: `LifecycleResumeEffect`. `Settings`: `remember` вместо 250 КБ JSON в `rememberSaveable`. `MeshAuthSheet`: генерация QR-кода переведена на `Dispatchers.Default`.

### Синхронизация, Room, модули и бэкенд (`2.9.0-beta`)
- `SchoolRepository`: вынесен `onDataChanged` за пределы SQLite-транзакции, `restoreFromCloud` переведён на diff `write()` (сохраняет связи `study_materials`), защищено сохранение `grades.lessonId` / `study_materials.lessonId` при замене расписания, устранён N+1 запрос в `setHomeworkDone` (`isEntityLinkedForOwner`).
- `MealsRepository`, `OlympiadsRepository`, `ClassRatingRepository`: дедупликация запросов переведена на `SupervisorJob` + 2-аргументный `remove(k, d)`, атомарная запись кешей, исправлено ложное покрытие пропущенных недель в `MealsRepository.ensureOrdersForDate`.
- `SchoolDataProvider`: хост-скоупинг 429/backoff, жёсткие остаточные таймауты в `enrichHomeworksWithAdditionalMaterials`, догрузка `curriculum`/`visits` после ротации токена. `CloudSyncEngine`: dirty-флаг для отложенного resync и owner-скоупинг удалений AI-чатов/сообщений. `CloudBackendClient`: отслеживание всех активных вызовов и защита квоты по `ownerKey`.
- `CyrillicOcrEngine`: `Mutex`, атомарная запись `rus.traineddata` с проверкой размера и ограничение масштаба в `preprocessForOcr`. `AttachmentStore`: `bmp.recycle()` в `finally` и более ранний `inSampleSize`.
- Исправлены: коллизии подстрок в `AutoRequestRouter`, приоритет цифры рядом с названием периода в `extractPeriodOrdinal`, дедупликация разноимённых/уникальных ЦДЗ в `DigitalAssignmentMapper`, частичные наборы ID учителей в `MeshTeachers`, защита сложных типов в `TypedAnswerEditDialog`, подтверждение закрытия до остановки таймера ЦДЗ, `onReset` порядка скрытых одноклассников и уникальный ключ списка в `ClassRatingScreen`.
- Бэкенд (`server/`): `resolved_client_ip()` за Nginx, обязательный `SCHOOLFLOW_TOKEN_SECRET` (>= 32 символов в `schoolflow_server.py` при production), атомарные `AND consumed_at IS NULL` / `AND revoked_at IS NULL`, полный DTO пользователя на `/v1/auth/refresh`, единая квота `FREE = 25`, `recovery_email_verified = 0`, удаление N+1 в `class_rating_service`, защита от смещённых часов клиента в `sync_service`, валидация оценок/весов, прямой запрос `/v1/ai/chats`, JWKS cooldown, rate-limit legacy-маршрутов, `Connection: close` при отклонении oversized payload и устранение двойной нормализации тела Gemini.

[Отчёт 2.9.0 Beta](REPORT-2.9-BETA.md)

## 2.8.1 Alpha — Удаление системы общения, посещаемость и компактный рейтинг

Сборка 92, Standard Edition и Developer Edition (`SERVER_VERSION = 2.8.1-alpha`).

- Полностью удалена система общения (клиент и сервер): раздел «Общение» / «Друзья», чаты, личные сообщения, голосовые/видеозвонки, WebSocket/WebRTC, Firebase Messaging, неиспользуемые разрешения Android (`RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH`, `BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE_MICROPHONE`, `USE_FULL_SCREEN_INTENT`), 9 серверных модулей общения и их маршруты.
- Нижняя навигационная панель переведена на 5 вкладок: **Расписание**, **Оценки**, **Задания**, **Школа**, **Настройки**.
- Добавлена миграция Room `v16 → v17` (`MIGRATION_16_17`), удаляющая таблицы `social_*` при полном сохранении расписания, оценок, заданий, ИИ, синхронизации и данных МЭШ.
- Размер APK уменьшен на 33–52% (например, `arm64-v8a`: **15.41 → 9.24 MB**, `universal`: **32.06 → 15.24 MB**).
- В раздел **«Школа»** добавлена полноширинная карточка **«Посещаемость»** (актуальная дата, равнозначные колонки «Вход» / «Выход», «Плановые пропуски», состояния выходного/каникул/«В школе»/ошибки сети) с переиспользованием существующего кеша без дублирования запросов.
- Под посещаемостью добавлена компактная карточка **«Рейтинг»** (3 позиции: выше, текущий пользователь с подсветкой, ниже; переходы на полный экран «Рейтинг класса»). Карточка еды/буфета/баланса в раздел «Школа» не добавлялась; существующая реализация «Питания» не изменялась.

[Отчёт 2.8.1 Alpha](REPORT-2.8.1-ALPHA.md)

## 2.8 Alpha — School Services & Rebranding Update

Сборка 91, Standard Edition и Developer Edition.

- Полный ребрендинг пользовательского интерфейса: **Skull Flow → SchoolFlow**, **Skull Flow AI → SchoolFlow AI** (без изменения `applicationId`, ключей подписи, серверных идентификаторов и форматов хранимых данных).
- Исправлена сортировка домашних заданий: при отметке чекбокса задание остаётся на исходной позиции, порядок не зависит от статуса выполнения (в основном списке и в поиске).
- Добавлена вкладка **«Школа»** в нижнюю навигационную панель (между «Заданиями» и «Настройками», 6 вкладок с адаптивными подписями и контурной иконкой здания школы).
- Переработан сервис **«Питание»**: подразделы «Главная» (баланс, недельный календарь, карточки «Столовая» и «Буфет») и «Столовая» («Платное меню» и «Льготное меню» строго по явным признакам источника, без подмены типов).
- Реализованы экраны **«Электронные тетради»**: динамический список предметов, список работ по датам с наложенным предпросмотром реальных страниц, полноэкранный просмотр с перелистыванием и масштабированием/панорамированием, изоляция и очистка кеша при выходе/отключении аккаунта.
- **«Олимпиады»** интегрированы в раздел «Школа» с отдельной подробной страницей и очисткой кеша при отключении аккаунта.

[Отчёт 2.8 Alpha](REPORT-2.8-ALPHA.md)

## 2.0.1 Alpha — исправление синхронизации и интерфейса

Сборка 45, Standard Edition и Developer Edition.

- Согласован процесс первого входа, проверки данных в облаке и переноса локального расписания и оценок. Повторный запуск восстанавливает ранее подтверждённую очередь.
- Добавлены ограниченные по времени запросы, проверка курсора, состояния ожидания, выполнения, успеха, ошибки и повторной попытки. Время последней синхронизации обновляется после успешной обработки данных.
- Сервер хранит идентификатор изменения вместе с событием синхронизации, чтобы повторное получение запроса после сбоя не создавало вторую запись.
- Сегментированные переключатели объединены в один компонент с анимированной синей подложкой и тактильным откликом.

[Отчёт и результаты проверок](RELEASE-2.0.1-ALPHA.md)

## 2.0 Beta — голосовые звонки

Сборка 44, Standard Edition и Developer Edition.

### Android

- Из шапки личного чата можно позвонить собеседнику. Запись об исходе вызова появляется в этом же чате и позволяет перезвонить.
- На экране вызова доступны приём, отклонение и завершение звонка, отключение микрофона, громкая связь и выбор аудиоустройства. Таймер начинается после подключения обеих сторон.
- Для входящих вызовов добавлены рингтон, вибрация и системные действия. Активный разговор использует фоновую службу с уведомлением, из которого можно вернуться к звонку или завершить его.
- В настройках приватности появились «Кто может мне звонить» и выбор ретрансляции через TURN. По умолчанию звонки доступны подтверждённым друзьям, а IP скрыт от собеседника.

### Сервер

- Сигналинг WebRTC работает по HTTPS. Ретрансляция через TURN использует временные учётные данные. После завершения сервер удаляет SDP и ICE.
- Миграция 7 добавляет хранение состояний вызова, настройки приватности и доступ к истории через существующий API чатов.
- Для доставки в фоне доступна интеграция с Firebase Cloud Messaging.

Предыдущие обновления описаны в [README](README.md). Параметры окружения и запуск описаны в [документации сервера](server/README.md#голосовые-звонки-20-beta).
