//! Выбор тайлов для области: коридор вокруг трека, точка с буфером.

use std::collections::BTreeSet;

/// Координаты тайла Web Mercator (XYZ).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct TileCoord {
    pub z: u8,
    pub x: u32,
    pub y: u32,
}

/// Тайл, содержащий точку (lat, lon) на зуме z.
pub fn tile_for_lat_lon(lat: f64, lon: f64, z: u8) -> (u32, u32) {
    let n = 1u64 << z;
    let x = (((lon + 180.0) / 360.0) * n as f64).floor() as i64;
    let lat_rad = lat.to_radians();
    let y = ((1.0 - (lat_rad.tan() + 1.0 / lat_rad.cos()).ln() / std::f64::consts::PI) / 2.0
        * n as f64)
        .floor() as i64;
    let max = n as i64 - 1;
    (x.clamp(0, max) as u32, y.clamp(0, max) as u32)
}

/// Все тайлы зума z, пересекающие квадрат со стороной 2*buffer_m вокруг точки.
/// Аппроксимация достаточна для выбора области с запасом.
pub fn tiles_around_point(lat: f64, lon: f64, buffer_m: f64, z: u8) -> Vec<(u32, u32)> {
    let dlat = buffer_m / 110_540.0;
    let dlon = buffer_m / (111_320.0 * lat.to_radians().cos().max(0.01));
    let (x0, y0) = tile_for_lat_lon(lat - dlat, lon - dlon, z);
    let (x1, y1) = tile_for_lat_lon(lat + dlat, lon + dlon, z);
    let (xa, xb) = (x0.min(x1), x0.max(x1));
    let (ya, yb) = (y0.min(y1), y0.max(y1));
    let mut out = Vec::with_capacity(((xb - xa + 1) * (yb - ya + 1)) as usize);
    for x in xa..=xb {
        for y in ya..=yb {
            out.push((x, y));
        }
    }
    out
}

/// Тайлы коридора вокруг полилинии трека (буфер в метрах) для зумов min_zoom..=max_zoom.
/// Результат отсортирован и без дублей.
pub fn corridor_tiles(
    points: &[(f64, f64)],
    buffer_m: f64,
    min_zoom: u8,
    max_zoom: u8,
) -> Vec<TileCoord> {
    let mut set: BTreeSet<TileCoord> = BTreeSet::new();
    for z in min_zoom..=max_zoom {
        for &(lat, lon) in points {
            for (x, y) in tiles_around_point(lat, lon, buffer_m, z) {
                set.insert(TileCoord { z, x, y });
            }
        }
    }
    set.into_iter().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tile_for_known_point() {
        // 43.66 N, 40.32 E -> z12 2506/1494 (см. спайк M0).
        assert_eq!(tile_for_lat_lon(43.66, 40.32, 12), (2506, 1494));
        assert_eq!(tile_for_lat_lon(0.0, 0.0, 0), (0, 0));
    }

    #[test]
    fn corridor_is_sorted_unique_and_contains_track_tiles() {
        let pts = [(43.6288, 40.2962), (43.6033, 40.6077)];
        let tiles = corridor_tiles(&pts, 5000.0, 12, 15);
        assert!(!tiles.is_empty());
        assert!(
            tiles.windows(2).all(|w| w[0] < w[1]),
            "must be sorted/unique"
        );
        for &(lat, lon) in &pts {
            for z in 12..=15u8 {
                let (x, y) = tile_for_lat_lon(lat, lon, z);
                assert!(tiles.contains(&TileCoord { z, x, y }));
            }
        }
        // На z15 буфер 5 км даёт несколько тайлов вокруг точки.
        let z15 = tiles.iter().filter(|t| t.z == 15).count();
        assert!((4..10000).contains(&z15));
    }

    #[test]
    fn zero_buffer_is_single_tile_per_zoom() {
        let tiles = corridor_tiles(&[(43.66, 40.32)], 0.0, 14, 15);
        assert_eq!(tiles.len(), 2);
    }
}
