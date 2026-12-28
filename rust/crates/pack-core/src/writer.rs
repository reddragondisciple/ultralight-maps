//! Сборка PMTiles v3 из набора тайлов.
//!
//! Тайлы должны быть уже сжаты в соответствии с `PackConfig::tile_compression`
//! (для Protomaps-архива это gzip — байты переносятся как есть). Служебные секции
//! (root/leaf-директории, метаданные) сжимаются gzip.

use std::collections::BTreeMap;

use crate::compress::gzip_compress;
use crate::directory::{serialize_directory, Entry};
use crate::header::{Header, COMPRESSION_GZIP, HEADER_LEN};
use crate::{PackError, Result};

/// Максимум записей в одной leaf-директории. Держим сжатые leaf-директории
/// заведомо меньше рекомендуемых 16 КБ.
pub const LEAF_ENTRIES: usize = 512;

#[derive(Debug, Clone)]
pub struct PackConfig {
    /// Сжатие тайлов данных (1 = none, 2 = gzip). Данные не пережимаются.
    pub tile_compression: u8,
    /// Тип тайлов (1 = MVT).
    pub tile_type: u8,
    pub min_zoom: u8,
    pub max_zoom: u8,
    pub center_zoom: u8,
    /// (min_lon, min_lat, max_lon, max_lat) в градусах.
    pub bounds: (f64, f64, f64, f64),
    /// Несжатый JSON метаданных (TileJSON-подобный).
    pub metadata_json: Vec<u8>,
}

fn e7(deg: f64) -> i32 {
    (deg * 1e7).round() as i32
}

/// Собирает PMTiles-файл в память. `tiles`: (tile_id, сжатые байты тайла).
pub fn build_pmtiles<I>(config: &PackConfig, tiles: I) -> Result<Vec<u8>>
where
    I: IntoIterator<Item = (u64, Vec<u8>)>,
{
    let mut map: BTreeMap<u64, Vec<u8>> = BTreeMap::new();
    for (tile_id, data) in tiles {
        if map.insert(tile_id, data).is_some() {
            return Err(PackError::Format(format!("duplicate tile id {tile_id}")));
        }
    }
    if map.is_empty() {
        return Err(PackError::Format("cannot build pack without tiles".into()));
    }

    // 1. Записи тайлов: offset относительно начала секции данных.
    let mut entries = Vec::with_capacity(map.len());
    let mut data: Vec<Vec<u8>> = Vec::with_capacity(map.len());
    let mut data_len: u64 = 0;
    for (tile_id, bytes) in map {
        let length = u32::try_from(bytes.len())
            .map_err(|_| PackError::Format("tile larger than 4 GiB".into()))?;
        entries.push(Entry {
            tile_id,
            offset: data_len,
            length,
            run_length: 1,
        });
        data_len += length as u64;
        data.push(bytes);
    }
    let tile_count = entries.len() as u64;

    // 2. Leaf-директории и root-указатели на них.
    let mut leaf_blobs: Vec<u8> = Vec::new();
    let mut root_entries: Vec<Entry> = Vec::new();
    for chunk in entries.chunks(LEAF_ENTRIES) {
        let raw = serialize_directory(chunk);
        let gz = gzip_compress(&raw)?;
        let length = u32::try_from(gz.len())
            .map_err(|_| PackError::Format("leaf directory too large".into()))?;
        root_entries.push(Entry {
            tile_id: chunk[0].tile_id,
            offset: leaf_blobs.len() as u64,
            length,
            run_length: 0,
        });
        leaf_blobs.extend_from_slice(&gz);
    }

    let root_raw = serialize_directory(&root_entries);
    let root_gz = gzip_compress(&root_raw)?;
    let metadata_gz = gzip_compress(&config.metadata_json)?;

    // 3. Раскладка файла: header | root | metadata | leaves | tile data.
    let root_offset = HEADER_LEN as u64;
    let metadata_offset = root_offset + root_gz.len() as u64;
    let leaf_offset = metadata_offset + metadata_gz.len() as u64;
    let tile_data_offset = leaf_offset + leaf_blobs.len() as u64;
    let total = tile_data_offset + data_len;

    let header = Header {
        root_dir_offset: root_offset,
        root_dir_length: root_gz.len() as u64,
        metadata_offset,
        metadata_length: metadata_gz.len() as u64,
        leaf_dirs_offset: leaf_offset,
        leaf_dirs_length: leaf_blobs.len() as u64,
        tile_data_offset,
        tile_data_length: data_len,
        addressed_tiles_count: tile_count,
        tile_entries_count: tile_count,
        tile_contents_count: tile_count,
        clustered: true,
        internal_compression: COMPRESSION_GZIP,
        tile_compression: config.tile_compression,
        tile_type: config.tile_type,
        min_zoom: config.min_zoom,
        max_zoom: config.max_zoom,
        min_lon_e7: e7(config.bounds.0),
        min_lat_e7: e7(config.bounds.1),
        max_lon_e7: e7(config.bounds.2),
        max_lat_e7: e7(config.bounds.3),
        center_zoom: config.center_zoom,
        center_lon_e7: e7((config.bounds.0 + config.bounds.2) / 2.0),
        center_lat_e7: e7((config.bounds.1 + config.bounds.3) / 2.0),
    };

    let mut out = Vec::with_capacity(usize::try_from(total).unwrap_or(0));
    out.extend_from_slice(&header.to_bytes());
    out.extend_from_slice(&root_gz);
    out.extend_from_slice(&metadata_gz);
    out.extend_from_slice(&leaf_blobs);
    for bytes in data {
        out.extend_from_slice(&bytes);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::header::COMPRESSION_NONE;
    use crate::reader::RemoteArchive;
    use crate::source::MemorySource;
    use crate::tile_id::zxy_to_tile_id;

    fn test_config() -> PackConfig {
        PackConfig {
            tile_compression: COMPRESSION_NONE,
            tile_type: 1,
            min_zoom: 10,
            max_zoom: 12,
            center_zoom: 11,
            bounds: (40.0, 43.5, 40.7, 43.8),
            metadata_json: br#"{"name":"test"}"#.to_vec(),
        }
    }

    #[test]
    fn build_and_read_back_many_tiles() {
        // 1200 тайлов => 3 leaf-директории по 512.
        let mut tiles = Vec::new();
        let mut expected: BTreeMap<u64, Vec<u8>> = BTreeMap::new();
        for z in 10..=12u8 {
            for i in 0..400u32 {
                let id = zxy_to_tile_id(z, 600 + i, 370);
                let payload = format!("payload-{z}-{i}").into_bytes();
                expected.insert(id, payload.clone());
                tiles.push((id, payload));
            }
        }
        let pack = build_pmtiles(&test_config(), tiles).unwrap();

        let archive = RemoteArchive::open(MemorySource::new(pack.clone()), 16_384).unwrap();
        let h = archive.header();
        assert_eq!(h.min_zoom, 10);
        assert_eq!(h.max_zoom, 12);
        assert_eq!(h.addressed_tiles_count, 1200);
        assert_eq!(h.tile_entries_count, 1200);
        assert!(h.leaf_dirs_length > 0);
        assert!(h.tile_compression == COMPRESSION_NONE);

        let root = archive.read_root().unwrap();
        assert_eq!(root.len(), 3);
        assert!(root.iter().all(|e| e.run_length == 0 && e.length > 0));

        for (id, payload) in expected.iter().take(25) {
            let e = archive.find_tile(*id).unwrap().expect("tile must exist");
            assert_eq!(&archive.tile_payload_raw(&e).unwrap(), payload);
        }
        // Последний тайл и отсутствующий тайл.
        let (last_id, last_payload) = expected.iter().next_back().unwrap();
        let e = archive.find_tile(*last_id).unwrap().unwrap();
        assert_eq!(&archive.tile_payload_raw(&e).unwrap(), last_payload);
        assert!(archive
            .find_tile(zxy_to_tile_id(12, 5, 5))
            .unwrap()
            .is_none());

        let meta = archive.read_metadata_raw().unwrap();
        assert_eq!(meta, br#"{"name":"test"}"#);
    }

    #[test]
    fn rejects_duplicates_and_empty() {
        let cfg = test_config();
        assert!(build_pmtiles(&cfg, Vec::<(u64, Vec<u8>)>::new()).is_err());
        let id = zxy_to_tile_id(10, 626, 373);
        let tiles = vec![(id, b"a".to_vec()), (id, b"b".to_vec())];
        assert!(build_pmtiles(&cfg, tiles).is_err());
    }
}
