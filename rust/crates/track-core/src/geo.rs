//! Базовая геометрия на сфере и локальной плоскости.
//!
//! Всё ядро намеренно не зависит от Android: эти же функции будут
//! использоваться на iOS и в настольных инструментах.

use serde::Serialize;

/// Средний радиус Земли, м (как в IUGG / geo crates).
pub const EARTH_RADIUS_M: f64 = 6_371_008.8;

#[derive(Debug, Clone, Copy, PartialEq, Serialize)]
pub struct LatLon {
    pub lat: f64,
    pub lon: f64,
}

/// Расстояние по большому кругу (формула гаверсинусов), метры.
pub fn haversine_m(a: LatLon, b: LatLon) -> f64 {
    let lat1 = a.lat.to_radians();
    let lat2 = b.lat.to_radians();
    let dlat = lat2 - lat1;
    let dlon = (b.lon - a.lon).to_radians();
    let h = (dlat / 2.0).sin().powi(2) + lat1.cos() * lat2.cos() * (dlon / 2.0).sin().powi(2);
    2.0 * EARTH_RADIUS_M * h.sqrt().min(1.0).asin()
}

/// Локальная равнопромежуточная проекция относительно `origin`:
/// x — на восток, y — на север, метры. Годится для расстояний в
/// пределах десятков километров вокруг `origin`.
pub fn local_xy_m(origin: LatLon, p: LatLon) -> (f64, f64) {
    let lat0 = origin.lat.to_radians();
    let x = (p.lon - origin.lon).to_radians() * lat0.cos() * EARTH_RADIUS_M;
    let y = (p.lat - origin.lat).to_radians() * EARTH_RADIUS_M;
    (x, y)
}

/// Расстояние от точки `p` до отрезка `a`—`b` (в метрах).
/// Отрезок проецируется в локальную плоскость с центром в `p`.
pub fn point_to_segment_distance_m(p: LatLon, a: LatLon, b: LatLon) -> f64 {
    let (ax, ay) = local_xy_m(p, a);
    let (bx, by) = local_xy_m(p, b);
    let (dx, dy) = (bx - ax, by - ay);
    let len2 = dx * dx + dy * dy;
    let t = if len2 == 0.0 {
        0.0
    } else {
        (-(ax * dx + ay * dy) / len2).clamp(0.0, 1.0)
    };
    let cx = ax + t * dx;
    let cy = ay + t * dy;
    (cx * cx + cy * cy).sqrt()
}

/// Прямоугольник в градусах.
#[derive(Debug, Clone, Copy, PartialEq, Serialize)]
pub struct Bounds {
    pub min_lat: f64,
    pub min_lon: f64,
    pub max_lat: f64,
    pub max_lon: f64,
}

impl Bounds {
    pub fn center(&self) -> LatLon {
        LatLon {
            lat: (self.min_lat + self.max_lat) / 2.0,
            lon: (self.min_lon + self.max_lon) / 2.0,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn approx(a: f64, b: f64, eps: f64) {
        assert!((a - b).abs() <= eps, "{a} != {b} (eps {eps})");
    }

    #[test]
    fn haversine_one_degree_of_latitude() {
        let d = haversine_m(LatLon { lat: 0.0, lon: 0.0 }, LatLon { lat: 1.0, lon: 0.0 });
        approx(d, 111_195.08, 1.0);
    }

    #[test]
    fn distance_to_segment_perpendicular_and_endpoints() {
        // Отрезок — вертикаль на lon=0.001 от lat=-0.001 до lat=+0.001.
        let a = LatLon {
            lat: -0.001,
            lon: 0.001,
        };
        let b = LatLon {
            lat: 0.001,
            lon: 0.001,
        };
        // Перпендикуляр из начала координат падает внутрь отрезка.
        let d = point_to_segment_distance_m(LatLon { lat: 0.0, lon: 0.0 }, a, b);
        approx(d, 111.195, 0.5);
        // Точка севернее отрезка: проекция вне отрезка -> ближайший конец b.
        let north = LatLon {
            lat: 0.01,
            lon: 0.001,
        };
        let d_north = point_to_segment_distance_m(north, a, b);
        let d_end = haversine_m(north, b);
        approx(d_north, d_end, 0.5);
    }

    #[test]
    fn distance_to_degenerate_segment_is_point_distance() {
        let p = LatLon {
            lat: 43.6,
            lon: 40.3,
        };
        let a = LatLon {
            lat: 43.61,
            lon: 40.31,
        };
        // Локальная проекция отличается от гаверсинуса на сантиметры.
        approx(point_to_segment_distance_m(p, a, a), haversine_m(p, a), 0.1);
    }
}
