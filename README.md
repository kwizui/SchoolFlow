# SchoolFlow-Auth

Открытый модуль авторизации, управления сессиями и защиты локальных учётных данных Android-приложения **SchoolFlow** (версия-источник: `2.8.1-alpha`, `versionCode = 92`).

## О проекте SchoolFlow

SchoolFlow — это Android-клиент (Android 9–17, API 28–37) для работы со школьным расписанием, оценками, домашними заданиями, виджетами и школьными сервисами (МЭШ, электронные тетради, питание, олимпиады, посещаемость и рейтинг класса).

## Зачем модуль авторизации открыт

Авторизация и хранение токенов — наиболее чувствительная часть школьного приложения. Публикация этого кода позволяет любому пользователю или исследователю безопасности проверить:

- как шифруются и где хранятся токены сессии на устройстве;
- как выполняется вход через Google Credential Manager и OAuth 2.0 PKCE;
- что пароли от МЭШ и «Моей школы» / Госуслуг не запрашиваются нативными формами;
- как работает обновление токенов без гонок и циклических запросов;
- что именно удаляется при выходе из аккаунта, отзыве сессии и удалении профиля;
- что диагностический журнал не сохраняет токены, cookies, почту, телефоны и идентификаторы учащихся.

Данный репозиторий предназначен для аудита исходного кода и не является самостоятельным собираемым APK-проектом всего приложения.

## Что открыто

- `src/main/java/app/schoolflow/auth/`
  - `SecureTokenStore.kt` — шифрование сессии аккаунта SchoolFlow через Android Keystore (`AES/GCM/NoPadding`, 256 бит).
  - `GoogleAuthManager.kt` — вход через официальный Android Credential Manager с SHA-256-хешем одноразового `nonce`.
  - `UsernameValidator.kt` — локальная валидация логина (ASCII, резерв, защита от гомоглифов), пароля и почты восстановления.
  - `BackendAuthConfig.kt` — интерфейсы конфигурации адреса сервера и хранилища несекретных метаданных профиля.
  - `CloudSessionManager.kt` — очищенная от закрытых модулей реализация облачной сессии: Google Sign-In, регистрация/вход, ротация refresh-токена под `Mutex`, управление активными устройствами, смена/сброс пароля, выход и удаление аккаунта.
- `src/main/java/app/schoolflow/diary/`
  - `OAuthContracts.kt` — контракты токенов, провайдеров, PKCE (RFC 7636 S256) и безопасный JSON-сериализатор cookie jar (`CookieJarJson`).
  - `SecureDiaryTokenStore.kt` — двухслотовое атомарное хранилище токенов дневника (`AtomicDualSlotTokenEngine` + Android Keystore `AES/GCM/NoPadding`) и одноразового CSRF-рукопожатия.
  - `DiaryCustomTabsLauncher.kt` — открытие официальной страницы авторизации в Chrome Custom Tabs с переключением на системный браузер.
  - `DiaryOAuthRedirectActivity.kt` — прозрачный перехватчик OAuth redirect URI (`schoolflow://oauth/...`, `dnevnik-mes://oauth2redirect`, `diary-po://oauth2redirect`).
  - `DiaryOAuthManager.kt` — единый менеджер OAuth 2.0 PKCE-потока и дедупликации callback.
- `src/main/java/app/schoolflow/diary/session/`
  - `AuthenticationErrorHandler.kt` — 10-категорийная классификация ошибок HTTP/провайдеров и разбор `Retry-After`.
  - `AuthenticationRepository.kt` — граница доступа к хранилищу и координатору запросов.
  - `RequestCoordinator.kt` — ограничение параллельных запросов на хост, коалесцирование дублей и учёт backoff / ограничений.
  - `SecureTokenStorage.kt` — фасад над хранилищем с очисткой refresh-токенов и refresh-cookies при терминальном отзыве.
  - `SessionDiagnostics.kt` — кольцевой буфер диагностики с автоматическим редактированием секретов и ПДн.
  - `SessionManager.kt` — единая точка управления жизненным циклом сессии.
  - `SessionStateMachine.kt` — типизированная машина из 13 состояний сессии с изоляцией подсервисов.
  - `SessionValidator.kt` — read-only инспекция здоровья JWT и срока жизни.
  - `TokenRefreshCoordinator.kt` — single-flight обновление токенов с защитой от циклов 401 и гонок.
- `src/main/res/xml/data_extraction_rules.xml` — запрет облачного резервного копирования и переноса данных приложения между устройствами.
- `src/test/java/app/schoolflow/auth/AuthSecurityTests.kt` — модульные тесты безопасности.
- `gradle/libs.versions.toml` и `pom.xml` — перечень зависимостей модуля для проверки уязвимостей через OSV-Scanner.
- `.github/workflows/security-scan.yml` — workflow с Gitleaks, TruffleHog, Semgrep и OSV-Scanner.

## Что остаётся закрытым

В этот репозиторий намеренно не включены:

- клиентские адреса серверов SchoolFlow (production/development) и серверный код;
- реализация UI-экранов, расписания, оценок, домашних заданий, питания, электронных тетрадей, олимпиад, виджетов и ИИ-клиентов;
- код синхронизации и слияния данных дневника (`DiarySyncCoordinator`, API-клиенты подсистем);
- реализации подсистем с параметрами динамической регистрации клиентов сторонних приложений, обновлением сессии по cookie/HTML и QR-входом (`MeshOAuthAuthenticator`, `MeshCookieRefresh`, `MeshAntiFraudGuard`, `MeshQrLogin`);
- `MySchoolOAuthAuthenticator` (не содержит встроенных секретов; исключён для сохранения минимального объёма аудируемого ядра);
- модули тарифов, подписок и биллинга;
- файлы подписи APK, локальные конфигурации и дампы баз данных.

## Документация

- [ARCHITECTURE.md](ARCHITECTURE.md) — архитектура модуля, жизненный цикл сессии и диаграммы Mermaid.
- [SECURITY.md](SECURITY.md) — шифрование, Android Keystore, модель угроз, ограничения и порядок сообщения об уязвимостях.
- [PRIVACY.md](PRIVACY.md) — фактические потоки данных, локальное хранение, сроки и способы удаления.
- [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) — сторонние компоненты и лицензионные уведомления.

## Лицензия

Код, опубликованный в этом репозитории, распространяется под лицензией [MIT](LICENSE).
