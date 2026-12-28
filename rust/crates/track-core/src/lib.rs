//! Платформенно-независимое ядро Ultralight Maps: работа с треками.
//!
//! Крейт не зависит от Android и в перспективе собирается для iOS и
//! настольных инструментов. FFI-обёртка (UniFFI) появится отдельным крейтом.

pub mod geo;
pub mod gpx_io;
pub mod model;
pub mod stats;

pub use geo::{haversine_m, Bounds, LatLon};
pub use gpx_io::{read_gpx, read_gpx_file, GpxError, GpxFile};
pub use model::{Track, TrackPoint, Waypoint};
pub use stats::{
    distance_point_to_track_m, follow_track, track_stats, waypoint_distances, TrackProgress,
    TrackStats, WaypointDistance,
};
