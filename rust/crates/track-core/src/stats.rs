//! Метрики трека: длина, границы, набор высоты, расстояния до путевых точек.

use serde::Serialize;

use crate::geo::{haversine_m, point_to_segment_distance_m, Bounds, LatLon};
use crate::model::{Track, Waypoint};

/// Статистика по одному треку.
#[derive(Debug, Clone, Serialize)]
pub struct TrackStats {
    pub name: Option<String>,
    pub segments: usize,
    pub points: usize,
    /// Сумма расстояний между соседними точками внутри сегментов.
    pub length_m: f64,
    pub bounds: Option<Bounds>,
    /// Ширина и высота ограничивающего прямоугольника в метрах
    /// (ширина — по средней широте).
    pub width_m: f64,
    pub height_m: f64,
    pub ele_min_m: Option<f64>,
    pub ele_max_m: Option<f64>,
    /// Сырой набор высоты (как в GPX, без фильтрации шума).
    pub elevation_gain_raw_m: f64,
    /// Набор/сброс после центрированного скользящего среднего по высоте.
    pub elevation_gain_smoothed_m: f64,
    pub elevation_loss_smoothed_m: f64,
    /// Окно сглаживания в точках (1 = без сглаживания).
    pub smoothing_window: usize,
}

/// Путевая точка и расстояние от неё до ближайшей точки трека.
#[derive(Debug, Clone, Serialize)]
pub struct WaypointDistance {
    pub name: Option<String>,
    pub lat: f64,
    pub lon: f64,
    pub ele_m: Option<f64>,
    pub distance_to_track_m: f64,
}

/// Центрированное скользящее среднее. Окно обрезается по краям массива.
pub fn moving_average(values: &[f64], window: usize) -> Vec<f64> {
    if window <= 1 || values.is_empty() {
        return values.to_vec();
    }
    let half = window / 2;
    values
        .iter()
        .enumerate()
        .map(|(i, _)| {
            let lo = i.saturating_sub(half);
            let hi = (i + half + 1).min(values.len());
            values[lo..hi].iter().sum::<f64>() / (hi - lo) as f64
        })
        .collect()
}

fn segment_gain_loss(eles: &[f64], smoothing_window: usize) -> (f64, f64) {
    let smoothed = moving_average(eles, smoothing_window);
    let mut gain = 0.0;
    let mut loss = 0.0;
    for pair in smoothed.windows(2) {
        let d = pair[1] - pair[0];
        if d > 0.0 {
            gain += d;
        } else {
            loss -= d;
        }
    }
    (gain, loss)
}

pub fn track_stats(track: &Track, smoothing_window: usize) -> TrackStats {
    let smoothing_window = smoothing_window.max(1);
    let points = track.point_count();

    let mut length_m = 0.0;
    let mut ele_min: Option<f64> = None;
    let mut ele_max: Option<f64> = None;
    let mut gain_raw = 0.0;
    let mut gain_smoothed = 0.0;
    let mut loss_smoothed = 0.0;

    let mut min_lat = f64::INFINITY;
    let mut min_lon = f64::INFINITY;
    let mut max_lat = f64::NEG_INFINITY;
    let mut max_lon = f64::NEG_INFINITY;

    for segment in &track.segments {
        for pair in segment.windows(2) {
            length_m += haversine_m(pair[0].latlon(), pair[1].latlon());
        }
        for p in segment {
            min_lat = min_lat.min(p.lat);
            min_lon = min_lon.min(p.lon);
            max_lat = max_lat.max(p.lat);
            max_lon = max_lon.max(p.lon);
            if let Some(e) = p.ele_m {
                ele_min = Some(ele_min.map_or(e, |m| m.min(e)));
                ele_max = Some(ele_max.map_or(e, |m| m.max(e)));
            }
        }
        // Набор высоты считаем только по непрерывным участкам с высотой.
        let mut run: Vec<f64> = Vec::new();
        for p in segment {
            match p.ele_m {
                Some(e) => run.push(e),
                None => {
                    if !run.is_empty() {
                        let (g, l) = segment_gain_loss(&run, smoothing_window);
                        gain_smoothed += g;
                        loss_smoothed += l;
                        run.clear();
                    }
                }
            }
        }
        if !run.is_empty() {
            let (g, l) = segment_gain_loss(&run, smoothing_window);
            gain_smoothed += g;
            loss_smoothed += l;
        }
        for pair in segment.windows(2) {
            if let (Some(a), Some(b)) = (pair[0].ele_m, pair[1].ele_m) {
                if b > a {
                    gain_raw += b - a;
                }
            }
        }
    }

    let (bounds, width_m, height_m) = if points > 0 {
        let b = Bounds {
            min_lat,
            min_lon,
            max_lat,
            max_lon,
        };
        let mid_lat = b.center().lat;
        let width_m = haversine_m(
            LatLon {
                lat: mid_lat,
                lon: min_lon,
            },
            LatLon {
                lat: mid_lat,
                lon: max_lon,
            },
        );
        let height_m = haversine_m(
            LatLon {
                lat: min_lat,
                lon: min_lon,
            },
            LatLon {
                lat: max_lat,
                lon: min_lon,
            },
        );
        (Some(b), width_m, height_m)
    } else {
        (None, 0.0, 0.0)
    };

    TrackStats {
        name: track.name.clone(),
        segments: track.segments.len(),
        points,
        length_m,
        bounds,
        width_m,
        height_m,
        ele_min_m: ele_min,
        ele_max_m: ele_max,
        elevation_gain_raw_m: gain_raw,
        elevation_gain_smoothed_m: gain_smoothed,
        elevation_loss_smoothed_m: loss_smoothed,
        smoothing_window,
    }
}

/// Минимальное расстояние от точки до трека (до ближайшего отрезка или точки).
pub fn distance_point_to_track_m(point: LatLon, track: &Track) -> f64 {
    let mut best = f64::INFINITY;
    for segment in &track.segments {
        match segment.as_slice() {
            [] => {}
            [only] => {
                best = best.min(haversine_m(point, only.latlon()));
            }
            [first, rest @ ..] => {
                let mut prev = first;
                for next in rest {
                    best = best.min(point_to_segment_distance_m(
                        point,
                        prev.latlon(),
                        next.latlon(),
                    ));
                    prev = next;
                }
            }
        }
    }
    best
}

pub fn waypoint_distances(track: &Track, waypoints: &[Waypoint]) -> Vec<WaypointDistance> {
    waypoints
        .iter()
        .map(|w| WaypointDistance {
            name: w.name.clone(),
            lat: w.lat,
            lon: w.lon,
            ele_m: w.ele_m,
            distance_to_track_m: distance_point_to_track_m(w.latlon(), track),
        })
        .collect()
}

/// Положение точки относительно трека: расстояние до трека, пройденный путь по
/// проекции, оставшаяся дистанция и ближайшая точка на треке.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct TrackProgress {
    pub distance_to_track_m: f64,
    pub along_track_m: f64,
    pub total_length_m: f64,
    pub remaining_m: f64,
    pub nearest_lat: f64,
    pub nearest_lon: f64,
}

/// Проекция точки на трек (по всем сегментам) и метрики следования по нему.
/// Для пустого трека возвращает `None`.
pub fn follow_track(point: LatLon, track: &Track) -> Option<TrackProgress> {
    let mut best_dist = f64::INFINITY;
    let mut best_along = 0.0;
    let mut best_lat = 0.0;
    let mut best_lon = 0.0;
    let mut cumulative = 0.0;

    for segment in &track.segments {
        match segment.as_slice() {
            [] => continue,
            [only] => {
                let d = haversine_m(point, only.latlon());
                if d < best_dist {
                    best_dist = d;
                    best_along = cumulative;
                    best_lat = only.lat;
                    best_lon = only.lon;
                }
            }
            [first, rest @ ..] => {
                let mut prev = first;
                for next in rest {
                    let seg_len = haversine_m(prev.latlon(), next.latlon());
                    // Проекция в локальной плоскости с центром в проверяемой точке.
                    let (ax, ay) = crate::geo::local_xy_m(point, prev.latlon());
                    let (bx, by) = crate::geo::local_xy_m(point, next.latlon());
                    let (dx, dy) = (bx - ax, by - ay);
                    let len2 = dx * dx + dy * dy;
                    let t = if len2 == 0.0 {
                        0.0
                    } else {
                        (-(ax * dx + ay * dy) / len2).clamp(0.0, 1.0)
                    };
                    let cx = ax + t * dx;
                    let cy = ay + t * dy;
                    let d = (cx * cx + cy * cy).sqrt();
                    if d < best_dist {
                        best_dist = d;
                        best_along = cumulative + t * seg_len;
                        best_lat = prev.lat + (next.lat - prev.lat) * t;
                        best_lon = prev.lon + (next.lon - prev.lon) * t;
                    }
                    cumulative += seg_len;
                    prev = next;
                }
            }
        }
    }

    if !best_dist.is_finite() {
        return None;
    }
    let total = cumulative;
    Some(TrackProgress {
        distance_to_track_m: best_dist,
        along_track_m: best_along.min(total),
        total_length_m: total,
        remaining_m: (total - best_along).max(0.0),
        nearest_lat: best_lat,
        nearest_lon: best_lon,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::model::TrackPoint;

    fn p(lat: f64, lon: f64, ele: Option<f64>) -> TrackPoint {
        TrackPoint {
            lat,
            lon,
            ele_m: ele,
        }
    }

    #[test]
    fn segment_gap_is_not_counted_in_length_or_gain() {
        let track = Track {
            name: Some("gap".into()),
            segments: vec![
                vec![p(0.0, 0.0, Some(100.0)), p(0.0, 0.001, Some(110.0))],
                vec![p(0.0, 0.010, Some(500.0)), p(0.0, 0.011, Some(490.0))],
            ],
        };
        let s = track_stats(&track, 1);
        assert_eq!(s.points, 4);
        assert_eq!(s.segments, 2);
        assert!((s.length_m - 2.0 * 111.195).abs() < 0.5);
        assert!((s.elevation_gain_raw_m - 10.0).abs() < 1e-9);
        assert!((s.elevation_loss_smoothed_m - 10.0).abs() < 1e-9);
    }

    #[test]
    fn smoothing_reduces_noise_gain() {
        // Пилка +-5 м вокруг 100 м: сырой набор 20 м, после сглаживания окном 5 — заметно меньше.
        let eles = [
            100.0, 105.0, 100.0, 105.0, 100.0, 105.0, 100.0, 105.0, 100.0,
        ];
        let track = Track {
            name: None,
            segments: vec![eles
                .iter()
                .enumerate()
                .map(|(i, e)| p(43.0, 40.0 + i as f64 * 1e-4, Some(*e)))
                .collect()],
        };
        let raw = track_stats(&track, 1);
        let smooth = track_stats(&track, 5);
        assert!((raw.elevation_gain_raw_m - 20.0).abs() < 1e-9);
        assert!(smooth.elevation_gain_smoothed_m > 0.0);
        assert!(smooth.elevation_gain_smoothed_m < raw.elevation_gain_raw_m / 2.0);
        assert!((smooth.elevation_gain_smoothed_m - smooth.elevation_loss_smoothed_m).abs() < 1e-9);
    }

    #[test]
    fn waypoint_distance_uses_nearest_segment() {
        let track = Track {
            name: None,
            segments: vec![vec![p(0.0, 0.0, None), p(0.0, 0.002, None)]],
        };
        let w = Waypoint {
            name: Some("near".into()),
            lat: 0.0005,
            lon: 0.001,
            ele_m: None,
        };
        let d = waypoint_distances(&track, &[w]);
        assert!((d[0].distance_to_track_m - 55.6).abs() < 0.5);
    }

    #[test]
    fn follow_track_projects_onto_segment_and_computes_progress() {
        // Отрезок вдоль экватора длиной ~1111,95 м.
        let track = Track {
            name: None,
            segments: vec![vec![p(0.0, 0.0, None), p(0.0, 0.01, None)]],
        };
        let mid = follow_track(
            LatLon {
                lat: 0.0005,
                lon: 0.005,
            },
            &track,
        )
        .unwrap();
        assert!((mid.total_length_m - 1111.95).abs() < 0.5);
        assert!((mid.distance_to_track_m - 55.6).abs() < 0.5);
        assert!((mid.along_track_m - mid.total_length_m / 2.0).abs() < 1.0);
        assert!((mid.remaining_m - mid.total_length_m / 2.0).abs() < 1.0);
        assert!((mid.nearest_lat - 0.0).abs() < 1e-9);
        assert!((mid.nearest_lon - 0.005).abs() < 1e-6);

        let beyond = follow_track(
            LatLon {
                lat: 0.0,
                lon: 0.02,
            },
            &track,
        )
        .unwrap();
        assert!((beyond.along_track_m - beyond.total_length_m).abs() < 0.01);
        assert!(beyond.remaining_m.abs() < 0.01);
        assert!((beyond.nearest_lon - 0.01).abs() < 1e-9);
    }

    #[test]
    fn follow_track_handles_empty_and_single_point_tracks() {
        let empty = Track {
            name: None,
            segments: vec![],
        };
        assert!(follow_track(LatLon { lat: 0.0, lon: 0.0 }, &empty).is_none());
        let single = Track {
            name: None,
            segments: vec![vec![p(0.0, 0.0, None)]],
        };
        let r = follow_track(
            LatLon {
                lat: 0.0,
                lon: 0.001,
            },
            &single,
        )
        .unwrap();
        assert!((r.distance_to_track_m - 111.195).abs() < 0.5);
        assert_eq!(r.total_length_m, 0.0);
        assert_eq!(r.remaining_m, 0.0);
    }
}
