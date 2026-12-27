# Безопасность (SECURITY.md)

Настоящий документ описывает фактически реализованные механизмы защиты, модель угроз и известные ограничения модуля авторизации SchoolFlow по состоянию на версию `2.8.1-alpha`.

## Механизмы защиты данных

### 1. Шифрование локальных токенов и Android Keystore
- Используется системный `AndroidKeyStore` без сторонних обёрток и устаревшего `EncryptedSharedPreferences`.
- Симметричный алгоритм: `AES/GCM/NoPadding`, длина ключа 256 бит, длина аутентификационного тега GCM 128 бит.
- Используются два раздельных ключа:
  - `schoolflow_session_master_v1` — для `SecureTokenStore` (`schoolflow_secure_session_v1`);
  - `schoolflow_diary_master_v1` — для `SecureDiaryTokenStore` (`schoolflow_diary_tokens_v1`).
- Для каждого вызова шифрования `Cipher.init(ENCRYPT_MODE, key)` генерирует новый IV; длина IV проверяется при расшифровке (`12..16` байт).
- Оба файла `SharedPreferences` создаются с флагом `Context.MODE_PRIVATE` и сохраняются синхронно через `commit()`.
- Токены не записываются в базу Room и не помещаются в открытый DataStore.

### 2. Резервное копирование и перенос между устройствами
- В `AndroidManifest.xml` основного приложения установлено `android:allowBackup="false"`.
- Файл `src/main/res/xml/data_extraction_rules.xml` исключает домены `root`, `database`, `file` и `sharedpref` как из `cloud-backup`, так и из `device-transfer`.

### 3. Защита OAuth 2.0 и входа через Google
- Вход в Google выполняется через официальный `androidx.credentials` Credential Manager с привязкой к серверному `nonce` (в `GetGoogleIdOption` передаётся SHA-256 hex от `serverNonce`).
- OAuth 2.0 для дневника использует PKCE `S256` (`PkceGenerator` на `java.security.SecureRandom`, длина verifier 43–128 символов) и `state` (`UUID.randomUUID()`).
- Ожидающее рукопожатие хранится в зашифрованном виде, ограничено временем жизни 15 минут и удаляется после первой попытки проверки (`consumePendingHandshake`).
- Повторно доставленные callback с той же парой `(state, hash(code))` игнорируются в окне 5 минут под `callbackMutex`.
- Пароли от МЭШ, «Моей школы» и Госуслуг не вводятся в нативные формы приложения.

### 4. Сетевая безопасность и валидация ввода
- В `2.8.1-alpha` удалены зависимости WebRTC и Firebase Messaging, а также разрешения микрофона, аудио, звонков и Bluetooth (`RECORD_AUDIO`, `MODIFY_AUDIO_SETTINGS`, `BLUETOOTH`, `BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE_MICROPHONE`, `USE_FULL_SCREEN_INTENT`).
- `CloudSessionManager.baseUrl()` допускает `http://` только если явно включён флаг `allowInsecureHttpInDev`; в production (`standard` flavor основного приложения) при HTTPS-адресе выставляется `usesCleartextTraffic=false`.
- `UsernameValidator` ограничивает логины ASCII-символами `[a-z][a-z0-9_.]{2,23}`, блокирует зарезервированные имена и простые гомоглифы/leetspeak-варианты (`0→o`, `1/l→i`, `3→e`, `4→a`, `5→s`, `7→t`, `8→b`, `rn→m`, `vv→w`). Окончательная проверка всегда остаётся на сервере.
- В релизных сборках основного приложения R8/ProGuard включён (`isMinifyEnabled = true`, `isShrinkResources = true`), вызовы `android.util.Log.v/d/i` вырезаются; ключи `GEMINI_API_KEY_*`, `MESH_OAUTH_CLIENT_SECRET`, `MYSCHOOL_OAUTH_CLIENT_SECRET` в `release` принудительно выставляются в пустые строки.

### 5. Защита логов (`SessionDiagnostics`)
- Буфер ограничен 250 событиями в памяти.
- Перед сохранением и выводом строка проходит редактирование: удаляются значения `Bearer`, `Basic`, JWT, заголовков `authorization`/`cookie`/`set-cookie`/`x-auth-token`, чувствительных query-параметров (`access_token`, `refresh_token`, `aupd_token`, `ltpatoken2`, `password`, `code`, `state`, `context`, `registration`, `ticket`, `sig`, и др.), email-адресов, телефонных номеров, UUID и длинных числовых ID в путях.
- Для корреляции аккаунта используется усечённый SHA-256 тег длиной 4 байта (8 hex-символов).

## Модель угроз

### Рассматриваемые угрозы
- Утечка файлов приложения через облачный бэкап Android или перенос устройства — снижено за счёт `allowBackup="false"` и `data_extraction_rules.xml`.
- Случайная утечка токенов и ПДн в диагностические логи — снижено за счёт `SessionDiagnostics.redact()` и удаления `Log.v/d/i` в release.
- CSRF и перехват повторного OAuth callback — снижено за счёт PKCE `S256`, одноразового зашифрованного `state` с TTL 15 минут и дедупликации.
- Повреждение файла настроек при аварийном завершении процесса во время записи токена — снижено за счёт двухслотового `AtomicDualSlotTokenEngine`.
- Гонки и перезапись свежего токена устаревшим — снижено за счёт `Mutex` и монотонного `tokenVersion`.
- Чрезмерный трафик и каскадные повторные выходы при временных сбоях — снижено за счёт `RequestCoordinator`, `SessionStateMachine` и 60-секундной защиты от циклов `401`.

### Вне рамок защиты модуля
- Физическое устройство с root-доступом, модифицированной ОС или подключённым отладчиком.
- Вредоносные приложения с правами специальных возможностей или системного администратора.
- Компрометация серверной инфраструктуры SchoolFlow или стороннего провайдера (Google, mos.ru).
- Выбранные пользователем слабые пароли вне проверяемых эвристик.

## Известные ограничения безопасности

1. **Нет привязки ключей к биометрии или блокировке экрана**: в `KeyGenParameterSpec` не вызывается `setUserAuthenticationRequired(true)`. Это позволяет фоновой синхронизации и виджетам работать после разблокировки, но снижает защиту при доступе к разблокированному устройству.
2. **Нет явного запроса StrongBox**: ключи создаются в стандартном Android Keystore (TEE или программный Keystore на старых устройствах) без `setIsStrongBoxBacked(true)`.
3. **Шифротекст хранится в обычном `SharedPreferences`**: сами токены зашифрованы AES-256-GCM, однако имена ключей (например, `tok_<accountId>`, `tok_bak_<accountId>`) и метаданные структуры файла видны при root-доступе.
4. **Нет certificate pinning и Play Integrity / root-аттестации**: доверие опирается на системное хранилище сертификатов Android.
5. **Отсутствует явная проверка схемы `https://` в `DiaryCustomTabsLauncher.openOfficialPage`**: метод доверяет URL, сформированному вызывающим кодом провайдера; дополнительная валидация схемы в самом лаунчере пока не добавлена.
6. **Подпись alpha-сборок основного приложения**: в текущем `app/build.gradle.kts` тип сборки `release` использует `signingConfigs.getByName("debug")` (`debug.keystore`). Для публичного распространения вне тестового канала требуется отдельный защищённый release keystore.
7. **HTTP в debug-сборках**: `buildTypes.debug` включает `usesCleartextTraffic=true` для локальной отладки; `standard` release при HTTPS-адресе отключает cleartext-трафик.
8. **Custom-scheme redirect URI**: `DiaryOAuthRedirectActivity` принимает схемы `schoolflow://oauth`, `dnevnik-mes://oauth2redirect` и `diary-po://oauth2redirect`. В отличие от Verified App Links (`https://`), custom scheme теоретически могут перехватываться другим приложением на том же устройстве; риск смягчается PKCE `S256` и одноразовым `state`.
9. **Независимая логика в закрытом коде**: закрытая часть приложения содержит отдельные механизмы (включая ранее исключённый код работы с `cookie` и динамической регистрацией клиентов МЭШ), не покрытые публичным аудитом этого репозитория.
10. **Неполнота `SessionDiagnostics.redact()`**: регулярные выражения закрывают распространённые форматы секретов и ПДн, но не могут гарантировать 100% распознавание произвольных неструктурированных строк; в release-сборках `Log.d` дополнительно вырезается R8.

## Ответственное сообщение об уязвимостях

Если вы обнаружили уязвимость в опубликованном коде:

- не публикуйте эксплойт, токены, cookies или данные пользователей в публичных issues;
- откройте приватный отчёт через вкладку **Security → Report a vulnerability** в репозитории GitHub (после включения Private Vulnerability Reporting владельцем репозитория);
- укажите затронутый файл, строки, условия воспроизведения и потенциальное влияние.
