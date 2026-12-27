# Политика конфиденциальности (PRIVACY.md)

Документ составлен строго на основании фактического кода **SchoolFlow `2.8.1-alpha`** без дополнительных гарантий, не подтверждённых реализацией.

## 1. Какие данные обрабатывает приложение

### Аккаунт SchoolFlow (`app.schoolflow.auth`)
- **Вход через Google:** Google ID token (через Android Credential Manager), одноразовый серверный `nonce`, отображаемое имя, email и URL аватара Google.
- **Регистрация / вход по паролю SchoolFlow:** `@username` (или логин/email), пароль (передаётся только на сервер SchoolFlow; локально не сохраняется), отображаемое имя, необязательное описание (`bio`), необязательная почта восстановления (`recoveryEmail`) и часовой пояс (`timezoneId`).
- **Метаданные устройства (`buildDeviceJson()`):** сгенерированный приложением случайный `deviceId` (`sf-android-<UUID>`), производитель и модель (`Build.MANUFACTURER`, `Build.MODEL`), платформа (`android`), версия ОС (`Build.VERSION.RELEASE`), версия приложения (`BuildConfig.VERSION_NAME`).
- **Ответ сервера:** `accessToken`, `refreshToken`, сроки их действия, `sessionId`, `sessionFamilyId`, `userId`, `googleSub`, профиль аккаунта и список активных устройств.

### Электронный дневник (`app.schoolflow.diary`)
- **OAuth-рукопожатие:** `code`, `state`, `codeVerifier`, `redirectUri`, признак колледжа (`isCollege`).
- **Токены и профиль:** `accessToken`, `refreshToken`, `meshRefreshToken`, `mosAccessToken`, `mosRefreshToken`, `externalUserId`, `profileId`, `roleId`, `oauthClientId`, `oauthClientSecret`, необязательный `authCookiesJson` и `tokenVersion`.
- **Пароли от МЭШ / «Моей школы» / Госуслуг** в формах авторизации не запрашиваются и локально не сохраняются.

## 2. Локальное хранение

- **`schoolflow_secure_session_v1`** (`SecureTokenStore`, `AES-256-GCM` в Android Keystore): сериализованный `StoredSessionTokens` (`enc_session_blob`) и несекретный случайный `deviceId`.
- **`schoolflow_diary_tokens_v1`** (`SecureDiaryTokenStore`, `AES-256-GCM` в Android Keystore): основной и резервный слоты токенов по каждому `accountId` (`tok_<accountId>`, `tok_bak_<accountId>`), временное `pending_oauth_handshake` и зашифрованные учётные данные OAuth-клиента.
- **Метаданные профиля** (`SessionMetadataStore`): несекретные поля аккаунта (`userId`, `username`, `email`, `displayName`, `bio` и т. п.). Сырой токен туда не записывается.
- **Диагностический буфер в памяти** (`SessionDiagnostics`): до 250 отредактированных событий только в ОЗУ процесса. На диск не пишется; в debug-сборках дублируется в `Logcat` (в release `Log.d` вырезается R8).
- **Резервные копии ОС:** запрещены (`allowBackup="false"`, `data_extraction_rules.xml` исключает `root`, `database`, `file`, `sharedpref` из cloud backup и device transfer).

### Хранятся ли логины, пароли, cookies и токены?
- **Пароли:** локально **не хранятся** (используются только в теле HTTPS-запроса при регистрации, входе или смене/сбросе пароля).
- **Логин / email аккаунта SchoolFlow:** да, хранятся как метаданные профиля через `SessionMetadataStore`.
- **Токены доступа и обновления:** да, хранятся локально в зашифрованном виде (`AES/GCM/NoPadding`, Android Keystore).
- **Cookies:** поле `authCookiesJson` может содержать JSON-словарь cookies сессии дневника, зашифрованный внутри `SecureDiaryTokenStore`. При подтверждённом отзыве сессии ключи `aupd_token`, `Ltpatoken2`, `session-cookie`, `Session-Id-External`, `Session-Eom-Profile` удаляются.

## 3. Куда передаются данные

- **Сервер SchoolFlow** (`BackendAuthConfig.baseUrl()`): запросы `/v1/auth/*` (вход, регистрация, обновление токенов, список и отзыв сессий, смена/сброс пароля, выход), `/v1/account/*` (профиль, привязка Google, удаление аккаунта), синхронизация и SchoolFlow AI.
- **Google Identity / Credential Manager:** при нажатии пользователем кнопки входа или привязки Google.
- **Официальные серверы электронного дневника** (`login.mos.ru`, `school.mos.ru`, при настройке клиента — `authedu.mosreg.ru`): при входе через браузер / Chrome Custom Tabs, обмене кода авторизации, обновлении токенов и получении данных дневника.

## 4. Аналитика и реклама

По состоянию `gradle/libs.versions.toml` версии `2.8.1-alpha` приложение **не содержит** сторонних рекламных SDK и SDK поведенческой аналитики (Firebase Analytics, AppsFlyer, Amplitude, AdMob, AppMetrica). В `2.8.1-alpha` также удалены Firebase Messaging, WebRTC, чаты, друзья и голосовые/видеозвонки.

## 5. Назначение обработки данных

- Аутентификация пользователя и поддержание сессии без повторного ввода учётных данных.
- Обновление истёкших токенов доступа и защита от одновременных повторных запросов.
- Управление списком активных устройств и отзыв сессий.
- Изоляция кешированных данных разных аккаунтов на одном устройстве.
- Регистрация диагностических кодов сбоев без сохранения секретов.

## 6. Сроки хранения

- Локальные токены и метаданные хранятся на устройстве до явного выхода, удаления аккаунта, очистки данных приложения в Android или удаления самого приложения.
- Ожидающее OAuth-рукопожатие хранится не более 15 минут (или до первой попытки `consumePendingHandshake`).
- События `SessionDiagnostics` хранятся только в оперативной памяти процесса (до 250 записей) и теряются при завершении процесса.
- Сроки хранения на стороне сервера SchoolFlow и сторонних провайдеров (Google, mos.ru) определяются их серверными политиками.

## 7. Удаление данных

- **Выход из аккаунта SchoolFlow:** `CloudSessionManager.signOut(allDevices)` вызывает `POST /v1/auth/logout`, очищает `SecureTokenStore`, сбрасывает профиль, вызывает `SessionMetadataStore.clearProfileMetadata()` и `GoogleAuthManager.clearCredentialState()`.
- **Полное удаление аккаунта SchoolFlow:** `CloudSessionManager.deleteAccount()` отправляет `DELETE /v1/account`, после чего очищает локальную сессию и состояние Credential Manager.
- **Отзыв отдельного устройства:** `CloudSessionManager.revokeSession(sessionId)` (`DELETE /v1/auth/sessions/{id}`).
- **Отключение дневника:** `DiarySyncCoordinator.deleteImportedPersonalData(accountId, removeAccount)` удаляет импортированные оценки, ДЗ, уроки, замены, периоды, каникулы, посещаемость, итоговые оценки и учебные материалы; `SecureDiaryTokenStore.removeTokens(accountId)` / `clearAll()` удаляет токены; репозитории питания (`MealsRepository.clearForAccount`), олимпиад (`OlympiadsRepository.clearForAccount`) и электронных тетрадей (`WorkbookRepository.clearForAccount`) очищают соответствующие кеши и скачанные вложения.
- **Полное удаление на устройстве:** системная кнопка Android «Очистить хранилище» или удаление приложения.
