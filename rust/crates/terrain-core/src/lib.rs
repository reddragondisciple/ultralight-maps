//! Работа с DEM: декодирование тайлов Terrarium (AWS Terrain Tiles) и выборка высот.
//!
//! Крейт не зависит от платформы: источник PNG-байтов тайлов передаётся через
//! [`TileBytesProvider`] (в Android это assets/filesDir, в тестах — память).

use std::collections::{BTreeSet, HashMap};
use std::io::Cursor;

pub const TILE_SIZE: usize = 256;
/// Средний радиус Земли, м.
pub const EARTH_RADIUS_M: f64 = 6_371_000.0;
/// Эффективный радиус с учётом стандартной рефракции (k≈0.14): R * 7/6.
pub const REFRACTION_EFFECTIVE_RADIUS_M: f64 = EARTH_RADIUS_M * 7.0 / 6.0;

#[derive(Debug, thiserror::Error)]
pub enum TerrainError {
    #[error("DEM tile decode error: {0}")]
    Decode(String),
    #[error("DEM tile z{z} {x}/{y} is missing")]
    MissingTile { z: u8, x: u32, y: u32 },
    #[error("DEM tile provider error: {0}")]
    Provider(String),
}

/// Источник PNG-байтов тайлов Terrarium.
pub trait TileBytesProvider {
    /// Вернуть PNG-байты тайла или `None`, если тайла нет.
    fn load_tile(&self, z: u8, x: u32, y: u32) -> Result<Option<Vec<u8>>, String>;
}

/// Декодирует RGB/RGBA PNG тайла Terrarium в массив высот (256×256, метры).
/// Формула Terrarium: elevation = R * 256 + G + B / 256 - 32768.
pub fn decode_terrarium_png(bytes: &[u8]) -> Result<Vec<f32>, TerrainError> {
    let mut decoder = png::Decoder::new(Cursor::new(bytes));
    decoder.set_transformations(png::Transformations::EXPAND | png::Transformations::STRIP_16);
    let mut reader = decoder
        .read_info()
        .map_err(|e| TerrainError::Decode(e.to_string()))?;
    let mut buf = vec![0u8; reader.output_buffer_size()];
    let info = reader
        .next_frame(&mut buf)
        .map_err(|e| TerrainError::Decode(e.to_string()))?;
    if info.width as usize != TILE_SIZE || info.height as usize != TILE_SIZE {
        return Err(TerrainError::Decode(format!(
            "tile is {}x{}, expected {TILE_SIZE}x{TILE_SIZE}",
            info.width, info.height
        )));
    }
    let channels = match info.color_type {
        png::ColorType::Rgb => 3,
        png::ColorType::Rgba => 4,
        other => {
            return Err(TerrainError::Decode(format!(
                "unsupported color type {other:?}"
            )))
        }
    };
    let data = &buf[..info.buffer_size()];
    let mut out = Vec::with_capacity(TILE_SIZE * TILE_SIZE);
    for px in data.chunks_exact(channels) {
        let r = px[0] as f32;
        let g = px[1] as f32;
        let b = px[2] as f32;
        out.push(r * 256.0 + g + b / 256.0 - 32768.0);
    }
    Ok(out)
}

/// (lat, lon, z) -> (tile x, tile y, дробные пиксельные координаты внутри тайла 256×256).
pub fn lat_lon_to_tile_pixel(lat: f64, lon: f64, z: u8) -> (u32, u32, f64, f64) {
    let n = (1u32 << z) as f64;
    let xf = (lon + 180.0) / 360.0 * n;
    let lat_rad = lat.to_radians();
    let yf = (1.0 - (lat_rad.tan() + 1.0 / lat_rad.cos()).ln() / std::f64::consts::PI) / 2.0 * n;
    let max = n as i64 - 1;
    let x = (xf.floor() as i64).clamp(0, max) as u32;
    let y = (yf.floor() as i64).clamp(0, max) as u32;
    (
        x,
        y,
        (xf - x as f64) * TILE_SIZE as f64,
        (yf - y as f64) * TILE_SIZE as f64,
    )
}

/// Билинейная выборка высоты в пикселе (fx, fy) тайла 256×256.
/// На краях тайла координаты прижимаются к последнему пикселю.
pub fn sample_bilinear(tile: &[f32], fx: f64, fy: f64) -> f64 {
    let x0 = (fx.floor() as isize).clamp(0, TILE_SIZE as isize - 1) as usize;
    let y0 = (fy.floor() as isize).clamp(0, TILE_SIZE as isize - 1) as usize;
    let x1 = (x0 + 1).min(TILE_SIZE - 1);
    let y1 = (y0 + 1).min(TILE_SIZE - 1);
    let tx = (fx - x0 as f64).clamp(0.0, 1.0);
    let ty = (fy - y0 as f64).clamp(0.0, 1.0);
    let v00 = tile[y0 * TILE_SIZE + x0] as f64;
    let v10 = tile[y0 * TILE_SIZE + x1] as f64;
    let v01 = tile[y1 * TILE_SIZE + x0] as f64;
    let v11 = tile[y1 * TILE_SIZE + x1] as f64;
    let top = v00 * (1.0 - tx) + v10 * tx;
    let bottom = v01 * (1.0 - tx) + v11 * tx;
    top * (1.0 - ty) + bottom * ty
}

/// Тайлы Terrarium (z, x, y), покрывающие коридор вокруг точек трека.
/// Результат отсортирован и без дублей.
pub fn tiles_for_corridor(
    points: &[(f64, f64)],
    buffer_m: f64,
    min_zoom: u8,
    max_zoom: u8,
) -> Vec<(u8, u32, u32)> {
    let mut set = BTreeSet::new();
    for z in min_zoom..=max_zoom {
        for &(lat, lon) in points {
            let dlat = buffer_m / 110_540.0;
            let dlon = buffer_m / (111_320.0 * lat.to_radians().cos().max(0.01));
            let (x_a, y_a, _, _) = lat_lon_to_tile_pixel(lat - dlat, lon - dlon, z);
            let (x_b, y_b, _, _) = lat_lon_to_tile_pixel(lat + dlat, lon + dlon, z);
            for x in x_a.min(x_b)..=x_a.max(x_b) {
                for y in y_a.min(y_b)..=y_a.max(y_b) {
                    set.insert((z, x, y));
                }
            }
        }
    }
    set.into_iter().collect()
}

/// Высоты DEM в точках трека (в том же порядке). Тайлы декодируются один раз и кэшируются.
pub fn elevations_along_points(
    provider: &dyn TileBytesProvider,
    points: &[(f64, f64)],
    zoom: u8,
) -> Result<Vec<f64>, TerrainError> {
    let mut cache: HashMap<(u32, u32), Vec<f32>> = HashMap::new();
    let mut out = Vec::with_capacity(points.len());
    for &(lat, lon) in points {
        let (x, y, fx, fy) = lat_lon_to_tile_pixel(lat, lon, zoom);
        if let std::collections::hash_map::Entry::Vacant(entry) = cache.entry((x, y)) {
            let bytes = provider
                .load_tile(zoom, x, y)
                .map_err(TerrainError::Provider)?
                .ok_or(TerrainError::MissingTile { z: zoom, x, y })?;
            entry.insert(decode_terrarium_png(&bytes)?);
        }
        out.push(sample_bilinear(&cache[&(x, y)], fx, fy));
    }
    Ok(out)
}

/// Точка на расстоянии `distance_m` по азимуту `azimuth_deg` (от севера по часовой).
pub fn destination_point(
    lat_deg: f64,
    lon_deg: f64,
    azimuth_deg: f64,
    distance_m: f64,
) -> (f64, f64) {
    let lat1 = lat_deg.to_radians();
    let lon1 = lon_deg.to_radians();
    let az = azimuth_deg.to_radians();
    let ang = distance_m / EARTH_RADIUS_M;
    let lat2 = (lat1.sin() * ang.cos() + lat1.cos() * ang.sin() * az.cos())
        .clamp(-1.0, 1.0)
        .asin();
    let lon2 =
        lon1 + (az.sin() * ang.sin() * lat1.cos()).atan2(ang.cos() - lat1.sin() * lat2.sin());
    (lat2.to_degrees(), lon2.to_degrees())
}

fn elevation_at_cached(
    provider: &dyn TileBytesProvider,
    cache: &mut HashMap<(u32, u32), Option<Vec<f32>>>,
    lat: f64,
    lon: f64,
    zoom: u8,
) -> Result<Option<f64>, TerrainError> {
    let (x, y, fx, fy) = lat_lon_to_tile_pixel(lat, lon, zoom);
    if let std::collections::hash_map::Entry::Vacant(entry) = cache.entry((x, y)) {
        let loaded = match provider.load_tile(zoom, x, y) {
            Ok(Some(bytes)) => Some(decode_terrarium_png(&bytes)?),
            Ok(None) => None,
            Err(e) => return Err(TerrainError::Provider(e)),
        };
        entry.insert(loaded);
    }
    Ok(cache
        .get(&(x, y))
        .and_then(|tile| tile.as_ref())
        .map(|tile| sample_bilinear(tile, fx, fy)))
}

/// Профиль горизонта по азимутам: для каждого из `azimuth_count` направлений
/// (0°, 360°/N, 2·360°/N, …) возвращается максимальный угол места рельефа в градусах.
/// Учитываются кривизна Земли и стандартная рефракция; высота наблюдателя —
/// `observer_height_m` над поверхностью DEM. Лучи, для которых нет ни одного тайла DEM,
/// получают `NaN`.
#[allow(clippy::too_many_arguments)]
pub fn horizon_profile(
    provider: &dyn TileBytesProvider,
    lat_deg: f64,
    lon_deg: f64,
    observer_height_m: f64,
    max_distance_m: f64,
    azimuth_count: usize,
    zoom: u8,
) -> Result<Vec<f64>, TerrainError> {
    if azimuth_count == 0 {
        return Ok(Vec::new());
    }
    let mut cache: HashMap<(u32, u32), Option<Vec<f32>>> = HashMap::new();
    let observer_ground = match elevation_at_cached(provider, &mut cache, lat_deg, lon_deg, zoom)? {
        Some(e) => e,
        None => {
            let (x, y, _, _) = lat_lon_to_tile_pixel(lat_deg, lon_deg, zoom);
            return Err(TerrainError::MissingTile { z: zoom, x, y });
        }
    };
    let observer_elev = observer_ground + observer_height_m;

    let mut distances = Vec::new();
    let mut d = 30.0_f64;
    while d <= max_distance_m {
        distances.push(d);
        d += if d < 2000.0 {
            30.0
        } else if d < 8000.0 {
            75.0
        } else {
            200.0
        };
    }

    let mut out = Vec::with_capacity(azimuth_count);
    for i in 0..azimuth_count {
        let az = 360.0 * i as f64 / azimuth_count as f64;
        let mut best = f64::NEG_INFINITY;
        let mut has_data = false;
        for &dist in &distances {
            let (lat, lon) = destination_point(lat_deg, lon_deg, az, dist);
            if let Some(elev) = elevation_at_cached(provider, &mut cache, lat, lon, zoom)? {
                has_data = true;
                let drop = dist * dist / (2.0 * REFRACTION_EFFECTIVE_RADIUS_M);
                let angle = ((elev - observer_elev - drop) / dist).atan().to_degrees();
                if angle > best {
                    best = angle;
                }
            }
        }
        out.push(if has_data { best } else { f64::NAN });
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor as IoCursor;
    use std::sync::Mutex;

    fn encode_terrarium(elevations: &[f32]) -> Vec<u8> {
        assert_eq!(elevations.len(), TILE_SIZE * TILE_SIZE);
        let mut rgb = Vec::with_capacity(elevations.len() * 3);
        for &e in elevations {
            let v = (e + 32768.0).round().clamp(0.0, 65535.0) as u32;
            rgb.push((v >> 8) as u8);
            rgb.push((v & 0xff) as u8);
            rgb.push(0u8);
        }
        let mut out = Vec::new();
        {
            let mut enc =
                png::Encoder::new(IoCursor::new(&mut out), TILE_SIZE as u32, TILE_SIZE as u32);
            enc.set_color(png::ColorType::Rgb);
            enc.set_depth(png::BitDepth::Eight);
            let mut writer = enc.write_header().unwrap();
            writer.write_image_data(&rgb).unwrap();
        }
        out
    }

    struct OneTile {
        png: Vec<u8>,
        requests: Mutex<Vec<(u8, u32, u32)>>,
    }

    impl TileBytesProvider for OneTile {
        fn load_tile(&self, z: u8, x: u32, y: u32) -> Result<Option<Vec<u8>>, String> {
            self.requests.lock().unwrap().push((z, x, y));
            Ok(Some(self.png.clone()))
        }
    }

    #[test]
    fn decodes_terrarium_and_samples_bilinear() {
        // Горизонтальный градиент высот 100..600 м по X.
        let mut eles = vec![0f32; TILE_SIZE * TILE_SIZE];
        for y in 0..TILE_SIZE {
            for x in 0..TILE_SIZE {
                eles[y * TILE_SIZE + x] = 100.0 + 500.0 * x as f32 / (TILE_SIZE as f32 - 1.0);
            }
        }
        let png = encode_terrarium(&eles);
        let decoded = decode_terrarium_png(&png).unwrap();
        assert!((decoded[0] - 100.0).abs() <= 0.01);
        assert!((sample_bilinear(&decoded, 127.5, 10.0) - (100.0 + 250.0)).abs() < 1.0);
        assert!((sample_bilinear(&decoded, 0.0, 0.0) - 100.0).abs() <= 0.01);
    }

    #[test]
    fn elevations_along_points_caches_tiles() {
        let png = encode_terrarium(&vec![1234.0f32; TILE_SIZE * TILE_SIZE]);
        let provider = OneTile {
            png,
            requests: Mutex::new(Vec::new()),
        };
        let pts = [(43.66, 40.32), (43.6601, 40.3201), (43.6602, 40.3202)];
        let eles = elevations_along_points(&provider, &pts, 12).unwrap();
        assert_eq!(eles.len(), 3);
        assert!(eles.iter().all(|e| (e - 1234.0).abs() <= 0.01));
        assert_eq!(provider.requests.lock().unwrap().len(), 1);
    }

    #[test]
    fn missing_tile_is_reported() {
        struct NoTiles;
        impl TileBytesProvider for NoTiles {
            fn load_tile(&self, _z: u8, _x: u32, _y: u32) -> Result<Option<Vec<u8>>, String> {
                Ok(None)
            }
        }
        let err = elevations_along_points(&NoTiles, &[(43.66, 40.32)], 12).unwrap_err();
        assert!(matches!(err, TerrainError::MissingTile { z: 12, .. }));
    }

    #[test]
    fn corridor_tiles_are_sorted_unique_and_cover_point() {
        let tiles = tiles_for_corridor(&[(43.66, 40.32)], 5000.0, 9, 12);
        assert!(!tiles.is_empty());
        assert!(tiles.windows(2).all(|w| w[0] < w[1]));
        // На каждом зуме тайл точки входит в набор, и тайлов не больше 9.
        for z in 9..=12u8 {
            let (x, y, _, _) = lat_lon_to_tile_pixel(43.66, 40.32, z);
            assert!(tiles.contains(&(z, x, y)));
            let count = tiles.iter().filter(|t| t.0 == z).count();
            assert!((1..=9).contains(&count), "z{z}: {count}");
        }
    }

    #[test]
    fn tile_pixel_coordinates_are_consistent() {
        let (x, y, fx, fy) = lat_lon_to_tile_pixel(43.66, 40.32, 12);
        assert_eq!((x, y), (2506, 1494));
        assert!((0.0..256.0).contains(&fx) && (0.0..256.0).contains(&fy));
    }

    #[test]
    fn horizon_flat_terrain_is_slightly_below_zero() {
        let png = encode_terrarium(&vec![1000.0f32; TILE_SIZE * TILE_SIZE]);
        let provider = OneTile {
            png,
            requests: Mutex::new(Vec::new()),
        };
        let h = horizon_profile(&provider, 43.66, 40.32, 1.7, 20_000.0, 72, 12).unwrap();
        assert_eq!(h.len(), 72);
        for v in h {
            assert!(v < 0.0 && v > -0.5, "flat horizon {v}");
        }
    }

    #[test]
    fn horizon_sees_ridge_to_north() {
        // Ровная поверхность 1000 м, к северу от наблюдателя (вверх по тайлу) — гряда 1600 м.
        let mut eles = vec![1000.0f32; TILE_SIZE * TILE_SIZE];
        let (_, _, _, fy_obs) = lat_lon_to_tile_pixel(43.66, 40.32, 12);
        let y_center = fy_obs as usize;
        for y in (y_center.saturating_sub(30))..(y_center.saturating_sub(12)) {
            for x in 0..TILE_SIZE {
                eles[y * TILE_SIZE + x] = 1600.0;
            }
        }
        let png = encode_terrarium(&eles);
        let provider = OneTile {
            png,
            requests: Mutex::new(Vec::new()),
        };
        let h = horizon_profile(&provider, 43.66, 40.32, 1.7, 5000.0, 72, 12).unwrap();
        // Азимут 0° (север) — гряда рядом; юг (индекс 36) — плоско.
        assert!(h[0] > 10.0, "north horizon {}", h[0]);
        assert!(h[36] < 0.0, "south horizon {}", h[36]);
    }

    #[test]
    fn destination_point_moves_north_and_east() {
        let (lat_n, lon_n) = destination_point(43.66, 40.32, 0.0, 1000.0);
        assert!(lat_n > 43.6689 && lat_n < 43.6691);
        assert!((lon_n - 40.32).abs() < 1e-6);
        let (lat_e, lon_e) = destination_point(43.66, 40.32, 90.0, 1000.0);
        assert!((lat_e - 43.66).abs() < 1e-6);
        assert!(lon_e > 40.3315 && lon_e < 40.3335, "lon_e {lon_e}");
    }
}
