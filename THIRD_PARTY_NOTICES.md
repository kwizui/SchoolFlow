# Сторонние компоненты и уведомления о лицензиях

Настоящий документ перечисляет сторонние проекты и библиотеки, на которые опирается открытый модуль авторизации репозитория `SchoolFlow`.

## 1. Архитектурные идеи и заимствования

### MESH Expressive
- Репозиторий: https://github.com/ametistik1337/mesh_expressive
- Автор: ametistik1337
- Лицензия: MIT License (Copyright (c) 2026 ametistik1337)
- Что использовано: архитектурные принципы `DiaryTokenUtils` (разбор JWT без сторонних JWT-библиотек), запуск Chrome Custom Tabs с `FLAG_ACTIVITY_NEW_TASK` и переключением на системный браузер, синхронизация обновления токенов через `Mutex` и защита от цикла повторных 401 в `DiaryOAuthManager`. Код переработан под `kotlinx.serialization`, `java.util.Base64` и машину состояний `SessionStateMachine`.
- Что исключено из открытого репозитория: константы динамической регистрации клиентов сторонних приложений, обновление сессии через парсинг HTML/cookie и QR-авторизация.

## 2. Зависимости (см. `gradle/libs.versions.toml` и `pom.xml`)

| Библиотека | Версия | Лицензия |
| --- | --- | --- |
| `androidx.core:core-ktx` | 1.17.0 | Apache License 2.0 |
| `androidx.browser:browser` | 1.8.0 | Apache License 2.0 |
| `androidx.credentials:credentials` | 1.5.0 | Apache License 2.0 |
| `androidx.credentials:credentials-play-services-auth` | 1.5.0 | Apache License 2.0 |
| `com.google.android.libraries.identity.googleid:googleid` | 1.1.1 | Apache License 2.0 |
| `com.google.dagger:hilt-android` | 2.60.1 | Apache License 2.0 |
| `org.jetbrains.kotlinx:kotlinx-serialization-json` | 1.9.0 | Apache License 2.0 |
| `org.jetbrains.kotlinx:kotlinx-coroutines-android` | 1.10.2 | Apache License 2.0 |
| `com.squareup.okhttp3:okhttp` | 4.12.0 | Apache License 2.0 |
| `junit:junit` (только тесты) | 4.13.2 | Eclipse Public License 1.0 |

Тексты лицензий:
- MIT License: https://opensource.org/license/mit
- Apache License 2.0: https://www.apache.org/licenses/LICENSE-2.0
- Eclipse Public License 1.0: https://www.eclipse.org/legal/epl-v10.html

Официальная публикация зависимостей Google/AndroidX/Square/JetBrains не модифицируется и не перераспространяется в этом репозитории.
