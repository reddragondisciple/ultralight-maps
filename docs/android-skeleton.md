# Android-каркас v0.1: локальный офлайн-пак + GPX

Дата: 2026-12-27.
Цель: проверить на реальном устройстве цепочку «локальный PMTiles-пак → MapLibre Android →
стиль → наложение GPX» полностью без сети.

## Стек сборки

| Компонент | Версия | Примечание |
|---|---|---|
| Gradle | 9.5.0 | wrapper в `android/` |
| Android Gradle Plugin | 9.3.1 | встроенная поддержка Kotlin (плагин `kotlin-android` не применяется) |
| Kotlin Compose plugin | 2.4.20 | компилятор Compose |
| Compose BOM | 2026.09.00 | BOM 2026.12.00 требует compileSdk 37.1, у нас установлен 37.0 |
| compileSdk / targetSdk / minSdk | 37 / 37 / 26 | |
| MapLibre Android SDK | 13.8.1 | поддерживает источники `pmtiles://file://…` |

Сборка:

```sh
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.ultralightmaps.app/.MainActivity
```

`android/local.properties` (`sdk.dir=…`) в репозиторий не входит.

## Что делает приложение

- `MainActivity` инициализирует `MapLibre.getInstance(this)` и показывает `MapScreen`.
- `OfflineDataLoader`:
  - копирует встроенный пак `packs/caucasus-gorny-korol-180-corridor-5km.pmtiles` из
    assets в `filesDir/packs/` (при первом запуске); если есть скачанный на устройстве
    `extracted-corridor.pmtiles`, используется он;
  - читает шаблон стиля `assets/styles/offline_hiking.json` и подставляет URL
    `pmtiles://file://<filesDir>/packs/…pmtiles` вместо `__PACK_URL__`;
  - разбирает `assets/tracks/gorny_korol_180.gpx` **Rust-ядром** (`importGpx` через
    UniFFI) и собирает GeoJSON LineString (3851 точка) и границы трека.
- `DevicePackExtractor` + `OkHttpRangeFetcher`: кнопка «Скачать офлайн-пак» извлекает пак
  из публичного архива Protomaps прямо на устройстве (Rust `extract_pack` + Kotlin OkHttp,
  порции 16 КБ, прогресс по фазам) и переключает карту на скачанный пак. В панели —
  коридор 2/5/10 км, макс. зум z14/z15, оценка числа тайлов (Rust `countCorridorTiles`),
  удаление скачанного пака. Пак привязан к SHA-256 трека. Подробности и транспортные
  нюансы — в `docs/rust-android.md`.
- «Импортировать GPX» открывает системный файловый пикер; выбранный GPX проверяется
  Rust-ядром и сохраняется в `filesDir/tracks/current.gpx`; при следующих запусках
  используется он, иначе встроенный трек.
- Кнопка «Фото» в карточке трека открывает панель фоторежима (Солнце/Луна/центр Млечного
  Пути, горизонт по азимутам, события суток); см. `docs/photo-mode.md`.
- `OfflineMapView` (Compose `AndroidView` вокруг `MapView`):
  - пробрасывает lifecycle (`onStart/onResume/onPause/onStop/onDestroy`);
  - загружает стиль `Style.Builder().fromJson(styleJson)`;
  - добавляет `GeoJsonSource("gpx-track")` и `LineLayer` с оранжевой линией трека;
  - ставит камеру по границам трека (`newLatLngBounds(bounds, 56)`).
- Карточка сверху: имя трека, число точек, атрибуция «© OpenStreetMap contributors (ODbL)».
- В нашем манифесте разрешений нет, но библиотека MapLibre добавляет в merged manifest
  `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `ACCESS_COARSE_LOCATION` и
  `ACCESS_FINE_LOCATION`. Для отрисовки локального пака и трека сеть не используется
  (все данные — файлы в `filesDir`/assets); отдельный тест в авиарежиме ещё не проводился.

## Стиль

`android/app/src/main/assets/styles/offline_hiking.json` генерируется скриптом
`android/tools/gen_basemap_style.mjs`:

```sh
cd android/tools
npm install
node gen_basemap_style.mjs
```

- берутся все слои `@protomaps/basemaps` (flavor `light`, язык `ru`), включая подписи,
  значки POI и щиты дорог;
- добавляется слой `hiking_paths`: `kind == "path"` (пешие тропы) рисуется оранжевым
  пунктиром; фильтр записан в легаси-синтаксисе, потому что MapLibre Native отверг
  выражение `["==", ["get","kind"], "path"]` («filter property must be a string»);
- добавляется слой `hiking_pois`: подписи вершин, перевалов, приютов, стоянок, источников
  с z11;
- имена шрифтов приведены к виду без пробелов (`NotoSansRegular`, `NotoSansMedium`,
  `NotoSansItalic`), чтобы пути `asset://` не требовали URL-кодирования;
- источник `protomaps` имеет `url: "__PACK_URL__"` и атрибуцию ODbL; плейсхолдеры
  `__GLYPHS_URL__` / `__SPRITE_URL__` заменяются на `asset://glyphs/{fontstack}/{range}.pbf`
  и `asset://sprites/light`.

Шрифты и спрайты (офлайн, в APK):

- `assets/glyphs/NotoSans{Regular,Medium,Italic}/` — все 256 диапазонов глифов для каждого
  начертания (768 файлов, ~9,7 МБ) из [protomaps/basemaps-assets](https://github.com/protomaps/basemaps-assets);
  лицензия шрифтов SIL OFL (`assets/glyphs/OFL.txt`). Полный набор убирает ошибки
  «Failed to load glyph range» для любых языков.
- `assets/sprites/light*.{json,png}` — спрайты flavor light (1x и 2x; иконки из
  tangrams/icons, MIT).
- MapLibre Android 13.8.1 читает и глифы, и спрайты напрямую из APK через `asset://…`
  (без копирования в `filesDir`); проверено на устройстве.

## Проверено на устройстве

OnePlus CPH2581, Android 16 (arm64-v8a), debug-сборка, USB.

- Пак копируется из assets, `MapLibre` загружает стиль с источником `pmtiles://file://…`
  (локальный файл, без сети), трек отображается поверх карты; масштаб подбирается по
  границам трека.
- Видны подписи («Красная Поляна», «Гагра», «Рицинский реликтовый национальный…»),
  значки POI из спрайта и щиты дорог; после приближения к треку (z14) видны тайлы высоких
  зумов, реки, тропы (оранжевый пунктир `hiking_paths`) и линия GPX.
- В логах нет ошибок парсинга стиля и ошибок PMTiles после исправления фильтра.
- Наблюдение: на старте рендер первого кадра занял больше 3 с (предупреждение HWC
  «SurfaceView didn't commit buffer within 3000ms»); стартовая задержка включает
  копирование 6,3 МБ пака из assets — кандидат на оптимизацию/прогрев.

## Ограничения текущего каркаса

- Один текущий трек и один скачанный пак; вернуть встроенный трек можно только удалением
  `files/tracks/current.gpx`/очисткой данных. Область пака — только коридор вокруг трека
  (не произвольный круг/прямоугольник). Несколько паков/регионов — позже.
- DEM (отмывка и профиль высот): для встроенного трека тайлы z9–12 лежат в assets и
  копируются в `filesDir/dem`; для произвольного трека недостающие тайлы скачиваются с AWS
  Terrain Tiles вместе с паком (см. `docs/dem.md`).
- Нет геолокации, разрешений и записи трека.
- Онлайн-подложки и постоянный кэш тайлов не подключены.
- Извлечение пака на устройстве занимает ~4,5 мин на Wi-Fi (TLS-рукопожатие на каждый
  16-КБ чанк из-за `Connection: close`); путь ускорения — см. `docs/rust-android.md`.
- Энергоспайк MapLibre проведён (`docs/energy-spike.md`): в простое 0 кадров и 0% CPU,
  при свайпах 60 fps; абсолютные мА·ч не измерены (устройство на зарядке).
- Debug APK ~86 МБ: 6,3 МБ пака, ~9,7 МБ глифов, нативные библиотеки MapLibre, JNA,
  OkHttp и `libultralight_ffi.so` (1,2 МБ).
