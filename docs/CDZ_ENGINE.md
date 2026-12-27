# Universal CDZ Engine — Technical Documentation (Skull Flow 2.5 Alpha)

> Статус документа: соответствует фактической реализации в `app/src/main/java/app/schoolflow/digital/engine/` и интеграции в `app/src/main/java/app/schoolflow/digital/` и `app/src/main/java/app/schoolflow/ui/` для **Skull Flow `2.5.1-alpha` (`versionCode = 84`)**.

---

## 1. Назначение и архитектурные цели

Universal CDZ Engine заменяет разрозненные ветвления парсинга, проверки типов, обработки ошибок и рендеринга единой модульной подсистемой на Kotlin, работающей поверх защитного слоя сессий **Skull Flow 2.4.8 Alpha** (`app/src/main/java/app/schoolflow/diary/session/`).

Ключевые инварианты:
- **Один движок для всех режимов** («Самостоятельно», «С подсказками ИИ», «Разбор задания ИИ»).
- **Честная классификация материалов**: учебные материалы (`Изучить` на `/cms/materials/{uuid}/launch`) не маскируются под пустые или интерактивные тесты.
- **Ошибки ≠ «нет вопросов»**: сетевые сбои, `HTTP 401/403/429/5xx`, ошибки парсинга и неподдерживаемые форматы никогда не переводятся в `EmptyAssignment`.
- **Полная совместимость с `2.4.8-alpha`**: общий `RequestCoordinator.shared`, запрет `forceRefresh` на `403`, запрет авто-повторов на `429`, единый журнал `SessionDiagnostics` с редакцией секретов и персональных данных.
- **Расширяемость без переписывания ядра**: добавление нового типа вопроса выполняется через `CdzQuestionTypeHandler` + `CdzTypeRegistry` и (при необходимости) `CdzRendererRegistry`.

---

## 2. Состав модулей и схема взаимодействия

Исходный код движка (`app/src/main/java/app/schoolflow/digital/engine/`):

| Файл | Ответственность |
|---|---|
| `CdzModels.kt` | Внутренняя неизменяемая модель (`CdzAssignment`, `CdzQuestion`, `CdzContent`, `CdzMaterialKind`, `CdzFormatSupportLevel`, `CdzQuestionCategory`, `CdzExternalMeta`, `CdzProgress`, `CdzResult`, `CdzSessionState`) и двусторонние адаптеры с legacy-моделями. |
| `CdzDataSource.kt` | `CdzRequestCoordinator`: дедупликация параллельных запросов (`coalesce`), проверка глобального gate (`RequestCoordinator.shared`), экспоненциальный backoff только для `Network` и `HTTP 5xx`. |
| `CdzParser.kt` | Структурированный JSON-парсер `challenge_test_groups` / `challenge_tasks` / `question_elements` с сохранением вложенных таблиц (`content/table`), пробросом `CdzParseResult` (`Success` / `Empty` / `Failure`) и защитой от неизвестных типов. |
| `CdzNormalizer.kt` | Нормализация статусов/URL (`classifyMaterialKind`, `isInformationalStudyMaterial`) и разбор метаданных CMS v5 (`extractCmsMaterialMeta`). |
| `CdzContentClassifier.kt` | Единый классификатор содержимого (`CdzContentClassifier` + `CdzClassificationCoordinator`) с 6 типизированными результатами (`Interactive`, `ViewOnly`, `Mixed`, `Loading`, `Unsupported`, `Error`), глубоким рекурсивным обходом вложенных структур, нормализацией CamelCase-типов CMS v5 (`LessonTemplate`, `FizikonModule`), fingerprint-кэшем (`cls-v2`), объединением параллельных запросов и сохранением подтверждённых `Interactive`/`Mixed` при временных ошибках сети. |
| `CdzTypeRegistry.kt` | Расширяемый реестр обработчиков типов (`CdzQuestionTypeHandler`) для парсинга, проверки интерактивности, валидации, сериализации, десериализации и форматирования результатов. |
| `CdzAnswerValidator.kt` | Фасад валидации: делегирует проверку формата в `CdzTypeRegistry`, а проверку URL, очистку текста для ИИ и сверку с эталоном — в `DigitalAssignmentValidator`. |
| `CdzStateMachine.kt` | Конечная машина состояний (`CdzState`, `CdzEvent`, `CdzStateStore` на `StateFlow`) с защитой по `sessionEpoch`, `assignmentId` и блокировкой повторной отправки (`Validating` / `Completed`). |
| `CdzProgressManager.kt` | Владельчески-изолированное сохранение черновиков ответов, позиции вопроса и `CdzRestoreKey` поверх `DigitalAssignmentRepository`. |
| `CdzSessionManager.kt` | Активация, сворачивание и безопасное закрытие черновика сессии ЦДЗ с синхронизацией `CdzStateStore`. |
| `CdzErrorHandler.kt` | Типизированная таксономия `CdzError` и маппинг исключений `MeshCdz*` / `IOException` в состояния UI и записи диагностики. |
| `CdzRenderer.kt` | Расширяемый реестр Compose-рендереров `CdzRendererRegistry` (поверх AMOLED Minimal Dark `DigitalQuestionRenderer`) и универсальная карточка статусов `CdzStatusCard`. |
| `CdzDiagnostics.kt` | Фасад над централизованным ring-buffer `SessionDiagnostics` (`2.4.8-alpha`) — единая история событий без дублирования буфера и без утечки секретов. |

```mermaid
flowchart TD
    UI["Homework.kt / DigitalAssignmentScreen.kt"] --> VM["DigitalAssignmentViewModel"]
    VM --> SM["CdzSessionManager & CdzStateStore"]
    VM --> PM["CdzProgressManager"]
    VM --> RR["CdzRendererRegistry / CdzStatusCard"]
    VM --> REPO["DigitalAssignmentRepository"]
    REPO --> DS["DefaultDigitalAssignmentDataSource"]
    DS --> COORD["CdzRequestCoordinator"]
    COORD --> RC["RequestCoordinator.shared (2.4.8-alpha)"]
    DS --> API["MeshCdzApiClient"]
    API --> MS["MeshCdzSessionManager (allowGlobalLogout=false)"]
    DS --> NORM["CdzNormalizer"]
    API --> PARSER["CdzParser"]
    PARSER --> REG["CdzTypeRegistry"]
    VAL["CdzAnswerValidator"] --> REG
    ERR["CdzErrorHandler"] --> DIAG["CdzDiagnostics -> SessionDiagnostics"]
    SM --> DIAG
    COORD --> DIAG
    PARSER --> DIAG
```

Интегрированные существующие файлы:
- `DigitalAssignmentMapper.kt`: классификация `Изучить` на CMS-ссылках как `isInformationalMaterial = true`, `OFFICIAL_LINK_ONLY`, `UNSUPPORTED` (кнопка `Открыть материал` вместо ложного `Проверить`).
- `DigitalAssignmentRepository.kt`: защита `mergeWithCached` — устаревший кэш `2.4.x` (`MESH_LIVE + EMPTY`) больше не перезаписывает информационные материалы `2.5-alpha`.
- `DigitalAssignmentDataSource.kt`: `coalesce` + ограниченный retry, fallback на `/cms/api/v5/materials/{uuid}` без маскирования нерешённых ссылок под `EMPTY_MATERIALS`.
- `MeshCdzApiClient.kt`: `403` на `/launch` и `additional_materials` не вызывает `forceRefresh` и не сбрасывает глобальную сессию; поддержан разбор `/cms/api/v5/materials/{uuid}`.
- `MeshCdzParser.kt`: делегирует `parseAttemptTasks`, `mapQuestionType`, `parseQuestionElements` в `CdzParser.default` и `CdzTypeRegistry.default` (сериализация `TableInputHandler`/`GridInputHandler` сохранена без рекурсии).
- `DigitalAssignmentModels.kt`, `DigitalAssignmentValidator.kt`: `isSupportedInteractive()` и `validateAnswerFormat()` делегированы в `CdzTypeRegistry.default`.
- `DigitalAssignmentViewModel.kt`: хранит `cdzState: StateFlow<CdzState>`, пропускает лишнюю сетевую проверку для информационных материалов `Изучить`, пробрасывает события жизненного цикла в `CdzStateStore`.
- `DigitalAssignmentScreen.kt`, `ui/Homework.kt`: делегирование рендеринга в `CdzRendererRegistry` / `CdzStatusCard`, отображение нейтрального бейджа `Материал` и кнопки `Открыть материал` (внутри карточки — `Учебный материал`, главная кнопка `Открыть в Skull Flow`, скрытие `Повторить загрузку`).

---

## 3. Жизненный цикл задания

1. **Загрузка из локальной БД (`loadAssignment`)**: `DigitalAssignmentMapper` строит `DigitalAssignment` и определяет `isInformationalMaterial`. `DigitalAssignmentRepository.mergeWithCached` не позволяет старому кэшу `2.4.x` превратить `Изучить` обратно в `MESH_LIVE`.
2. **Определение сценария (`openAssignment`)**:
   - `DEMO_PRACTICE` → `Ready` / `EmptyAssignment` / `UnsupportedFormat`.
   - `OFFICIAL_LINK_ONLY` + `isInformational` → сразу `InformationalMaterial` (0 сетевых запросов).
   - `MESH_LIVE` или неразрешённый CMS `Пройти` → переход в `Loading` и запуск `refreshLiveMetadataInternal`.
3. **Разрешение метаданных (`loadLiveChallengeMetadata`)**:
   - Выполняется через `CdzRequestCoordinator.coalesce` + `withTransientRetry`.
   - При наличии `/exam/challenge/{id}` запрашивается read-only `/info`, история и (при наличии `last_attempt_id`) результат — **без автоматического старта попытки**.
   - Для `/cms/materials/{uuid}/launch` при необходимости опрашивается `/cms/api/v5/materials/{uuid}` через `CdzNormalizer.extractCmsMaterialMeta`.
   - Ссылки `Fizikon` («Облако знаний») переводятся в `OFFICIAL_LINK_ONLY` с честным пояснением.
4. **Старт/возобновление попытки** — строго по явному действию пользователя (`Начать попытку`). Защищено `startingAttemptGuard`.
5. **Прохождение и черновики** — каждое изменение ответа сохраняется локально через `CdzProgressManager` с привязкой к `(ownerKey, assignmentId, sessionEpoch, attemptId)`. Временная ошибка сети не очищает черновик.
6. **Завершение** — только после явного подтверждения пользователем; повторные нажатия блокируются `Validating` / `Completed` в `CdzStateMachine` и `completingAttemptGuard`. Скрытая автоматическая сдача оцениваемых заданий отсутствует.

---

## 4. Внутренняя модель данных (`CdzModels.kt`)

- `CdzMaterialKind`: `INTERACTIVE_CHALLENGE`, `CMS_INTERACTIVE`, `INFORMATIONAL_MATERIAL`, `EXTERNAL_PLATFORM`, `ATTACHMENT`, `UNKNOWN`.
- `CdzFormatSupportLevel`: `CONFIRMED`, `PARTIAL`, `INFORMATIONAL`, `UNSUPPORTED`.
- `CdzQuestionCategory`: `SINGLE_CHOICE`, `MULTI_CHOICE`, `TEXT_INPUT`, `NUMERIC_INPUT`, `MATCHING`, `ORDERING`, `GROUPS`, `TABLE_INPUT`, `GRID_INPUT`, `INLINE_CHOICE`, `FILL_BLANKS`, `MATH_EXPRESSION`, `COMPOUND`, `INFORMATIONAL`, `UNKNOWN`.
- `CdzContent`: sealed interface — `Text`, `Formula`, `Image`, `Table`, `Audio`, `Video`, `Link`, `Compound`.
- `CdzQuestion`: нормализованный вопрос + `externalMeta: CdzExternalMeta` (изоляция провайдер-специфичных полей `meshTaskId`, `rawAnswerType`, `challengeId`, `materialUuid`).
- `CdzAssignment`: единый контракт задания для всех режимов (`SOLO`, `AI_HINTS`, `AI_FULL_REVIEW`).
- `CdzProgress`, `CdzResult`, `CdzSessionState`: модель локального прогресса, результата и сессии.
- Адаптеры: `toCdzQuestion()`, `toLegacyQuestion()`, `toCdzAssignment()`, `toCdzSessionState()`.

---

## 5. Матрица поддержки форматов (честная фиксация)

> В `CdzTypeRegistry.kt` все интерактивные обработчики намеренно помечены как **`PARTIAL`**, пока живые оцениваемые попытки МЭШ не будут проверены пользователем на реальных заданиях каждого типа.

### 5.1. Уровни материалов МЭШ (наблюдалось в живой read-only сессии)

| Категория материала | Признак | Поведение в 2.5 Alpha | Статус проверки |
|---|---|---|---|
| Учебный материал (`Изучить`, CMS `type=LessonTemplate`) | `status = "Изучить"` / CMS v5 `LessonTemplate` без вопросов (`hasChallenge=false`, `hasSpec=false`) | **`ViewOnly`**: на странице урока — «Посмотреть материал к уроку» / «Посмотреть материалы к уроку», в ДЗ — «Открыть материал», 0 ложных «Пройти ЦДЗ» | **Подтверждено вживую (read-only)** |
| Нативный тест `/exam/challenge/{id}` (метаданные) | `status = "Пройти"`, ссылка `/exam/challenge/{id}` (24 записи в локальной БД) | Чтение метаданных (`/info`, история), экран выбора попытки «Начать попытку» без автостарта; при отсутствии `tasks_count` — `Unsupported(rawType = "challenge_ref")` без преждевременной кнопки «Пройти ЦДЗ» | **Подтверждено вживую (read-only)** |
| Внешний модуль Fizikon («Облако знаний») | `isFizikonUrl(resolvedUrl)` или CMS v5 `type=FizikonModule` | **`Unsupported(rawType = "fizikon")`**: «Открыть оригинал» / «Внешний модуль «Облако знаний»», открытие во встроенном WebView или браузере | **Подтверждено вживую (read-only)** |
| CMS `Пройти` (`/cms/materials/{uuid}/launch`, 28 записей) | `status = "Пройти"`, ссылка CMS | Проверка `/cms/api/v5/materials/{uuid}` → ссылка challenge/spec либо `Учебный материал` / `Формат не поддерживается нативно` | **Частично подтверждено** (точное поле `type` на живом примере «ДЗ 15. Размах числового набора» не зафиксировано; требуется ручное сравнение с официальным МЭШ) |

### 5.2. Реестр типов вопросов (`CdzTypeRegistry.default`)

| Категория (`CdzQuestionCategory`) | Raw-идентификаторы МЭШ | `supportLevel` в коде | Проверка |
|---|---|---|---|
| `SINGLE_CHOICE` | `answer/single` | `PARTIAL` | Юнит + фикстура + Compose UI |
| `MULTI_CHOICE` | `answer/multiple` | `PARTIAL` | Юнит / legacy парсер |
| `NUMERIC_INPUT` | `answer/number` | `PARTIAL` | Юнит + фикстура (с вложенной `content/table`) |
| `MATH_EXPRESSION` | `answer/number/interval` | `PARTIAL` | Legacy парсер |
| `TEXT_INPUT` | `answer/string`, `answer/string/multiple`, `answer/free` | `PARTIAL` | Legacy парсер |
| `MATCHING` | `answer/match` | `PARTIAL` | Legacy парсер |
| `ORDERING` | `answer/order`, `answer/order/multiple` | `PARTIAL` | Legacy парсер |
| `GROUPS` | `answer/groups` | `PARTIAL` | Legacy парсер |
| `TABLE_INPUT` | `answer/table` | `PARTIAL` | Legacy парсер |
| `GRID_INPUT` | `answer/grid` | `PARTIAL` | Legacy парсер |
| `FILL_BLANKS` | `answer/gap/text/input` | `PARTIAL` | Юнит + фикстура (отдельная инструкция) |
| `INLINE_CHOICE` | `answer/inline/choice/single`, `answer/gap/match/text`, `answer/text/line_highlighting/match` | `PARTIAL` | Legacy парсер |
| `INFORMATIONAL` | `content/informational`, `content/info` | `INFORMATIONAL` | Реестр / статус-карточка |
| `COMPOUND` | `answer/compound`, `content/compound` | `UNSUPPORTED` | Корректная деградация (не падает) |
| `UNKNOWN` | любые прочие `answer/*` | `UNSUPPORTED` | Фикстура `answer/future_experimental_widget` (не падает, логируется) |

---

## 6. Конечная машина состояний (`CdzStateMachine.kt`)

13 состояний `CdzState`:
1. `Idle`
2. `Loading`
3. `Ready`
4. `InProgress`
5. `Validating`
6. `Completed`
7. `EmptyAssignment`
8. `InformationalMaterial`
9. `UnsupportedFormat`
10. `NetworkError`
11. `SessionExpired`
12. `ParsingError`
13. `UnexpectedError`

Инварианты редьюсера:
- События со старым `sessionEpoch` или чужим `assignmentId` (кроме `LoadStarted`) игнорируются.
- Повторный `SubmitStarted` в `Validating` или `Completed` отклоняется.
- `SubmitFailed` при наличии вопросов возвращает пользователя в `InProgress`, сохраняя локальный прогресс.
- `LoadFailed` с `preserveInProgress = true` и `error.retryable = true` сохраняет текущее прохождение.
- `Network`, `ServiceUnavailable`, `SessionExpired`, `Parsing`, `Unexpected` **никогда** не переходят в `EmptyAssignment`.

---

## 7. Как добавить новый тип вопроса

1. Реализуйте интерфейс `CdzQuestionTypeHandler` (`id`, `category`, `legacyType`, `rawTypeIds`, `supportLevel`, `parseDetails`, `isSupportedInteractive`, `validate`, `serialize`, `deserialize`, `formatResultSummary`).
2. Добавьте обработчик в `CdzTypeRegistry.default` (или расширьте через неизменяемый `CdzTypeRegistry.default.register(handler)`).
3. Если требуется кастомный Jetpack Compose UI поверх стандартного `DigitalQuestionRenderer`, зарегистрируйте composable в `CdzRendererRegistry.register(category) { ctx -> ... }`.
4. Добавьте обезличенную JSON-фикстуру в `app/src/test/resources/cdz/` и юнит/UI-тесты.

---

## 8. Тестирование

- **JVM-тесты**: `app/src/test/java/app/schoolflow/Release250CdzEngineTest.kt` + фикстура `app/src/test/resources/cdz/attempt_mixed_anonymized.json`.
  - Покрывают: версию `2.5-alpha` / `83`, парсинг смешанной фикстуры (включая вложенную `content/table`, инструкцию `FILL_BLANKS` и неизвестный тип), расширяемость `CdzTypeRegistry`, нормализацию `Изучить` / `Пройти`, инварианты `CdzStateMachine`, `CdzRequestCoordinator` (`coalesce`, retry только `5xx`/`IOException`, стоп на `429` и активном backoff), CMS v5 fallback, делегирование `CdzDiagnostics` → `SessionDiagnostics`, сохранение черновиков `CdzProgressManager` и регрессию устаревшего кэша `2.4.x`.
- **Регрессия безопасности `2.4.8-alpha`**: `app/src/test/java/app/schoolflow/Release248AuthSecurityTest.kt`.
- **Compose UI-тесты**: `app/src/androidTest/java/app/schoolflow/Release250CdzEngineInstrumentedTest.kt` — рендеринг вложенной таблицы, выбор ответа и отображение всех 6 вариантов `CdzStatusCard`.

Запуск:
```powershell
.\gradlew.bat :app:testStandardDebugUnitTest :app:testDeveloperDebugUnitTest --no-daemon
adb shell am instrument -w -e class app.schoolflow.Release250CdzEngineInstrumentedTest app.schoolflow.test/androidx.test.runner.AndroidJUnitRunner
```

---

## 9. Безопасность, изоляция `2.4.8-alpha` и диагностика

- **Нет дублирующего управления сессией**: `MeshCdzSessionManager` работает через `DiaryOAuthManager` / `SessionManager` с `allowGlobalLogout = false`.
- **Нет шторма `403` и `429`**: `CdzError.ServiceUnavailable(429).retryable == false`; `CdzRequestCoordinator` уважает `RequestCoordinator.shared` (`Retry-After`, глобальную паузу при `AccountRestricted`). `MeshCdzApiClient` не делает `forceRefresh` на `403` от `/launch` или `additional_materials`.
- **Обезличенная диагностика**: `CdzDiagnostics` пишет исключительно в `SessionDiagnostics` (ring-buffer 250 записей), редактируя Bearer/Basic/JWT, cookies, заголовки, query-секреты, email, телефоны, UUID и длинные числовые ID.
- **Безопасность ИИ**: очистка текста через `DigitalAssignmentValidator.sanitizeTaskTextForPrompt` перед передачей в backend Skull Flow AI; ключи Gemini не хранятся в APK.
- **Без скрытой сдачи**: запуск и завершение попыток требуют явного действия пользователя.

---

## 10. Известные ограничения

- Живой цикл **запуска, заполнения, отправки и проверки результата** на реальных оцениваемых ЦДЗ МЭШ не выполнялся (запрещено без прямого подтверждения пользователя) — статус **`BLOCKED`**.
- Не все `answer/*` типы МЭШ встречались в реальном аккаунте; в `CdzTypeRegistry` они честно помечены как `PARTIAL` (опираются на legacy-парсеры и контрактную логику).
- `COMPOUND` (`answer/compound`, `content/compound`) и неизвестные будущие типы корректно переводятся в `UNSUPPORTED` с переходом в официальный интерфейс МЭШ.
- Точное значение поля `type` из `/cms/api/v5/materials/{uuid}` для «ДЗ 15. Размах числового набора» в текущем прогоне не логировалось из ветки `materialMetadata` — рекомендуется допроверить на следующем релизе.
- Интегрированный `DiaryAuthLayer.kt` по-прежнему содержит унаследованные MIT-константы регистрации OAuth МЭШ (для обратной совместимости входа); рекомендована миграция на собственный `BuildConfig.MESH_OAUTH_CLIENT_ID`.
