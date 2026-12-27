# Архитектура SchoolFlow

## Общее устройство приложения

SchoolFlow построен как единый Android-клиент на Kotlin, Jetpack Compose, Hilt, Room (`v17`), DataStore, Kotlin Coroutines / `StateFlow` и WorkManager в дизайн-системе **AMOLED Minimal Dark** (`#000000`):

- 5 разделов нижней навигации: Расписание, Оценки, Задания, Школа (Олимпиады, Питание, Электронные тетради, Посещаемость, Рейтинг класса) и Настройки.
- Локальная база Room `v17` хранит пользовательские и синхронизированные школьные данные без сырых OAuth-токенов; при обновлении `v16 → v17` удаляются устаревшие таблицы `social_*`.
- Серверная часть обслуживает аккаунт SchoolFlow, синхронизацию и запросы к ИИ; секретные ключи провайдеров не включаются в APK.

## Подсистема авторизации и сессий

Подсистема разделена на два независимых контура:

1. **Контур аккаунта SchoolFlow** (`app.schoolflow.auth`) — Google Credential Manager и логин/пароль SchoolFlow, обмен с сервером и шифрованное хранение токенов в `SecureTokenStore`.
2. **Контур электронного дневника** (`app.schoolflow.diary` и `app.schoolflow.diary.session`) — OAuth 2.0 PKCE, двухслотовое хранилище токенов в `SecureDiaryTokenStore`, машина из 13 состояний, single-flight обновление токенов и координатор запросов.

Контур дневника не смешивает свои токены с сессией аккаунта SchoolFlow и не записывает сырые токены в SQLite/Room или DataStore.

## Компонентная схема

```mermaid
flowchart LR
    UI["UI SchoolFlow"] --> CSM["CloudSessionManager"]
    UI --> DOM["DiaryOAuthManager"]

    CSM --> GAM["GoogleAuthManager"]
    CSM --> UV["UsernameValidator"]
    CSM --> STS["SecureTokenStore"]
    CSM --> CFG["BackendAuthConfig"]
    CSM --> META["SessionMetadataStore"]
    STS --> KS1["Android Keystore (AES-256-GCM)"]

    DOM --> CT["DiaryCustomTabsLauncher"]
    RED["DiaryOAuthRedirectActivity"] --> DOM
    DOM --> SM["SessionManager"]
    SM --> AR["AuthenticationRepository"]
    SM --> TRC["TokenRefreshCoordinator"]
    SM --> SSM["SessionStateMachine"]
    SM --> RC["RequestCoordinator"]
    AR --> FTS["SecureTokenStorage"]
    FTS --> SDTS["SecureDiaryTokenStore"]
    SDTS --> DUAL["AtomicDualSlotTokenEngine"]
    DUAL --> KS2["Android Keystore (AES-256-GCM)"]
    TRC --> AEH["AuthenticationErrorHandler"]
    TRC --> SV["SessionValidator"]
    TRC --> SD["SessionDiagnostics"]
```

## Поток OAuth 2.0 PKCE и защиты от CSRF

```mermaid
sequenceDiagram
    participant App as SchoolFlow
    participant Store as SecureDiaryTokenStore
    participant Browser as Chrome Custom Tabs
    participant IdP as Официальный IdP
    participant Redir as DiaryOAuthRedirectActivity
    participant Mgr as DiaryOAuthManager

    App->>Store: savePendingHandshake(state, codeVerifier, redirectUri)
    Store-->>App: Зашифровано AES-256-GCM
    App->>Browser: openOfficialPage(authorizeUrl + S256 challenge + state)
    Browser->>IdP: Ввод учётных данных пользователем на странице IdP
    IdP-->>Redir: redirect URI (code, state)
    Redir->>Mgr: forwardRedirect(Intent)
    Mgr->>Mgr: callbackMutex + дедупликация (state, hash(code))
    Mgr->>Store: consumePendingHandshake(state) (TTL 15 мин, одноразовое)
    Store-->>Mgr: PendingOAuthHandshake или null
    Mgr->>IdP: exchangeAuthorizationCode(code, codeVerifier)
    IdP-->>Mgr: Токены сессии
    Mgr->>Store: saveTokensAtomic(accountId, tokens, tokenVersion)
```

## Жизненный цикл сессии дневника (`SessionStateMachine`)

Модель включает 13 типизированных состояний. Временные сбои (нет сети, HTTP `5xx`, `429`, ограничение аккаунта, ошибка Keystore) не очищают сохранённые токены и не приводят к принудительному выходу. Ошибки подсервисов (например, HTTP `403` при доступе к отдельному материалу) изолированы флагом `isSubServiceScoped` и не переводят основную сессию в `SessionExpired` или `SessionRevoked`.

```mermaid
stateDiagram-v2
    [*] --> Initializing
    Initializing --> Authenticated: Токены найдены и валидны
    Initializing --> Unauthenticated: Нет сессии
    Unauthenticated --> Authenticating: Начат вход
    Authenticating --> Authenticated: Успешный обмен кода
    Authenticating --> Unauthenticated: Отмена / ошибка (если не было снимка)
    Authenticated --> Refreshing: Токен истекает / 401
    Refreshing --> Authenticated: Успешная ротация токена
    Refreshing --> NetworkError: Нет сети / таймаут
    Refreshing --> TemporarilyUnavailable: HTTP 5xx / прочая временная ошибка
    Refreshing --> RateLimited: HTTP 429 + Retry-After
    Refreshing --> AccountRestricted: Маркер ограничения / E1110
    Refreshing --> SecureStorageError: Ошибка чтения/записи Keystore
    Refreshing --> SessionExpired: Истёк refresh-токен
    Refreshing --> SessionRevoked: Подтверждённый отзыв сессии
    NetworkError --> Refreshing: Повторная попытка
    TemporarilyUnavailable --> Refreshing: Повторная попытка
    RateLimited --> Refreshing: После Retry-After
    AccountRestricted --> Refreshing: После срока ограничения
    SecureStorageError --> Refreshing: Повторное обращение
    SessionExpired --> Authenticating: Повторный вход
    SessionRevoked --> Authenticating: Повторный вход
    Authenticated --> Unauthenticated: Явный выход (SignedOut)
```

## Хранение и атомарное обновление токенов

### 1. Сессия аккаунта SchoolFlow (`SecureTokenStore`)
- `SharedPreferences` с именем `schoolflow_secure_session_v1` и режимом `Context.MODE_PRIVATE`.
- Мастер-ключ `schoolflow_session_master_v1` в `AndroidKeyStore`, алгоритм `AES/GCM/NoPadding`, 256 бит, длина тега аутентификации 128 бит.
- На каждую операцию шифрования генерируется новый IV; формат записи: `[1 байт: длина IV] + [IV] + [ciphertext+tag]` в Base64 без переносов.
- Запись выполняется синхронно (`commit()`), а не через `apply()`.
- `CloudSessionManager.validAccessToken` использует `refreshMutex` и запас 90 секунд до `accessTokenExpiresAtMs`; при HTTP `401` повторно проверяет, не заменил ли токен другой поток.

### 2. Токены электронного дневника (`SecureDiaryTokenStore` + `AtomicDualSlotTokenEngine`)
- Отдельные `SharedPreferences` `schoolflow_diary_tokens_v1` (`MODE_PRIVATE`) и отдельный ключ `schoolflow_diary_master_v1` (`AES/GCM/NoPadding`, 256 бит).
- Каждая запись аккаунта хранится в двух слотах: `tok_<accountId>` (основной) и `tok_bak_<accountId>` (резервный).
- Протокол `saveAtomic`:
  1. Если текущий основной слот валиден и не совпадает с резервным — копирует его в резервный (`commit()`).
  2. Записывает новый зашифрованный блок с увеличенным `tokenVersion` в основной слот (`commit()`).
  3. Дублирует новый блок в резервный слот (`commit()`, best effort).
- При повреждении одного слота автоматически восстанавливается из второго. Если повреждены оба — возвращает `DiaryTokenLoadResult.StorageError`, а не `Missing`, чтобы не спровоцировать ложный выход.
- `TokenRefreshCoordinator` держит отдельный `Mutex` на каждый `accountId`, проверяет `tokenVersion` после захвата блокировки (защита от перезаписи более свежим логином), учитывает `Retry-After` и ограничивает цикл повторных `401` в окне 60 секунд.
- При подтверждённом отзыве (`SESSION_REVOKED` / `REFRESH_TOKEN_EXPIRED` при `allowGlobalLogout = true`) метод `SecureTokenStorage.revokeRefreshCredentials` удаляет `refreshToken`, `meshRefreshToken`, `mosRefreshToken` и refresh-ключи из `authCookiesJson` (`aupd_token`, `Ltpatoken2`, `session-cookie`, `Session-Id-External`, `Session-Eom-Profile`).

## Координация нагрузки (`RequestCoordinator`)

- Ограничение параллельных запросов на один хост через `Semaphore` (по умолчанию 4).
- Коалесцирование одновременно выполняемых идентичных запросов (`CompletableDeferred`).
- Единый учёт `Retry-After` (целые секунды и HTTP-date RFC 1123, ограничение от 30 до 3600 с) и ограничений аккаунта.

## Очистка пользовательских данных

- **Аккаунт SchoolFlow:** `CloudSessionManager.signOut(allDevices)` отправляет `POST /v1/auth/logout`, очищает `SecureTokenStore`, обнуляет профиль в памяти и очищает метаданные через `SessionMetadataStore` и `GoogleAuthManager.clearCredentialState`. `deleteAccount()` дополнительно отправляет `DELETE /v1/account`.
- **Электронный дневник:** `DiarySyncCoordinator.deleteImportedPersonalData(accountId, removeAccount)` удаляет связанные импортированные оценки, ДЗ, уроки, замены, периоды, каникулы, посещаемость, итоговые оценки и учебные материалы для указанного `accountId`, не затрагивая ручные записи пользователя.
- **Сервисы раздела «Школа»:** репозитории `MealsRepository.clearForAccount` / `clearForOwner`, `OlympiadsRepository.clearForAccount` / `clearForOwner` и `WorkbookRepository.clearForAccount` удаляют изолированные по `ownerKey|accountId` кеши и скачанные вложения электронных тетрадей с диска.
