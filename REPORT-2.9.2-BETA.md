# SchoolFlow 2.9.2 Beta — Технический отчёт

**Версия клиента:** `2.9.2-beta` (`versionCode = 95`)  
**Версия сервера:** `SERVER_VERSION = "2.9.2-beta"` ([server/schoolflow_server.py](server/schoolflow_server.py), [v18_router.py](server/sf_backend/v18_router.py))  
**Дата сборки:** 2026-12-28  
**Основание:** Единое повышение версии с `2.9.1-beta (v94)` и `SERVER_VERSION = "2.9.0-beta"` до **`2.9.2-beta (v95)`** во всём коде клиента и бэкенда без функциональных изменений. Подробный отчёт об оптимизации, Quiet Quartz виджетах и anti-slop редизайне сохранён в [REPORT-2.9.1-BETA.md](REPORT-2.9.1-BETA.md).

---

## 1. Обновлённые компоненты

- `app/build.gradle.kts`: `versionCode = 94 → 95`, `versionName = "2.9.1-beta" → "2.9.2-beta"`.
- `app/src/main/java/app/schoolflow/widget/QuietQuartzWidgetRenderer.kt`: комментарий обновлён на `SchoolFlow 2.9.2 Beta`.
- 31 тестовый файл `app/src/test/java/app/schoolflow/Release*Test.kt`: обновлены проверки `versionName` (`2.9.2-beta` / `2.9.2-beta-dev`) и `versionCode` (`95`).
- `server/schoolflow_server.py`, `server/sf_backend/v18_router.py`, `server/test_v2310_cdz_verify.py`, `server/test_v239_cdz_and_queries.py`: `SERVER_VERSION` обновлён с `"2.9.0-beta"` на `"2.9.2-beta"`.
- `CHANGELOG.md`: верхняя запись обновлена на `2.9.2 Beta` (сборка 95, `SERVER_VERSION = "2.9.2-beta"`).
- Повторная проверка по `app/` и `server/` подтвердила **0** оставшихся упоминаний `2.9.1` и `2.9.0-beta`.

---

## 2. Результаты проверок

| Проверка | Результат |
| --- | --- |
| Python backend (`python -B -m unittest discover -s server`, с `openssl` из Git `usr\bin`) | **30 / 30 OK** (`12.325 с`, `School Flow 2.9.2-beta server`) |
| Android JVM (`testStandardDebugUnitTest`) | **445 / 445 OK** (0 ошибок, 0 пропусков) |
| Android JVM (`testDeveloperDebugUnitTest`) | **446 / 446 OK** (0 ошибок, 0 пропусков) |
| `assembleStandardRelease` (R8 + Resource Shrinking + ArtProfile + LintVital) | **BUILD SUCCESSFUL** (`3m 47s`) |
| `aapt2 dump badging` (`arm64-v8a`) | `app.schoolflow`, `versionCode='95'`, `versionName='2.9.2-beta'`, `minSdkVersion:'28'`, `targetSdkVersion:'37'`, `application-label:'SchoolFlow'` |
| Гигиена `arm64-v8a` | `DEX_RAW_BYTES: 7 485 092`, `DEBUG_RES_COUNT: 0`, `FORBIDDEN_HITS: []` |
| Обновление `v94 → v95` на `emulator-5580` (API 36) | `Success`, `Status: ok`, `firstInstallTime=2026-12-26 15:09:19` сохранён, `0` ошибок `AndroidRuntime:E` |

---

## 3. Артефакты (`qa/2.9.2/`)

Все файлы проверены `apksigner verify --verbose` (`Verified using v2 scheme: true`) и записаны в [SHA256SUMS.txt](qa/2.9.2/SHA256SUMS.txt):

| Файл | Размер | SHA-256 |
| --- | --- | --- |
| `SchoolFlow-2.9.2-beta-v95-arm64-v8a-release.apk` | 9 556 364 Б | `2370fbb68ba396e64aefc9ae2ad0d1fa4f0bc340b7329e7ea3d21088e1c9a3ae` |
| `SchoolFlow-2.9.2-beta-v95-armeabi-v7a-release.apk` | 9 265 784 Б | `6223d8fbf0e97e5f1a84156848dfe7a084b38acee7cd3455bc05b703c05deffc` |
| `SchoolFlow-2.9.2-beta-v95-x86_64-release.apk` | 9 781 482 Б | `8ee7c9e42f44505a167c9315e6b529be4953f22780d389378b5e98ad2240f4c2` |
| `SchoolFlow-2.9.2-beta-v95-universal-release.apk` | 15 850 066 Б | `e1f25730fcf3543b958cdeaae0a5b14aab601edfd5cb6a8881fc6ef102191da5` |

---

## 4. `BLOCKED` проверки

- **Деплой `SERVER_VERSION = "2.9.2-beta"` на VPS (`server/deploy/deploy_v19.sh`, `verify_live_v19.py`, `/v1/health`)** — **`BLOCKED`**: в текущей среде ранее отсутствовал ответ от VPS `/v1/health` (тайм-аут), поэтому релиз на сервере не выкатывался и live `/v1/health` с версией `2.9.2-beta` не подтверждён.
- Остальные внешние проверки (live Gemini API, mAh/Perfetto/Macrobenchmark, физические устройства Android 9–15 / 17) — **`BLOCKED`**, как в `REPORT-2.9.1-BETA.md`.
