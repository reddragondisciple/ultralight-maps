# Rust-ядро на Android: UniFFI, GPX и извлечение пака на устройстве

Дата: 2026-12-28.
Цель: подключить Rust-ядро к Android и проверить выбранный способ доставки карт —
**извлечение пака из публичного PMTiles-архива прямо на устройстве мелкими порциями**.

## Что сделано

- `rust/crates/pack-core`:
  - появился модуль `extract`: общая оркестрация извлечения (выбор тайлов коридора,
    параллельная загрузка leaf-директорий и тайлов, сборка локального PMTiles, прогресс).
    Используется и CLI `packctl`, и Android-приложением;
  - `RangeSource` абстрагирует транспорт: в CLI это `curl`, в Android — OkHttp.
- `rust/crates/ffi` (`ultralight-ffi`, `libultralight_ffi.so`): UniFFI 0.29.5.
- Android:
  - `OfflineDataLoader` разбирает GPX через `importGpx` (Rust `track-core`) — Kotlin-парсер
    XmlPullParser удалён;
  - `DevicePackExtractor` + `OkHttpRangeFetcher` извлекают пак на устройстве и сохраняют
    `filesDir/packs/extracted-corridor.pmtiles` (+ `.json`-манифест);
  - на карте кнопка «Скачать офлайн-пак (коридор 5 км)»: прогресс по фазам, по завершении
    карта автоматически переключается на скачанный пак; при следующих запусках
    используется он (встроенный пак в assets остаётся запасным).

## Сборка

```sh
rustup target add aarch64-linux-android     # в нашем окружении — через зеркало rsproxy
./rust/build-android.sh
```

Скрипт:

- собирает `ultralight-ffi` в release под `aarch64-linux-android` (линкер — NDK clang из
  `$ANDROID_HOME/ndk/28.2.13676358`, API 26, флаг `-Wl,-z,max-page-size=16384`);
- кладёт `libultralight_ffi.so` (~1,2 МБ, `LOAD` с выравниванием 0x4000) в
  `android/app/src/main/jniLibs/arm64-v8a/`;
- генерирует Kotlin-биндинги в `android/app/src/main/java/uniffi/ultralight_ffi/`.
  Важно: release-профиль workspace имеет `strip = true`, поэтому библиотека для bindgen
  берётся из host debug-сборки (метаданные UniFFI одинаковы для всех ABI).

В Gradle добавлены `net.java.dev.jna:jna:5.15.0@aar` (транспорт вызовов Kotlin↔Rust) и
`com.squareup.okhttp3:okhttp:4.12.0` (HTTP Range).

## UniFFI-интерфейс

| Функция / интерфейс | Назначение |
|---|---|
| `importGpx(gpxXml) -> GpxImport` | первый трек GPX: имя, плоский список `[lat, lon, …]`, путевые точки с расстоянием до трека, длина, границы, высоты, сглаженный набор высоты |
| `extractCorridorPack(fetcher, request, listener) -> ExtractOutcomeFfi` | извлечение пака коридора; блокирующий вызов (запускается на `Dispatchers.IO`) |
| `countCorridorTiles(points, bufferM, minZoom, maxZoom) -> Int` | оценка числа тайлов для коридора до загрузки |
| `computeDemProfile(fetcher, trackPoints, zoom) -> List<Double>` | высоты DEM (Terrarium) в точках трека; колбэк `DemTileFetcher.loadTile` читает PNG из assets/filesDir |
| `listDemTiles(trackPoints, bufferM, minZoom, maxZoom) -> List<DemTileCoord>` | список DEM-тайлов Terrarium для коридора (для скачивания на устройстве) |
| `computeHorizon(fetcher, lat, lon, observerHeightM, maxDistanceM, azimuthCount, zoom) -> List<Double>` | профиль горизонта по азимутам (DEM + кривизна/рефракция) |
| `skyStateAt(unixTime, lat, lon) -> SkyStateFfi` | высота/азимут Солнца, Луны, центра Млечного Пути, освещённость Луны, `milkyWayBand` (73 точки линии галактического экватора) |
| `planetsAt(unixTime, lat, lon) -> List<PlanetFfi>` | горизонтальные координаты семи планет (Меркурий … Нептун) и их символы (Rust `astro-core`, приближённые элементы орбит JPL; сверка с `astronomy-engine` ≤ 0,6°) |
| `skyEventsBetween(lat, lon, startUnix, endUnix) -> SkyEventsFfi` | восход/закат, сумерки, золотой/синий час, полдень, восход/закат Луны за окно |
| `dsoPositionsAt(unixTime, lat, lon) -> List<DsoPositionFfi>` | высота/азимут 391 объекта каталога DSO (OpenNGC, CC BY-SA 4.0); поля включают `constellation`, `constellationRu` |
| `constellationLinesAt(unixTime, lat, lon) -> List<ConstellationLineFfi>` | 743 отрезка минимальных фигур созвездий (d3-celestial, BSD-3-Clause) в горизонтальных координатах |
| `brightestStarsAt(unixTime, lat, lon) -> List<BrightStarFfi>` | 88 ярчайших звёзд созвездий (HYG v4.1, CC BY-SA 4.0): имя, созвездие, величина, высота/азимут |
| `followTrack(trackPoints, lat, lon) -> TrackProgressFfi` | проекция точки на трек: расстояние до трека, пройденный/оставшийся путь, ближайшая точка |
| `RangeFetcher.fetchRange(offset, length) -> RangeResponse` | колбэк чтения диапазона (реализация в Kotlin поверх OkHttp) |
| `ExtractProgressListener.onProgress(progress)` | прогресс: `leaves` / `tiles` / `building`, `done`/`total` |

Ошибки Rust-ядра приходят как `UltralightException.Message`. Астрономические функции
(`skyStateAt`, `planetsAt`, `dsoPositionsAt`, `constellationLinesAt`, `brightestStarsAt`,
`skyEventsBetween`) и их проверка описаны в [`photo-mode.md`](photo-mode.md); в workspace
сейчас 43 Rust-теста (`astro-core` — 9).

## Транспорт: почему OkHttp настроен именно так

На устройстве (OnePlus CPH2581, Android 16, Wi-Fi) при первой попытке извлечение
зависало на третьем Range-запросе (чтение root-директории 15 571 Б). Выяснилось:

- **HTTP/2** (по умолчанию в OkHttp) на Range-запросах к Source Cooperative зависает —
  то же наблюдалось с Node fetch на десктопе;
- **HTTP/1.1 с переиспользованием соединения (keep-alive)** тоже зависает на третьем
  запросе; `curl` с новым соединением на каждый запрос работает стабильно;
- поэтому в `OkHttpRangeFetcher`:
  - `.protocols(listOf(Protocol.HTTP_1_1))`;
  - заголовки `Connection: close`, `Accept-Encoding: identity`;
  - каждое чтение диапазона — новое соединение (TLS-рукопожатие на каждый 16-КБ чанк);
  - таймауты 8/12/15 с, до 5 попыток с backoff;
  - ответ с кодом не 206 не читается (защита от скачивания 125-ГБ архива при 200);
  - ошибки возвращаются строкой в `RangeResponse.error`, Rust ретраит на уровне чанков
    и тайлов.

## Результат на устройстве

Два прогона извлечения коридора 5 км (z0–15) для трека «Горный король 180» на телефоне:

- запрошено/найдено тайлов: **1963 / 1963**, отсутствующих нет;
- исходных leaf-директорий в архиве: 8; leaf-директорий в собранном паке: 4;
- размер пака: **6 588 692 байт (6,28 МиБ)**;
- SHA-256: `1b970657b7bc7008e4e7dbc57cd6e99f30b5ff386d0ca55b3b52b59628efb905` —
  **совпадает с паком, собранным ранее CLI `packctl` на десктопе** (побайтовая
  идентичность, сборка детерминирована);
- время второго прогона (с исправленным прогрессом): ~272 с (~4,5 мин) на Wi-Fi;
  фазы: leaf-директории ~50 с, тайлы ~200 с, сборка — доли секунды;
- прогресс в UI обновляется по мере загрузки: «Чтение директорий: k/8»,
  «Загрузка тайлов: n/1963», «Сборка пака…».

Скорость ограничена не CPU/Rust, а транспортом: ~2200 Range-запросов, каждый — новое
TLS-соединение (≈7–8 тайлов/с). Для подготовки пака перед походом это приемлемо; в
дальнейшем можно ускорить (переиспользование соединений там, где сервер не зависает,
меньше запросов за счёт готовых региональных блоков или статических паков).

## Импорт GPX, настройки пака и привязка к треку (2026-12-28)

- **Импорт GPX из файла:** кнопка «Импортировать GPX» открывает системный файловый пикер
  (`ActivityResultContracts.OpenDocument`, `*/*`). Файл читается, проверяется через
  `importGpx` и сохраняется в `filesDir/tracks/current.gpx`; при следующих запусках
  используется он, иначе — встроенный трек из assets. После импорта карта перестраивается
  под новый трек (подпись «Импортированный GPX · N точек»).
- **Настройки пака в UI:** коридор 2 / 5 / 10 км и максимальный зум z14 / z15 (по умолчанию
  5 км, z15); рядом с кнопкой показывается оценка числа тайлов (`countCorridorTiles`,
  Rust). Для импортированного тестового трека (12 точек, ~0,7 км): 5 км/z15 → 253 тайла,
  2 км/z14 → 41 тайл. Для трека «Горный король 180» (174 км): 5 км/z15 → 1963 тайла.
- **Манифест скачанного пака** (`extracted-corridor.pmtiles.json`) теперь содержит
  `track_sha256`, `buffer_m`, `min_zoom`, `max_zoom`, `requested_tiles`, `resolved_tiles`,
  `missing_tiles`, `source_leaf_dirs`, `output_bytes`.
- **Привязка к треку:** `OfflineDataLoader` использует `extracted-corridor.pmtiles`, только
  если `track_sha256` в манифесте совпадает с SHA-256 текущего GPX. Иначе показывается
  встроенный пак (кнопка «Удалить скачанный пак» при этом доступна).
- **Удаление пака:** кнопка «Удалить скачанный пак» удаляет `.pmtiles` и манифест, карта
  возвращается на встроенный пак.

Проверено на устройстве (OnePlus CPH2581, Android 16):

1. Импорт `test_import.gpx` через файловый пикер → в UI «Тест импорта 1 км»,
   «Импортированный GPX · 12 точек»; экспорт файла в `files/tracks/current.gpx`.
2. Извлечение для него (2 км, z14): 41 тайл, 1,37 МБ; манифест с `track_sha256`,
   `buffer_m: 2000`, `max_zoom: 14`; карта переключилась на скачанный пак, статус
   «Карта: скачанный офлайн-пак (под текущий трек)».
3. Импорт исходного GPX «Горный король 180» → SHA-256 не совпал с манифестом, поэтому
   снова используется встроенный пак, а скачанный остаётся доступным для удаления.
4. Удаление скачанного пака → файлы исчезли, карта на встроенном паке.

Ограничения текущего шага: один текущий трек и один скачанный пак; отдельного действия
«вернуть встроенный трек» в UI нет (удалить `files/tracks/current.gpx` или очистить данные);
область пака задаётся только коридором вокруг трека (не произвольный прямоугольник/круг).

## Как проверить вручную

```sh
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.ultralightmaps.app/.MainActivity
# нажать «Скачать офлайн-пак (коридор 5 км)»; по завершении карта переключится

adb shell "run-as dev.ultralightmaps.app cat files/packs/extracted-corridor.pmtiles.json"
adb exec-out run-as dev.ultralightmaps.app cat files/packs/extracted-corridor.pmtiles \
  | sha256sum
```

Сбросить скачанный пак (вернуться к встроенному): удалить файл
`files/packs/extracted-corridor.pmtiles` через `run-as` или очистить данные приложения.
