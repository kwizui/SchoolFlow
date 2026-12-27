# Сервер Skull Flow 2.0.1 Alpha

Безопасный серверный прокси для **School Flow AI 1.0**, аккаунтов, подписок, суточных квот Free (100 запросов/сутки), лицензий **Lifetime Tester Unlimited** и **Developer Key**, защиты бюджета и трёх конфигурируемых API-ключей.

## Облачная синхронизация 2.0.1 Alpha

Сделайте резервную копию существующей базы и обновите сервер с прежними путями к SQLite или PostgreSQL и прежним секретом подписи сессий. При запуске миграция 8 добавляет поле `mutation_id` и индекс к существующему журналу `sync_changes`. Настройки окружения для синхронизации остаются прежними.

На `POST /v1/sync/push` клиент 2.0.1 передаёт отдельный `mutationId` для каждой записи локальной очереди. Сервер распознаёт повтор по аккаунту, устройству и идентификатору, возвращает номер уже принятого изменения в `skipped`. Клиенты 2.0 продолжают вызывать прежние маршруты и могут отправлять записи без этого поля. Обновите сервер перед проверкой повтора после потери подтверждения.

На `GET /v1/sync/pull` курсор `nextSeq` указывает на последнюю переданную запись. Граница чтения фиксируется до запроса страницы. В PostgreSQL изменения одного аккаунта записываются с блокировкой строки владельца, чтобы порядок фиксации соответствовал порядку курсора.

```bash
python3 -B -m unittest discover -s server -p test_v201_sync.py
```

## Голосовые звонки 2.0 Beta

Сервер принимает сигналинг по HTTPS на `/v1/calls`. Событие `CALL_CHANGED` в существующем WSS сообщает клиенту только идентификатор вызова. Детали сессии, SDP, ICE и временные данные TURN доступны через авторизованный API. Сервер закрепляет вызов за сессией вызывающего устройства и первым принявшим устройством получателя. В PostgreSQL/SQLite миграция 7 добавила таблицы вызовов и новые поля приватности. История сохраняется системными записями `CALL` в существующем личном чате. Данные сигналинга удаляются при завершении, строки завершённых сессий — через сутки. Аудио сервер приложения не принимает и не сохраняет.

### HTTPS и TURN

1. Сделайте резервную копию существующей базы. Оставьте прежние параметры подключения, хранилище медиа и секрет подписи сессий. Обновите сервер и запустите его с прослушиванием `SCHOOLFLOW_HOST=127.0.0.1` рядом с Nginx.
2. Выпустите сертификат для домена API и настройте [шаблон Nginx](deploy/nginx-schoolflow-https.conf). Замените домен, пути сертификатов и порт upstream для нужной редакции. Выставьте `SCHOOLFLOW_CALL_TRUST_LOCAL_TLS_PROXY=true` только после настройки HTTPS на том же хосте. Закройте порт приложения для прямого доступа извне. Для контейнера с этим шаблоном на Linux используйте сеть хоста и привязку приложения к loopback.
3. Поднимите coturn с `fingerprint`, `use-auth-secret`, `static-auth-secret=<тот же секрет>` и `realm=<домен TURN>`. Сгенерируйте секрет через `openssl rand -hex 32`. Настройте TLS-сертификат и ключ для `turns:`, внешний IP, если TURN работает за NAT, и диапазон UDP-портов `min-port` / `max-port`. Откройте UDP/TCP 3478, TCP 5349 при использовании TURN TLS и выделенный диапазон UDP-портов ретрансляции. Закройте административный интерфейс coturn и ограничьте доступ TURN к частным адресам сети развёртывания. [Параметры coturn](https://github.com/coturn/coturn/blob/master/examples/etc/turnserver.conf)
4. Укажите адрес API в Developer Edition. Для Standard задайте `SCHOOLFLOW_STANDARD_SERVER_URL=https://ваш-домен` в окружении Gradle или `local_ai_keys.properties`, затем пересоберите APK. Когда сборка использует прежний HTTP-адрес, серверные звонки недоступны. Регистрация, вход и чаты продолжают использовать текущие параметры подключения.

| Переменная сервера | Значение |
| --- | --- |
| `SCHOOLFLOW_CALL_TRUST_LOCAL_TLS_PROXY` | `true` при использовании локального Nginx, который выставляет признак TLS только на HTTPS-входе |
| `SCHOOLFLOW_CALL_TURN_URLS` | Список через запятую, например `turn:turn.example.org:3478?transport=udp,turns:turn.example.org:5349?transport=tcp` |
| `SCHOOLFLOW_CALL_TURN_SECRET` | Серверный секрет coturn. Клиенты получают только ограниченные по времени учётные данные |
| `SCHOOLFLOW_CALL_STUN_URLS` | Необязательные `stun:` / `stuns:` адреса для режима прямого соединения |
| `SCHOOLFLOW_CALL_FCM_PROJECT` | Идентификатор проекта Firebase для фоновой доставки |
| `GOOGLE_APPLICATION_CREDENTIALS` | Путь к файлу учётной записи Google на сервере. Можно предоставить Application Default Credentials через среду хостинга |

### Фоновая доставка

Включите Firebase Cloud Messaging API и выдайте учётной записи сервера право отправки FCM HTTP v1. Установите `google-auth[requests]` в Python-окружение сервера. Для каждой Android-редакции зарегистрируйте её package ID в Firebase и передайте Gradle публичные значения `SCHOOLFLOW_STANDARD_FCM_APP_ID`, `SCHOOLFLOW_STANDARD_FCM_API_KEY`, `SCHOOLFLOW_STANDARD_FCM_PROJECT_ID`, `SCHOOLFLOW_STANDARD_FCM_SENDER_ID`. Для Developer замените `STANDARD` на `DEVELOPER`. Project ID и Sender ID должны относиться к тому же проекту. [Настройка FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api)

FCM отправляет короткое уведомление только с идентификатором вызова. Клиент проверяет исходное состояние по HTTPS перед показом вызова. Поддержка экрана блокировки зависит от разрешений на уведомления и полноэкранный вызов, режима «Не беспокоить» и оболочки устройства. При запрете полноэкранного вызова Android показывает обычное уведомление, если оно разрешено. Принудительная остановка Android блокирует доставку до повторного открытия приложения. [Правила полноэкранных уведомлений Android](https://support.google.com/googleplay/android-developer/answer/13392821)

### Проверка

Проверьте `cloud.voiceCallsEnabled` и `cloud.voiceCallPushConfigured` в `GET /v1/health`. Первый флаг подтверждает наличие конфигурации TURN. Второй показывает, что сервер загрузил учётные данные FCM. Для проверки инфраструктуры выполните вызов между двумя аккаунтами.

```bash
python3 -B -m unittest discover -s server -p test_voice_calls.py
# Для сквозного теста установите aiortc и задайте адрес и секрет локального coturn.
SCHOOLFLOW_TEST_TURN_URL=turn:127.0.0.1:3478 SCHOOLFLOW_TEST_TURN_SECRET="$TEST_TURN_SECRET"   python3 -B -m unittest discover -s server -p test_voice_media.py -v
```

## Принципы безопасности
- Три конфигурируемых ключа (`GEMINI_API_KEY_1`, `GEMINI_API_KEY_2`, `GEMINI_API_KEY_3`) хранятся **только** в защищённых серверных переменных окружения или внешнем файле `.env` вне публичного репозитория и никогда не попадают в APK, исходный код, системные промпты, Git или логи.
- Сервер **не переключает ключи автоматически** для обхода квот провайдера. При получении HTTP 429 возвращается корректная ошибка и время восстановления доступа (`retryAfterSeconds` / `resetAtEpochMs`), если оно известно.
- Промокоды **Lifetime Tester Unlimited** хранятся в SQLite только в виде солёных SHA-256 хешей.
- Пользовательские скриншоты обрабатываются в RAM и не сохраняются на диск сервера.
- Free использует 100 операций на аккаунт за день UTC. Резервирование слота защищает общий остаток чата, дизайнера и распознавания от параллельного расходования. Завершённые операции сохраняются в существующей таблице учёта, повтор с тем же идентификатором учитывается один раз. Технический сбой до получения результата освобождает резерв. Брошенные резервы истекают через 15 минут.
- Для локального распознавания и других локальных ИИ-операций авторизованный клиент вызывает `/v1/ai/ocr/reserve`, затем `/v1/ai/ocr/commit` или `/v1/ai/ocr/release` с тем же ID и полученной арендой. Снимки при локальной обработке остаются на устройстве. Шлюз Gemini принимает токены School Flow и учитывает раунды одного запроса по `X-SchoolFlow-Turn`.
- При запуске сервер применяет миграцию №3 для аккаунтов 1.8 и создаёт таблицу резервов для старого SQLite-API. Обновляйте сервер с прежними путями к базе и прежними секретами подписи сессий. Для облачной отправки снимков требуется HTTPS.

## Развёртывание

1. Скопируйте шаблон `.env.example` **вне репозитория**, например:
   ```bash
   mkdir -p ~/.config/schoolflow
   cp server/.env.example ~/.config/schoolflow/.env
   chmod 600 ~/.config/schoolflow/.env
   ```
2. Заполните в `~/.config/schoolflow/.env`:
   - `SCHOOLFLOW_TOKEN_SECRET` и `SCHOOLFLOW_ADMIN_SECRET`
   - `GEMINI_API_KEY_1`, `GEMINI_API_KEY_2`, `GEMINI_API_KEY_3` и `ACTIVE_GEMINI_KEY_SLOT=1`
   - `GEMINI_MODEL=gemini-3.5-flash-lite`
   - `CLOUD_PROVIDER_ACTIVATED=true` (после проверки допустимости провайдера для аудитории приложения)
   - Лимиты бюджета `DAILY_BUDGET_USD` и `MONTHLY_BUDGET_USD`
3. Сгенерируйте 20 одноразовых промокодов **Lifetime Tester Unlimited**:
   ```bash
   python3 server/admin_promos.py --count 20 --tier LIFETIME
   ```
   Хеши сохраняются в `server/schoolflow.db`, а открытые коды — только в защищённый файл вне репозитория `~/.config/schoolflow/lifetime_tester_unlimited_promos.txt` (`chmod 600`).
4. Запустите сервер:
   ```bash
   SCHOOLFLOW_ENV_FILE=~/.config/schoolflow/.env python3 server/schoolflow_server.py
   ```
   Или через Docker:
   ```bash
   docker build -t schoolflow-server server/
   docker run -d --name schoolflow-server --env-file ~/.config/schoolflow/.env -v schoolflow_data:/var/lib/schoolflow -p 127.0.0.1:8787:8787 schoolflow-server
   ```
5. В приложении **School Flow**:
   - Откройте **Настройки → Искусственный интеллект → Аккаунт и подписка**.
   - Укажите HTTPS-адрес вашего сервера и включите облачный провайдер.
