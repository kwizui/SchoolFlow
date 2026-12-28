# SchoolFlow 2.9.1 Beta — Технический отчёт

**Версия клиента:** `2.9.1-beta` (`versionCode = 94`)  
**Версия сервера:** `SERVER_VERSION = "2.9.0-beta"` (бэкенд не менялся, совместимость сохранена)  
**Дата сборки:** 2026-12-28  
**Статус:** **Все 4 release APK собраны, подписаны v2, проверены на гигиену, обновлены и визуально приняты на `emulator-5580` (API 36, с активной сессией МЭШ). Живой VPS, mAh/Perfetto/Macrobenchmark и физические устройства Android 9–15 / 17 — `BLOCKED`.**

> [!NOTE]
> Пользовательские функции не добавлялись. Видимый брендинг `SchoolFlow` / `SchoolFlow AI` и чистый AMOLED-фон `#000000` сохранены. Вся система предпросмотра виджетов изолирована в `app/src/debug/` (**0 байт** в release APK).

---

## 1. Сравнительная таблица: до (`2.9.0-beta`, v93) и после (`2.9.1-beta`, v94)

| Показатель | До (`2.9.0-beta`, v93) | После (`2.9.1-beta`, v94) | Изменение |
| --- | --- | --- | --- |
| Размер APK (`arm64-v8a`) | 9 536 678 Б (9.09 МБ) | **9 556 360 Б (9.11 МБ)** | +19 682 Б (+0.21% — `QuietQuartzWidgetRenderer` + 15 `qq_*.xml`) |
| Размер APK (`armeabi-v7a`) | 9 246 098 Б (8.82 МБ) | **9 265 780 Б (8.84 МБ)** | +19 682 Б (+0.21%) |
| Размер APK (`x86_64`) | 9 761 800 Б (9.31 МБ) | **9 781 482 Б (9.33 МБ)** | +19 682 Б (+0.20%) |
| Размер APK (`universal`) | 15 830 384 Б (15.10 МБ) | **15 850 066 Б (15.12 МБ)** | +19 682 Б (+0.12%) |
| `classes.dex` raw (`arm64-v8a`) | 7 289.7 КБ raw (`REPORT-2.9-BETA.md`) | **7 485 156 Б (7 309.7 КБ raw)** | +20.0 КБ (`DEBUG_RES_COUNT: 0`, `FORBIDDEN_HITS: []`) |
| Установлено `base.apk + lib` (`x86_64`, без `oat`) | 17 412 КБ | **17 424 КБ** (`9 560 + 7 864 КБ`) | +12 КБ |
| Холодный запуск (`speed-profile`, 3 прогона) | 477 / 623 / 633 мс (среднее 578 мс) | **717 / 751 / 720 мс (среднее 729 мс)** | +151 мс (в `v94` эмулятор уже авторизован в МЭШ и грузит реальные уроки/ДЗ) |
| Холодный запуск (uncompiled, первый запуск) | 853 мс (`v92` без сессии) | **736 мс** (`Status: ok`, 813 мс в пред. прогоне) | Стабильный старт с живыми данными |
| RAM PSS (авторизованный `Расписание` / `Оценки`, `x86_64`) | 39 305 КБ (стартовый экран без входа) | **66 670 – 67 724 КБ** (Native ~16.2–20.6 МБ, Dalvik ~21.3 МБ, Swap 186–353 КБ) | Несопоставимо напрямую с неавторизованным экраном входа |
| Нагрузка CPU в покое (`dumpsys cpuinfo`) | 0% (без входа) | **0.8%** (`0.1% user + 0.6% kernel` сразу после `speed-profile` и навигации) | Низкая нагрузка; **0** крашей |
| `updatePeriodMillis` в `res/xml-v31/widget_*_info.xml` | `1800000` (30 мин на всех 5 виджетах!) | **`0` на всех 10 XML** (5 base + 5 v31) и в `dumpsys appwidget` | Исключён 30-минутный wakeup |
| Энергопотребление (mAh / Battery Historian) | `BLOCKED` | `BLOCKED` (стенд длительного профиля недоступен) | Исправлены `xml-v31` и `LruCache` |
| Unit-тесты Android (`standardDebug`) | 439 / 439 OK | **445 / 445 OK** | +6 тестов (`Release291BetaTest`) |
| Unit-тесты Android (`developerDebug`) | 440 / 440 OK | **446 / 446 OK** | +6 тестов |
| Android Lint (`lintStandardDebug`) | 0 ошибок, 328 предупреждений | **0 ошибок, 340 предупреждений** | 0 ошибок (LintVital пройден) |
| Backend тесты (`server/`) | 30 / 30 OK | **30 / 30 OK** (`openssl` из Git `usr\bin`) | Без изменений в `server/` |

---

## 2. Матрица соблюдения документированных правил Anti-Slop

Проверка выполнена строго по документации реальных открытых проектов и платформенных гайдлайнов (собственные вкусовые отклонения исключены; в Antigravity Marketplace отдельные anti-slop плагины отсутствуют — опциональные `Stitch Design`, `Mobbin`, `Figma` не установлены):

| Источник / правило | Что изменено в SchoolFlow 2.9.1 Beta | Статус |
| --- | --- | --- |
| [`anthropics/skills · frontend-design`](https://github.com/anthropics/skills) — воздух, иерархия, отказ от дублирующегося шума | В `GradesScreen.kt` убрано повторение `Аттестационный период 2 / 30 нояб. – 20 февр.` из каждой карточки предмета (диапазон выводится 1 раз под фильтром) — на экране помещается 5 предметов вместо ~3.8. В `DAY` виджете убран дубль активного урока | **PASS** |
| [`pbakaus/impeccable`](https://github.com/pbakaus/impeccable) — тонированные нейтрали, акцент ≤ 10%, WCAG AA (`≥ 4.5:1`) | Гармонизированы `amoledColors` (`#000000`, `#07080A`, `#0C0D10`, `#13151A`, `#ECEEF2`, `#989CA6`, `#828794`, `#7BA7F7`, `#5EC28D`, `#D4A24C`, `#E88D87`) и `lightColors` (`#FFFFFF`, `#F4F5F7`, `#101216`, `#4A4F5A`, `#5E6470`, `#2457B8`, `#16794B`, `#8A5A00`, `#B42318`, `fieldOutline #7D838F`). Контраст проверен математически и тестами `DesignSystemTest` / `ThemePaletteTest` (включая `tertiary`) | **PASS** |
| [`heydamir/unslop`](https://github.com/heydamir/unslop) — сетка `4dp`, веса `400/500`, границы `6–10%`, без ALL-CAPS eyebrows, `tnum` | 69 замен `Bold`/`ExtraBold`/`Black`/`SemiBold` → `FontWeight.Medium` в 19 UI-файлах; границы `0.75.dp` `c.line` (`0x14FFFFFF` = 8%); прогресс `2.dp`; убран `.uppercase(ru)` в `WorkbookScreens.kt` и `GradesScreen.kt`; `tnum` на таймерах и средних баллах; убраны `ЗА НЕДЕЛЮ` в виджетах (`за неделю` / `Средний балл`) | **PASS** |
| [`Nutlope/hallmark`](https://github.com/Nutlope/hallmark) & [`Vanszs/AntiSlopUI`](https://github.com/Vanszs/AntiSlopUI) — снятие декоративных точек, цветных рамок и лишних пилюль | В `MeshScheduleScreen.kt` убраны зелёная внешняя рамка (`#24543A`) и зелёный тинт активной карточки урока (теперь нейтральный `c.raised` + `0.75.dp` `c.line`, статус `Идёт сейчас` в `c.green`); убрана янтарная пилюля `Н · План` на каждой строке (спокойный текст `c.amber`/`c.red`). В `Root.kt` `UniformAiTriggerButton` переведён в сдержанный `c.selectedSurface` + `0.75.dp` `c.fieldOutline` | **PASS** |
| [`developer.android.com` · App Widgets](https://developer.android.com/develop/ui/views/appwidgets/enhance) & Apple HIG / Linear Concentric Radii | `Outer R − Padding = Inner R`: виджеты `24dp − 16dp = 8dp` (`20dp` на 4×1 полосах); `SegmentedControls.kt` `12dp / 4dp inset / 8dp indicator`. `android:updatePeriodMillis="0"` во всех 10 XML (`base` + `v31`). Живой `Chronometer` вместо фоновых сервисов | **PASS** |
| Реальный рендер виджета `QuietQuartzWidgetRenderer` в Pixel Launcher | Проверен через debug-галерею (`50 PNG + 8 sheets`, см. `WIDGET-PREMIUM-AUDIT-2.9.1.md`), `xml-v31` и `dumpsys appwidget`; размещение на домашнем экране release-сборки без переустановки debug-подписи не выполнялось (см. раздел 5) | **NOTE** |

---

## 3. Скриншоты реальной подписанной сборки `2.9.1-beta (v94)`

Все снимки сняты на `emulator-5580` (`1080×2400`, API 36) с живой авторизованной сессией МЭШ:

- **Расписание (до → после финальной правки рамок и пилюль):**
  - До: `release_screen_1.png` *(локальный скриншот/артефакт не опубликован в git)*
  - После: `tab_schedule_final.png` *(локальный скриншот/артефакт не опубликован в git)*
- **Оценки (до → после снятия дубля периода на каждой карточке):**
  - До: `tab_grades.png` *(локальный скриншот/артефакт не опубликован в git)*
  - После: `tab_grades_final.png` *(локальный скриншот/артефакт не опубликован в git)*
- **Остальные вкладки:**
  - Задания: `tab_tasks.png` *(локальный скриншот/артефакт не опубликован в git)*
  - Школа: `tab_school.png` *(локальный скриншот/артефакт не опубликован в git)*
  - Настройки: `tab_settings.png` *(локальный скриншот/артефакт не опубликован в git)*
- **Премиальный аудит виджетов (`P1 · Quiet Quartz`, `P2 · Swiss Paper`, `P3 · Linear Slate`):** `WIDGET-PREMIUM-AUDIT-2.9.1.md` *(локальный скриншот/артефакт не опубликован в git)*

---

## 4. Собранные артефакты (`qa/2.9.1/`)

Все файлы проверены `apksigner verify --verbose` (`Verified using v2 scheme: true`), `aapt2 dump badging` (`app.schoolflow`, `versionCode='94'`, `versionName='2.9.1-beta'`, `minSdkVersion:'28'`, `targetSdkVersion:'37'`, `application-label:'SchoolFlow'`) и записаны в [SHA256SUMS.txt](qa/2.9.1/SHA256SUMS.txt):

| Файл | Размер | SHA-256 |
| --- | --- | --- |
| `SchoolFlow-2.9.1-beta-v94-arm64-v8a-release.apk` | 9 556 360 Б | `52ab7e361ad6163cbdfe86966a63461b6ea493a81a5e7fed7d35b4566c0696a7` |
| `SchoolFlow-2.9.1-beta-v94-armeabi-v7a-release.apk` | 9 265 780 Б | `8c6acb67e1e8bebe07701f6afd89297ea05434e11f826c46b8b145ea19d66bdc` |
| `SchoolFlow-2.9.1-beta-v94-x86_64-release.apk` | 9 781 482 Б | `762b387e4e1d503f8eee8b3f12dc05c2f3852a4a4732d64fa3e0550b535d6d30` |
| `SchoolFlow-2.9.1-beta-v94-universal-release.apk` | 15 850 066 Б | `752ab66bb86df3addb2a9043ee39f692596bcff147586bf5558038031b6dd09c` |

**Проверка гигиены `arm64-v8a`:** `DEBUG_RES_COUNT: 0`, `FORBIDDEN_HITS: []` (нет `WidgetGalleryActivity`, `WidgetPremiumRenderers`, `WidgetVariantRenderers`, `WidgetPreviewFixtures`, `WidgetDesignPreviews`, `dev-api.example.com`, `GEMINI_API_KEY`, `AIzaSy`).

**Проверка бинарных XML-провайдеров внутри release APK (`aapt2 dump xmltree`):** все 10 файлов (`res/-V.xml`, `res/M31.xml`, `res/MD.xml`, `res/hb.xml`, `res/IZ.xml`, `res/kt.xml`, `res/0-.xml`, `res/M3.xml`, `res/VP.xml`, `res/__.xml`) содержат `updatePeriodMillis=0`.

---

## 5. Прозрачность по тестам, ограничениям и `BLOCKED`-проверкам

### Осознанно обновлённые тестовые контракты (не ослабление!)
- 30 файлов `Release*Test.kt`: обновлены ожидаемые `versionName` (`2.9.0-beta → 2.9.1-beta`) и `versionCode` (`93 → 94`).
- `BackupTest.kt:66`: радиус по умолчанию обновлён `16 → 24` под Quiet Quartz.
- `WidgetCustomizationTest.kt`: обновлены 3 прежних дефолта (`radius=24`, `height=2`, `TIMER=#ECEEF2`).
- `DesignSystemTest.kt` и `ThemePaletteTest.kt`: обновлены на новые WCAG AA токены; все пороги контрастности сохранены, дополнительно добавлена проверка `tertiary`.
- `StyledWidgetViewsTest.kt`: обновлена строка `+ Оценка` → `за неделю`/`Средний балл` и проверка контрастности вместо жёсткого зелёного цвета.
- Добавлен `Release291BetaTest.kt` (6 проверок: `v94`, `xml-v31` `updatePeriodMillis="0"`, дефолты Quiet Quartz, WCAG AA, совместимость старого JSON, 0 ссылок на debug-галерею в `src/main`).

### Внешне заблокированные проверки (`BLOCKED`)
- **Live VPS деплой и `/v1/health` (`deploy_v19.sh`, `verify_live_v19.py`)** — **`BLOCKED`**: сервер `server/` не изменялся (версия остаётся `2.9.0-beta`), но `prod`/`dev` `/v1/health` ранее завершались по тайм-ауту и в текущей среде не подтверждены.
- **Live Gemini API и двухсторонние тесты внешних интеграций** — **`BLOCKED`**: нет live API-ключей/стенда; локальные тесты используют mock-ответы.
- **Измерение mAh, Perfetto, Macrobenchmark** — **`BLOCKED`**: недоступен физический стенд длительного профилирования батареи.
- **Физические устройства Android 9–15 и Android 17** — **`BLOCKED`**: проверка выполнена на `emulator-5580` (Android 16 / API 36); совместимость с `minSdk 28` и `targetSdk 37` подтверждена статически (`aapt2`, Lint).
- **Инструментальные тесты виджетов (`StyledWidgetViewsTest`) поверх авторизованного release APK** — не запускались, чтобы не сбрасывать активную сессию МЭШ (подписи `debug` и `release` различаются).

### Оставшиеся некритичные пункты
- Предупреждения компилятора в `Theme.kt:252-253` (deprecated `statusBarColor`/`navigationBarColor`). В `Root.kt:1047` и `StyledWidgetRenderer.kt:1382` предупреждения устранены.
- Открытые технические пункты бэкенда из `2.9.0-beta` (`psycopg_pool`, PG-миграции, JWT на legacy `/v1/ai/chat*`, `ownerKey` на базовых Room-таблицах, очистка сиротских вложений).
- 4 ложноположительных срабатывания Gitleaks в GitHub Actions на `kwizui/SchoolFlow` (без реальных секретов).
