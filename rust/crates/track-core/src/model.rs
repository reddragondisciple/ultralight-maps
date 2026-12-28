//! Модель трека и точек, не зависящая от GPX.

use serde::Serialize;

use crate::geo::LatLon;

#[derive(Debug, Clone, Copy, PartialEq, Serialize)]
pub struct TrackPoint {
    pub lat: f64,
    pub lon: f64,
    /// Абсолютная высота, метры (из GPX/барометра/DEM — зависит от источника).
    pub ele_m: Option<f64>,
}

impl TrackPoint {
    pub fn latlon(&self) -> LatLon {
        LatLon {
            lat: self.lat,
            lon: self.lon,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Waypoint {
    pub name: Option<String>,
    pub lat: f64,
    pub lon: f64,
    pub ele_m: Option<f64>,
}

impl Waypoint {
    pub fn latlon(&self) -> LatLon {
        LatLon {
            lat: self.lat,
            lon: self.lon,
        }
    }
}

/// Один трек GPX: имя и сегменты. Разрыв между сегментами не считается
/// пройденным расстоянием и не участвует в наборе высоты.
#[derive(Debug, Clone, Default, PartialEq, Serialize)]
pub struct Track {
    pub name: Option<String>,
    pub segments: Vec<Vec<TrackPoint>>,
}

impl Track {
    pub fn points(&self) -> impl Iterator<Item = &TrackPoint> {
        self.segments.iter().flatten()
    }

    pub fn point_count(&self) -> usize {
        self.segments.iter().map(Vec::len).sum()
    }
}
