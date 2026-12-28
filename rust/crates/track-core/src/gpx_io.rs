//! Чтение GPX 1.1 через крейт `gpx`.

use std::fmt;
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::Path;

use crate::model::{Track, TrackPoint, Waypoint};

#[derive(Debug)]
pub enum GpxError {
    Io(std::io::Error),
    Parse(gpx::errors::GpxError),
}

impl fmt::Display for GpxError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            GpxError::Io(e) => write!(f, "ошибка чтения файла: {e}"),
            GpxError::Parse(e) => write!(f, "ошибка разбора GPX: {e}"),
        }
    }
}

impl std::error::Error for GpxError {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            GpxError::Io(e) => Some(e),
            GpxError::Parse(e) => Some(e),
        }
    }
}

impl From<std::io::Error> for GpxError {
    fn from(value: std::io::Error) -> Self {
        GpxError::Io(value)
    }
}

impl From<gpx::errors::GpxError> for GpxError {
    fn from(value: gpx::errors::GpxError) -> Self {
        GpxError::Parse(value)
    }
}

/// Содержимое GPX-файла, нужное приложению на первом этапе.
/// Маршруты (`<rte>`) и метаданные пока не разбираем.
#[derive(Debug, Clone, Default)]
pub struct GpxFile {
    pub tracks: Vec<Track>,
    pub waypoints: Vec<Waypoint>,
}

pub fn read_gpx_file(path: impl AsRef<Path>) -> Result<GpxFile, GpxError> {
    let file = File::open(path)?;
    read_gpx(BufReader::new(file))
}

pub fn read_gpx<R: Read>(reader: R) -> Result<GpxFile, GpxError> {
    let doc = gpx::read(reader)?;

    let tracks = doc
        .tracks
        .into_iter()
        .map(|t| Track {
            name: t.name,
            segments: t
                .segments
                .into_iter()
                .map(|seg| {
                    seg.points
                        .into_iter()
                        .map(|w| TrackPoint {
                            lat: w.point().y(),
                            lon: w.point().x(),
                            ele_m: w.elevation,
                        })
                        .collect()
                })
                .collect(),
        })
        .collect();

    let waypoints = doc
        .waypoints
        .into_iter()
        .map(|w| {
            let point = w.point();
            Waypoint {
                name: w.name,
                lat: point.y(),
                lon: point.x(),
                ele_m: w.elevation,
            }
        })
        .collect();

    Ok(GpxFile { tracks, waypoints })
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="test" xmlns="http://www.topografix.com/GPX/1/1">
  <wpt lat="0.0005" lon="0.0005"><ele>105</ele><name>W1</name></wpt>
  <trk>
    <name>Sample track</name>
    <trkseg>
      <trkpt lat="0.0" lon="0.0"><ele>100</ele></trkpt>
      <trkpt lat="0.0" lon="0.001"><ele>110</ele></trkpt>
    </trkseg>
    <trkseg>
      <trkpt lat="0.001" lon="0.001"><ele>120</ele></trkpt>
    </trkseg>
  </trk>
</gpx>"#;

    #[test]
    fn parses_tracks_segments_and_waypoints() {
        let gpx = read_gpx(SAMPLE.as_bytes()).expect("sample must parse");
        assert_eq!(gpx.tracks.len(), 1);
        let track = &gpx.tracks[0];
        assert_eq!(track.name.as_deref(), Some("Sample track"));
        assert_eq!(track.segments.len(), 2);
        assert_eq!(track.point_count(), 3);
        assert_eq!(track.segments[0][0].ele_m, Some(100.0));
        assert_eq!(gpx.waypoints.len(), 1);
        assert_eq!(gpx.waypoints[0].name.as_deref(), Some("W1"));
        assert_eq!(gpx.waypoints[0].lat, 0.0005);
    }
}
