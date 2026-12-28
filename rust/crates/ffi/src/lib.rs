//! UniFFI-обёртка над Rust-ядром Ultralight Maps для Android (и в будущем iOS).
//!
//! Граница спроектирована крупными вызовами: импорт GPX целиком и извлечение
//! офлайн-пака (с колбэками для Range-запросов и прогресса). Транспорт (OkHttp)
//! живёт в Kotlin; Rust-ядро само решает, какие диапазоны и в каком порядке читать.

uniffi::setup_scaffolding!();

use std::sync::Arc;

use ultralight_astro_core::{
    brightest_stars, constellation_lines, constellation_ru, dso_catalog, dso_positions,
    equatorial_to_horizontal, julian_day, planet_positions, sky_events, sky_state,
    MilkyWayBandPoint,
};
use ultralight_pack_core::extract::{extract_pack, ExtractProgress, ExtractSpec};
use ultralight_pack_core::selection::corridor_tiles;
use ultralight_pack_core::source::RangeSource;
use ultralight_pack_core::PackError;
use ultralight_terrain_core::{
    elevations_along_points, horizon_profile, tiles_for_corridor, TerrainError, TileBytesProvider,
};
use ultralight_track_core::{
    follow_track as core_follow_track, read_gpx, track_stats, waypoint_distances, GpxError, LatLon,
    Track, TrackPoint,
};

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum UltralightError {
    #[error("{0}")]
    Message(String),
}

impl From<PackError> for UltralightError {
    fn from(value: PackError) -> Self {
        UltralightError::Message(value.to_string())
    }
}

impl From<GpxError> for UltralightError {
    fn from(value: GpxError) -> Self {
        UltralightError::Message(value.to_string())
    }
}

impl From<TerrainError> for UltralightError {
    fn from(value: TerrainError) -> Self {
        UltralightError::Message(value.to_string())
    }
}

// ---------------------------------------------------------------------------
// GPX / треки
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, uniffi::Record)]
pub struct WaypointFfi {
    pub name: Option<String>,
    pub lat: f64,
    pub lon: f64,
    pub ele_m: Option<f64>,
    pub distance_to_track_m: f64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct GpxImport {
    pub track_name: Option<String>,
    /// Плоский список [lat, lon, lat, lon, ...].
    pub points_lat_lon: Vec<f64>,
    pub waypoints: Vec<WaypointFfi>,
    pub length_m: f64,
    pub min_lat: f64,
    pub min_lon: f64,
    pub max_lat: f64,
    pub max_lon: f64,
    pub ele_min_m: Option<f64>,
    pub ele_max_m: Option<f64>,
    pub elevation_gain_smoothed_m: f64,
}

/// Разбор GPX (первый трек) и базовые метрики; окно сглаживания высоты — 9 точек.
#[uniffi::export]
pub fn import_gpx(gpx_xml: String) -> Result<GpxImport, UltralightError> {
    let file = read_gpx(gpx_xml.as_bytes())?;
    let track = file
        .tracks
        .first()
        .ok_or_else(|| UltralightError::Message("в GPX нет треков".into()))?;
    let stats = track_stats(track, 9);
    let bounds = stats
        .bounds
        .ok_or_else(|| UltralightError::Message("в треке нет точек".into()))?;
    let mut points_lat_lon = Vec::with_capacity(track.point_count() * 2);
    for p in track.points() {
        points_lat_lon.push(p.lat);
        points_lat_lon.push(p.lon);
    }
    let waypoints = waypoint_distances(track, &file.waypoints)
        .into_iter()
        .map(|w| WaypointFfi {
            name: w.name,
            lat: w.lat,
            lon: w.lon,
            ele_m: w.ele_m,
            distance_to_track_m: w.distance_to_track_m,
        })
        .collect();
    Ok(GpxImport {
        track_name: track.name.clone(),
        points_lat_lon,
        waypoints,
        length_m: stats.length_m,
        min_lat: bounds.min_lat,
        min_lon: bounds.min_lon,
        max_lat: bounds.max_lat,
        max_lon: bounds.max_lon,
        ele_min_m: stats.ele_min_m,
        ele_max_m: stats.ele_max_m,
        elevation_gain_smoothed_m: stats.elevation_gain_smoothed_m,
    })
}

// ---------------------------------------------------------------------------
// Извлечение офлайн-пака
// ---------------------------------------------------------------------------

/// Ответ на Range-запрос из Kotlin. Ошибка передаётся строкой, чтобы не
/// смешивать исключения Kotlin и ошибки UniFFI на каждом чанке.
#[derive(Debug, Clone, uniffi::Record)]
pub struct RangeResponse {
    pub data: Option<Vec<u8>>,
    pub error: Option<String>,
}

/// Колбэк для чтения диапазонов байт из архива (реализуется в Kotlin через OkHttp).
#[uniffi::export(with_foreign)]
pub trait RangeFetcher: Send + Sync {
    fn fetch_range(&self, offset: i64, length: i32) -> RangeResponse;
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ExtractProgressFfi {
    /// "leaves" | "tiles" | "building"
    pub phase: String,
    pub done: i32,
    pub total: i32,
}

#[uniffi::export(with_foreign)]
pub trait ExtractProgressListener: Send + Sync {
    fn on_progress(&self, progress: ExtractProgressFfi);
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrackCoordinate {
    pub lat: f64,
    pub lon: f64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ExtractRequest {
    pub source_url: String,
    pub track_points: Vec<TrackCoordinate>,
    pub buffer_m: f64,
    pub min_zoom: i32,
    pub max_zoom: i32,
    pub chunk_size: i32,
    pub concurrency: i32,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ExtractOutcomeFfi {
    /// Готовый PMTiles-файл.
    pub data: Vec<u8>,
    pub requested_tiles: i32,
    pub resolved_tiles: i32,
    pub missing_tiles: i32,
    pub source_leaf_dirs: i32,
    pub source_name: Option<String>,
    pub source_version: Option<String>,
}

struct ForeignRangeSource {
    fetcher: Arc<dyn RangeFetcher>,
}

impl RangeSource for ForeignRangeSource {
    fn read_range(&self, offset: u64, length: usize) -> Result<Vec<u8>, PackError> {
        let off =
            i64::try_from(offset).map_err(|_| PackError::Source("offset too large".into()))?;
        let len = i32::try_from(length)
            .map_err(|_| PackError::Source("range length too large".into()))?;
        let resp = self.fetcher.fetch_range(off, len);
        match (resp.data, resp.error) {
            (Some(data), _) if data.len() == length => Ok(data),
            (Some(data), _) => Err(PackError::Source(format!(
                "fetcher returned {} bytes instead of {length} for offset {offset}",
                data.len()
            ))),
            (None, Some(err)) => Err(PackError::Source(err)),
            (None, None) => Err(PackError::Source("empty fetch_range response".into())),
        }
    }
}

/// Число тайлов, которые потребуются для коридора (для оценки перед загрузкой).
#[uniffi::export]
pub fn count_corridor_tiles(
    track_points: Vec<TrackCoordinate>,
    buffer_m: f64,
    min_zoom: i32,
    max_zoom: i32,
) -> Result<i32, UltralightError> {
    let min_zoom = u8::try_from(min_zoom)
        .map_err(|_| UltralightError::Message("min_zoom вне диапазона 0..=255".into()))?;
    let max_zoom = u8::try_from(max_zoom)
        .map_err(|_| UltralightError::Message("max_zoom вне диапазона 0..=255".into()))?;
    let points: Vec<(f64, f64)> = track_points.into_iter().map(|p| (p.lat, p.lon)).collect();
    let count = corridor_tiles(&points, buffer_m, min_zoom, max_zoom).len();
    Ok(count.min(i32::MAX as usize) as i32)
}

/// Извлекает офлайн-пак для коридора вокруг трека из PMTiles-архива.
/// Блокирующий вызов: в Kotlin запускать на Dispatchers.IO.
#[uniffi::export]
pub fn extract_corridor_pack(
    fetcher: Arc<dyn RangeFetcher>,
    request: ExtractRequest,
    listener: Arc<dyn ExtractProgressListener>,
) -> Result<ExtractOutcomeFfi, UltralightError> {
    let min_zoom = u8::try_from(request.min_zoom)
        .map_err(|_| UltralightError::Message("min_zoom вне диапазона 0..=255".into()))?;
    let max_zoom = u8::try_from(request.max_zoom)
        .map_err(|_| UltralightError::Message("max_zoom вне диапазона 0..=255".into()))?;
    let chunk_size = usize::try_from(request.chunk_size)
        .map_err(|_| UltralightError::Message("chunk_size должен быть > 0".into()))?;
    let concurrency = usize::try_from(request.concurrency)
        .map_err(|_| UltralightError::Message("concurrency должна быть > 0".into()))?;

    let source: Arc<dyn RangeSource> = Arc::new(ForeignRangeSource { fetcher });
    let spec = ExtractSpec {
        source_url: request.source_url,
        track_points: request
            .track_points
            .into_iter()
            .map(|p| (p.lat, p.lon))
            .collect(),
        buffer_m: request.buffer_m,
        min_zoom,
        max_zoom,
        chunk_size,
        concurrency,
    };

    let outcome = extract_pack(source, &spec, &|p: ExtractProgress| {
        listener.on_progress(ExtractProgressFfi {
            phase: p.phase.as_str().to_string(),
            done: p.done.min(i32::MAX as usize) as i32,
            total: p.total.min(i32::MAX as usize) as i32,
        });
    })?;

    Ok(ExtractOutcomeFfi {
        data: outcome.pack,
        requested_tiles: outcome.requested_tiles as i32,
        resolved_tiles: outcome.resolved_tiles as i32,
        missing_tiles: outcome.missing_tiles as i32,
        source_leaf_dirs: outcome.source_leaf_dirs as i32,
        source_name: outcome.source_name,
        source_version: outcome.source_version,
    })
}

// ---------------------------------------------------------------------------
// DEM: профиль высот по треку
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, uniffi::Record)]
pub struct DemTileResponse {
    pub data: Option<Vec<u8>>,
    pub error: Option<String>,
}

/// Колбэк загрузки PNG-тайла Terrarium (z/x/y) из assets/filesDir.
#[uniffi::export(with_foreign)]
pub trait DemTileFetcher: Send + Sync {
    fn load_tile(&self, z: i32, x: i32, y: i32) -> DemTileResponse;
}

struct ForeignTileProvider {
    fetcher: Arc<dyn DemTileFetcher>,
}

impl TileBytesProvider for ForeignTileProvider {
    fn load_tile(&self, z: u8, x: u32, y: u32) -> Result<Option<Vec<u8>>, String> {
        let resp = self.fetcher.load_tile(z as i32, x as i32, y as i32);
        match (resp.data, resp.error) {
            (Some(data), _) => Ok(Some(data)),
            (None, Some(err)) => Err(err),
            (None, None) => Ok(None),
        }
    }
}

/// Высоты DEM (Terrarium) в точках трека; тайлы запрашиваются через колбэк.
/// Блокирующий вызов (декодирование PNG) — запускать на Dispatchers.IO.
#[uniffi::export]
pub fn compute_dem_profile(
    fetcher: Arc<dyn DemTileFetcher>,
    track_points: Vec<TrackCoordinate>,
    zoom: i32,
) -> Result<Vec<f64>, UltralightError> {
    let zoom = u8::try_from(zoom)
        .map_err(|_| UltralightError::Message("zoom вне диапазона 0..=255".into()))?;
    let points: Vec<(f64, f64)> = track_points.into_iter().map(|p| (p.lat, p.lon)).collect();
    let provider = ForeignTileProvider { fetcher };
    let profile = elevations_along_points(&provider, &points, zoom)?;
    Ok(profile)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DemTileCoord {
    pub z: i32,
    pub x: i32,
    pub y: i32,
}

/// Список DEM-тайлов Terrarium, нужных для коридора вокруг трека (для скачивания).
#[uniffi::export]
pub fn list_dem_tiles(
    track_points: Vec<TrackCoordinate>,
    buffer_m: f64,
    min_zoom: i32,
    max_zoom: i32,
) -> Result<Vec<DemTileCoord>, UltralightError> {
    let min_zoom = u8::try_from(min_zoom)
        .map_err(|_| UltralightError::Message("min_zoom вне диапазона 0..=255".into()))?;
    let max_zoom = u8::try_from(max_zoom)
        .map_err(|_| UltralightError::Message("max_zoom вне диапазона 0..=255".into()))?;
    let points: Vec<(f64, f64)> = track_points.into_iter().map(|p| (p.lat, p.lon)).collect();
    Ok(tiles_for_corridor(&points, buffer_m, min_zoom, max_zoom)
        .into_iter()
        .map(|(z, x, y)| DemTileCoord {
            z: z as i32,
            x: x as i32,
            y: y as i32,
        })
        .collect())
}

// ---------------------------------------------------------------------------
// Горизонт и астрономия (фоторежим)
// ---------------------------------------------------------------------------

/// Профиль горизонта по азимутам (0°, 360°/N, …): угол места рельефа в градусах,
/// NaN — для направлений без данных DEM. Блокирующий вызов (чтение и декодирование тайлов).
#[uniffi::export]
pub fn compute_horizon(
    fetcher: Arc<dyn DemTileFetcher>,
    lat: f64,
    lon: f64,
    observer_height_m: f64,
    max_distance_m: f64,
    azimuth_count: i32,
    zoom: i32,
) -> Result<Vec<f64>, UltralightError> {
    let count = usize::try_from(azimuth_count)
        .map_err(|_| UltralightError::Message("azimuth_count должен быть > 0".into()))?;
    if count == 0 {
        return Ok(Vec::new());
    }
    let zoom = u8::try_from(zoom)
        .map_err(|_| UltralightError::Message("zoom вне диапазона 0..=255".into()))?;
    let provider = ForeignTileProvider { fetcher };
    let profile = horizon_profile(
        &provider,
        lat,
        lon,
        observer_height_m,
        max_distance_m,
        count,
        zoom,
    )?;
    Ok(profile)
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SkyStateFfi {
    pub sun_altitude_deg: f64,
    pub sun_azimuth_deg: f64,
    pub moon_altitude_deg: f64,
    pub moon_azimuth_deg: f64,
    pub moon_illumination: f64,
    pub milky_way_altitude_deg: f64,
    pub milky_way_azimuth_deg: f64,
    /// Точки линии галактического экватора (Млечного Пути) в горизонтальных координатах.
    pub milky_way_band: Vec<MilkyWayBandPointFfi>,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct MilkyWayBandPointFfi {
    pub azimuth_deg: f64,
    pub altitude_deg: f64,
}

impl From<MilkyWayBandPoint> for MilkyWayBandPointFfi {
    fn from(p: MilkyWayBandPoint) -> Self {
        Self {
            azimuth_deg: p.azimuth_deg,
            altitude_deg: p.altitude_deg,
        }
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct SkyEventsFfi {
    pub sunrise: Option<f64>,
    pub sunset: Option<f64>,
    pub civil_dawn: Option<f64>,
    pub civil_dusk: Option<f64>,
    pub nautical_dawn: Option<f64>,
    pub nautical_dusk: Option<f64>,
    pub astronomical_dawn: Option<f64>,
    pub astronomical_dusk: Option<f64>,
    pub solar_noon: Option<f64>,
    pub moonrise: Option<f64>,
    pub moonset: Option<f64>,
    pub golden_morning_start: Option<f64>,
    pub golden_morning_end: Option<f64>,
    pub golden_evening_start: Option<f64>,
    pub golden_evening_end: Option<f64>,
    pub blue_morning_start: Option<f64>,
    pub blue_morning_end: Option<f64>,
    pub blue_evening_start: Option<f64>,
    pub blue_evening_end: Option<f64>,
}

/// Положение Солнца, Луны и центра Млечного Пути на момент `unix_time` (UTC, секунды).
#[uniffi::export]
pub fn sky_state_at(unix_time: f64, lat: f64, lon: f64) -> SkyStateFfi {
    let s = sky_state(unix_time, lat, lon);
    SkyStateFfi {
        sun_altitude_deg: s.sun_altitude_deg,
        sun_azimuth_deg: s.sun_azimuth_deg,
        moon_altitude_deg: s.moon_altitude_deg,
        moon_azimuth_deg: s.moon_azimuth_deg,
        moon_illumination: s.moon_illumination,
        milky_way_altitude_deg: s.milky_way_altitude_deg,
        milky_way_azimuth_deg: s.milky_way_azimuth_deg,
        milky_way_band: s.milky_way_band.into_iter().map(Into::into).collect(),
    }
}

/// События (восходы/закаты, сумерки, полдень) в окне [start_unix, end_unix] (UTC, секунды).
#[uniffi::export]
pub fn sky_events_between(lat: f64, lon: f64, start_unix: f64, end_unix: f64) -> SkyEventsFfi {
    let e = sky_events(lat, lon, start_unix, end_unix);
    SkyEventsFfi {
        sunrise: e.sunrise,
        sunset: e.sunset,
        civil_dawn: e.civil_dawn,
        civil_dusk: e.civil_dusk,
        nautical_dawn: e.nautical_dawn,
        nautical_dusk: e.nautical_dusk,
        astronomical_dawn: e.astronomical_dawn,
        astronomical_dusk: e.astronomical_dusk,
        solar_noon: e.solar_noon,
        moonrise: e.moonrise,
        moonset: e.moonset,
        golden_morning_start: e.golden_morning_start,
        golden_morning_end: e.golden_morning_end,
        golden_evening_start: e.golden_evening_start,
        golden_evening_end: e.golden_evening_end,
        blue_morning_start: e.blue_morning_start,
        blue_morning_end: e.blue_morning_end,
        blue_evening_start: e.blue_evening_start,
        blue_evening_end: e.blue_evening_end,
    }
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct DsoPositionFfi {
    pub id: String,
    /// Код типа OpenNGC: G, OCl, GCl, PN, HII, Neb, SNR, ...
    pub kind: String,
    pub common_name: String,
    /// Сокращение созвездия по IAU (And, Ori, Tau, ...).
    pub constellation: String,
    /// Русское название созвездия («Андромеда», «Орион», ...).
    pub constellation_ru: String,
    pub magnitude: f64,
    pub altitude_deg: f64,
    pub azimuth_deg: f64,
}

/// Горизонтальные координаты всех объектов каталога DSO (391 шт.) на момент unix_time.
#[uniffi::export]
pub fn dso_positions_at(unix_time: f64, lat: f64, lon: f64) -> Vec<DsoPositionFfi> {
    let jd = julian_day(unix_time);
    let catalog = dso_catalog();
    dso_positions(jd, lat, lon)
        .into_iter()
        .map(|p| {
            let dso = &catalog[p.index];
            DsoPositionFfi {
                id: dso.id.clone(),
                kind: dso.kind.clone(),
                common_name: dso.common_name.clone(),
                constellation: dso.constellation.clone(),
                constellation_ru: constellation_ru(&dso.constellation).to_string(),
                magnitude: dso.mag,
                altitude_deg: p.altitude_deg,
                azimuth_deg: p.azimuth_deg,
            }
        })
        .collect()
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ConstellationLineFfi {
    pub constellation: String,
    pub a_altitude_deg: f64,
    pub a_azimuth_deg: f64,
    pub b_altitude_deg: f64,
    pub b_azimuth_deg: f64,
}

/// Отрезки минимальных фигур созвездий в горизонтальных координатах на момент unix_time.
#[uniffi::export]
pub fn constellation_lines_at(unix_time: f64, lat: f64, lon: f64) -> Vec<ConstellationLineFfi> {
    let jd = julian_day(unix_time);
    constellation_lines()
        .iter()
        .map(|s| {
            let (a_alt, a_az) = equatorial_to_horizontal(s.a, lat, lon, jd);
            let (b_alt, b_az) = equatorial_to_horizontal(s.b, lat, lon, jd);
            ConstellationLineFfi {
                constellation: s.constellation.clone(),
                a_altitude_deg: a_alt,
                a_azimuth_deg: a_az,
                b_altitude_deg: b_alt,
                b_azimuth_deg: b_az,
            }
        })
        .collect()
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct BrightStarFfi {
    pub constellation: String,
    pub name: String,
    pub magnitude: f64,
    pub altitude_deg: f64,
    pub azimuth_deg: f64,
}

/// Ярчайшие звёзды 88 созвездий в горизонтальных координатах на момент unix_time.
#[uniffi::export]
pub fn brightest_stars_at(unix_time: f64, lat: f64, lon: f64) -> Vec<BrightStarFfi> {
    let jd = julian_day(unix_time);
    brightest_stars()
        .iter()
        .map(|s| {
            let (alt, az) = equatorial_to_horizontal(s.eq, lat, lon, jd);
            BrightStarFfi {
                constellation: s.constellation.clone(),
                name: s.name.clone(),
                magnitude: s.mag,
                altitude_deg: alt,
                azimuth_deg: az,
            }
        })
        .collect()
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct PlanetFfi {
    pub id: String,
    pub name_ru: String,
    pub symbol: String,
    pub altitude_deg: f64,
    pub azimuth_deg: f64,
}

/// Горизонтальные координаты семи планет (Меркурий … Нептун) на момент unix_time.
#[uniffi::export]
pub fn planets_at(unix_time: f64, lat: f64, lon: f64) -> Vec<PlanetFfi> {
    let jd = julian_day(unix_time);
    planet_positions(jd, lat, lon)
        .into_iter()
        .map(|p| PlanetFfi {
            id: p.id.to_string(),
            name_ru: p.name_ru.to_string(),
            symbol: p.symbol.to_string(),
            altitude_deg: p.altitude_deg,
            azimuth_deg: p.azimuth_deg,
        })
        .collect()
}

// ---------------------------------------------------------------------------
// Следование по треку (навигация)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrackProgressFfi {
    pub distance_to_track_m: f64,
    pub along_track_m: f64,
    pub total_length_m: f64,
    pub remaining_m: f64,
    pub nearest_lat: f64,
    pub nearest_lon: f64,
}

/// Проекция точки (lat, lon) на трек: расстояние до трека, пройденный и оставшийся путь.
#[uniffi::export]
pub fn follow_track(
    track_points: Vec<TrackCoordinate>,
    lat: f64,
    lon: f64,
) -> Result<TrackProgressFfi, UltralightError> {
    if track_points.is_empty() {
        return Err(UltralightError::Message("в треке нет точек".into()));
    }
    let points: Vec<TrackPoint> = track_points
        .into_iter()
        .map(|p| TrackPoint {
            lat: p.lat,
            lon: p.lon,
            ele_m: None,
        })
        .collect();
    let track = Track {
        name: None,
        segments: vec![points],
    };
    let progress = core_follow_track(LatLon { lat, lon }, &track)
        .ok_or_else(|| UltralightError::Message("не удалось спроецировать точку на трек".into()))?;
    Ok(TrackProgressFfi {
        distance_to_track_m: progress.distance_to_track_m,
        along_track_m: progress.along_track_m,
        total_length_m: progress.total_length_m,
        remaining_m: progress.remaining_m,
        nearest_lat: progress.nearest_lat,
        nearest_lon: progress.nearest_lon,
    })
}
