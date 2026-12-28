//! Извлечение офлайн-пака (коридор вокруг трека) из удалённого PMTiles-архива.
//!
//! Оркестрация не зависит от транспорта: `RangeSource` может быть HTTP-клиентом
//! (curl в CLI, OkHttp в Android) или памятью в тестах.

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{mpsc, Arc};
use std::thread;

use serde_json::json;

use crate::directory::{find_entry, Entry};
use crate::header::{COMPRESSION_GZIP, TILE_TYPE_MVT};
use crate::reader::RemoteArchive;
use crate::selection::corridor_tiles;
use crate::source::RangeSource;
use crate::tile_id::zxy_to_tile_id;
use crate::writer::{build_pmtiles, PackConfig};
use crate::{PackError, Result};

#[derive(Debug, Clone)]
pub struct ExtractSpec {
    pub source_url: String,
    /// Точки трека: (lat, lon).
    pub track_points: Vec<(f64, f64)>,
    pub buffer_m: f64,
    pub min_zoom: u8,
    pub max_zoom: u8,
    pub chunk_size: usize,
    pub concurrency: usize,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ExtractPhase {
    Leaves,
    Tiles,
    Building,
}

impl ExtractPhase {
    pub fn as_str(self) -> &'static str {
        match self {
            ExtractPhase::Leaves => "leaves",
            ExtractPhase::Tiles => "tiles",
            ExtractPhase::Building => "building",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ExtractProgress {
    pub phase: ExtractPhase,
    pub done: usize,
    pub total: usize,
}

#[derive(Debug, Clone)]
pub struct ExtractOutcome {
    /// Готовый PMTiles-файл.
    pub pack: Vec<u8>,
    pub requested_tiles: usize,
    pub resolved_tiles: usize,
    pub missing_tiles: usize,
    pub source_leaf_dirs: usize,
    pub source_name: Option<String>,
    pub source_version: Option<String>,
}

type LeafSlot = Option<Result<Vec<(u64, Entry)>>>;
type TileSlot = Option<Result<Vec<u8>>>;

/// (min_lon, min_lat, max_lon, max_lat) трека с буфером.
fn bounds_with_buffer(points: &[(f64, f64)], buffer_m: f64) -> (f64, f64, f64, f64) {
    let (mut min_lat, mut max_lat, mut min_lon, mut max_lon) = (
        f64::INFINITY,
        f64::NEG_INFINITY,
        f64::INFINITY,
        f64::NEG_INFINITY,
    );
    for &(lat, lon) in points {
        min_lat = min_lat.min(lat);
        max_lat = max_lat.max(lat);
        min_lon = min_lon.min(lon);
        max_lon = max_lon.max(lon);
    }
    let dlat = buffer_m / 110_540.0;
    let mid_lat = (min_lat + max_lat) / 2.0;
    let dlon = buffer_m / (111_320.0 * mid_lat.to_radians().cos().max(0.01));
    (
        min_lon - dlon,
        min_lat - dlat,
        max_lon + dlon,
        max_lat + dlat,
    )
}

/// Достаёт все листья, нужные для `tile_ids`, параллельно (не более `concurrency` потоков).
/// Прогресс сообщается по мере получения ответов.
fn fetch_leaves(
    archive: Arc<RemoteArchive<Arc<dyn RangeSource>>>,
    leaf_jobs: &[((u64, u32), Vec<u64>)],
    concurrency: usize,
    progress: &(dyn Fn(ExtractProgress) + Send + Sync),
) -> Result<Vec<(u64, Entry)>> {
    let total = leaf_jobs.len();
    let workers = concurrency.clamp(1, total.max(1));
    let next = AtomicUsize::new(0);
    let (tx, rx) = mpsc::channel::<(usize, Result<Vec<(u64, Entry)>>)>();
    let mut slots: Vec<LeafSlot> = (0..total).map(|_| None).collect();

    // Важно: приём результатов идёт внутри thread::scope, пока рабочие потоки живы,
    // иначе прогресс придёт только после завершения всех потоков.
    thread::scope(|scope| {
        for _ in 0..workers {
            let tx = tx.clone();
            let next = &next;
            let archive = &archive;
            scope.spawn(move || loop {
                let i = next.fetch_add(1, Ordering::Relaxed);
                if i >= leaf_jobs.len() {
                    break;
                }
                let (ptr, tids) = &leaf_jobs[i];
                let pointer = Entry {
                    tile_id: 0,
                    offset: ptr.0,
                    length: ptr.1,
                    run_length: 0,
                };
                let res = archive.read_leaf(&pointer).map(|entries| {
                    let mut found = Vec::new();
                    for &tid in tids {
                        if let Some(e) = find_entry(&entries, tid) {
                            if e.run_length > 0 {
                                found.push((tid, *e));
                            }
                        }
                    }
                    found
                });
                if tx.send((i, res)).is_err() {
                    break;
                }
            });
        }
        drop(tx);
        for (idx, (i, res)) in rx.into_iter().enumerate() {
            progress(ExtractProgress {
                phase: ExtractPhase::Leaves,
                done: idx + 1,
                total,
            });
            slots[i] = Some(res);
        }
    });

    let mut resolved = Vec::new();
    for slot in slots {
        resolved.extend(slot.expect("all leaf jobs answered")?);
    }
    Ok(resolved)
}

/// Параллельно скачивает данные тайлов.
fn fetch_tiles(
    archive: Arc<RemoteArchive<Arc<dyn RangeSource>>>,
    resolved: &[(u64, Entry)],
    concurrency: usize,
    progress: &(dyn Fn(ExtractProgress) + Send + Sync),
) -> Result<Vec<Vec<u8>>> {
    let total = resolved.len();
    if total == 0 {
        progress(ExtractProgress {
            phase: ExtractPhase::Tiles,
            done: 0,
            total: 0,
        });
        return Ok(Vec::new());
    }
    let workers = concurrency.clamp(1, total);
    let next = AtomicUsize::new(0);
    let (tx, rx) = mpsc::channel::<(usize, Result<Vec<u8>>)>();
    let mut slots: Vec<TileSlot> = (0..total).map(|_| None).collect();

    thread::scope(|scope| {
        for _ in 0..workers {
            let tx = tx.clone();
            let next = &next;
            let archive = &archive;
            scope.spawn(move || loop {
                let i = next.fetch_add(1, Ordering::Relaxed);
                if i >= resolved.len() {
                    break;
                }
                let res = archive.tile_payload_raw(&resolved[i].1);
                if tx.send((i, res)).is_err() {
                    break;
                }
            });
        }
        drop(tx);
        for (idx, (i, res)) in rx.into_iter().enumerate() {
            progress(ExtractProgress {
                phase: ExtractPhase::Tiles,
                done: idx + 1,
                total,
            });
            slots[i] = Some(res);
        }
    });

    let mut payloads = Vec::with_capacity(total);
    for slot in slots {
        payloads.push(slot.expect("all tile jobs answered")?);
    }
    Ok(payloads)
}

/// Извлекает тайлы коридора вокруг трека и собирает локальный PMTiles-пак в память.
pub fn extract_pack(
    source: Arc<dyn RangeSource>,
    spec: &ExtractSpec,
    progress: &(dyn Fn(ExtractProgress) + Send + Sync),
) -> Result<ExtractOutcome> {
    if spec.track_points.is_empty() {
        return Err(PackError::Format("в треке нет точек".into()));
    }
    if spec.chunk_size == 0 || spec.concurrency == 0 {
        return Err(PackError::Format(
            "chunk_size и concurrency должны быть > 0".into(),
        ));
    }

    let mut requested: Vec<u64> = corridor_tiles(
        &spec.track_points,
        spec.buffer_m,
        spec.min_zoom,
        spec.max_zoom,
    )
    .iter()
    .map(|c| zxy_to_tile_id(c.z, c.x, c.y))
    .collect();
    requested.sort_unstable();
    requested.dedup();
    let bounds = bounds_with_buffer(&spec.track_points, spec.buffer_m);

    let archive = Arc::new(RemoteArchive::open(source, spec.chunk_size)?);
    let header = *archive.header();
    if header.internal_compression != COMPRESSION_GZIP
        || header.tile_compression != COMPRESSION_GZIP
    {
        return Err(PackError::Format(format!(
            "поддерживается только gzip-архив (internal={}, tile={})",
            header.internal_compression, header.tile_compression
        )));
    }
    if header.tile_type != TILE_TYPE_MVT {
        return Err(PackError::Format(format!(
            "ожидались MVT-тайлы, а не тип {}",
            header.tile_type
        )));
    }

    let metadata_raw = archive.read_metadata_raw()?;
    let mut metadata: serde_json::Value = serde_json::from_slice(&metadata_raw)
        .map_err(|e| PackError::Format(format!("метаданные не JSON: {e}")))?;
    let source_name = metadata
        .get("name")
        .and_then(|v| v.as_str())
        .map(str::to_owned);
    let source_version = metadata
        .get("version")
        .and_then(|v| v.as_str())
        .map(str::to_owned);
    if let Some(obj) = metadata.as_object_mut() {
        obj.insert(
            "ultralight".into(),
            json!({
                "source_url": spec.source_url,
                "buffer_m": spec.buffer_m,
                "min_zoom": spec.min_zoom,
                "max_zoom": spec.max_zoom,
                "tiles": requested.len(),
            }),
        );
    }

    let root = archive.read_root()?;
    let mut leaves: BTreeMap<(u64, u32), Vec<u64>> = BTreeMap::new();
    let mut resolved: Vec<(u64, Entry)> = Vec::new();
    for &tid in &requested {
        match find_entry(&root, tid) {
            None => {}
            Some(e) if e.run_length == 0 => {
                leaves.entry((e.offset, e.length)).or_default().push(tid);
            }
            Some(e) => resolved.push((tid, *e)),
        }
    }
    let leaf_jobs: Vec<((u64, u32), Vec<u64>)> = leaves.into_iter().collect();
    let source_leaf_dirs = leaf_jobs.len();
    resolved.extend(fetch_leaves(
        archive.clone(),
        &leaf_jobs,
        spec.concurrency,
        progress,
    )?);
    resolved.sort_unstable_by_key(|(tid, _)| *tid);

    let missing_tiles = requested.len().saturating_sub(resolved.len());
    let payloads = fetch_tiles(archive, &resolved, spec.concurrency, progress)?;

    progress(ExtractProgress {
        phase: ExtractPhase::Building,
        done: 0,
        total: 1,
    });
    let metadata_json = serde_json::to_vec(&metadata)
        .map_err(|e| PackError::Format(format!("сериализация метаданных: {e}")))?;
    let max_zoom = spec.max_zoom.min(header.max_zoom);
    let min_zoom = spec.min_zoom.min(max_zoom);
    let center_zoom = 12u8.clamp(min_zoom, max_zoom);
    let config = PackConfig {
        tile_compression: header.tile_compression,
        tile_type: header.tile_type,
        min_zoom,
        max_zoom,
        center_zoom,
        bounds,
        metadata_json,
    };
    let tiles: Vec<(u64, Vec<u8>)> = resolved
        .iter()
        .zip(payloads)
        .map(|((tid, _), data)| (*tid, data))
        .collect();
    let pack = build_pmtiles(&config, tiles)?;
    progress(ExtractProgress {
        phase: ExtractPhase::Building,
        done: 1,
        total: 1,
    });

    Ok(ExtractOutcome {
        pack,
        requested_tiles: requested.len(),
        resolved_tiles: resolved.len(),
        missing_tiles,
        source_leaf_dirs,
        source_name,
        source_version,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::compress::gzip_compress;
    use crate::header::COMPRESSION_GZIP;
    use crate::source::MemorySource;

    fn payload(tag: &str) -> Vec<u8> {
        gzip_compress(format!("payload-{tag}").as_bytes()).unwrap()
    }

    #[test]
    fn extract_from_in_memory_archive_roundtrip() {
        // Синтетический "удалённый" архив: 4 тайла z13 вокруг точки 43.66/40.32.
        let lat = 43.66;
        let lon = 40.32;
        let (cx, cy) = crate::selection::tile_for_lat_lon(lat, lon, 13);
        let mut src_tiles = Vec::new();
        for dx in 0..3u32 {
            for dy in 0..3u32 {
                src_tiles.push((
                    zxy_to_tile_id(13, cx - 1 + dx, cy - 1 + dy),
                    payload(&format!("{dx}-{dy}")),
                ));
            }
        }
        let src_config = PackConfig {
            tile_compression: COMPRESSION_GZIP,
            tile_type: TILE_TYPE_MVT,
            min_zoom: 13,
            max_zoom: 13,
            center_zoom: 13,
            bounds: (40.25, 43.6, 40.4, 43.7),
            metadata_json: br#"{"name":"Synthetic","version":"1.0","attribution":"test"}"#.to_vec(),
        };
        let src_pack = build_pmtiles(&src_config, src_tiles).unwrap();
        let source: Arc<dyn RangeSource> = Arc::new(MemorySource::new(src_pack));

        let spec = ExtractSpec {
            source_url: "memory://synthetic".into(),
            track_points: vec![(lat, lon)],
            buffer_m: 5000.0,
            min_zoom: 13,
            max_zoom: 13,
            chunk_size: 16, // специально маленькие порции
            concurrency: 4,
        };
        let events = std::sync::Mutex::new(Vec::new());
        let out = extract_pack(source, &spec, &|p| events.lock().unwrap().push(p)).unwrap();
        assert_eq!(out.requested_tiles, 9);
        assert_eq!(out.resolved_tiles, 9);
        assert_eq!(out.missing_tiles, 0);
        assert_eq!(out.source_leaf_dirs, 1);
        assert_eq!(out.source_name.as_deref(), Some("Synthetic"));
        assert_eq!(out.source_version.as_deref(), Some("1.0"));

        let ev = events.into_inner().unwrap();
        assert!(ev
            .iter()
            .any(|p| p.phase == ExtractPhase::Leaves && p.done == 1));
        assert!(ev
            .iter()
            .any(|p| p.phase == ExtractPhase::Tiles && p.done == 4));
        assert!(ev
            .iter()
            .any(|p| p.phase == ExtractPhase::Building && p.done == 1));

        // Локальный пак читается и содержит те же данные.
        let packed = RemoteArchive::open(MemorySource::new(out.pack), 16_384).unwrap();
        assert_eq!(packed.header().max_zoom, 13);
        assert_eq!(packed.header().addressed_tiles_count, 9);
        let entry = packed
            .find_tile(zxy_to_tile_id(13, cx, cy))
            .unwrap()
            .unwrap();
        let bytes = packed.tile_payload_raw(&entry).unwrap();
        assert_eq!(bytes, payload("1-1"));
        let meta: serde_json::Value =
            serde_json::from_slice(&packed.read_metadata_raw().unwrap()).unwrap();
        assert_eq!(meta["name"], "Synthetic");
        assert_eq!(meta["ultralight"]["source_url"], "memory://synthetic");
        assert_eq!(meta["ultralight"]["tiles"], 9);
    }
}
