//! Заголовок PMTiles v3 (127 байт).

use crate::{PackError, Result};

pub const HEADER_LEN: usize = 127;
pub const MAGIC: &[u8; 7] = b"PMTiles";
pub const VERSION: u8 = 3;

pub const COMPRESSION_UNKNOWN: u8 = 0;
pub const COMPRESSION_NONE: u8 = 1;
pub const COMPRESSION_GZIP: u8 = 2;

pub const TILE_TYPE_MVT: u8 = 1;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Header {
    pub root_dir_offset: u64,
    pub root_dir_length: u64,
    pub metadata_offset: u64,
    pub metadata_length: u64,
    pub leaf_dirs_offset: u64,
    pub leaf_dirs_length: u64,
    pub tile_data_offset: u64,
    pub tile_data_length: u64,
    pub addressed_tiles_count: u64,
    pub tile_entries_count: u64,
    pub tile_contents_count: u64,
    pub clustered: bool,
    pub internal_compression: u8,
    pub tile_compression: u8,
    pub tile_type: u8,
    pub min_zoom: u8,
    pub max_zoom: u8,
    pub min_lon_e7: i32,
    pub min_lat_e7: i32,
    pub max_lon_e7: i32,
    pub max_lat_e7: i32,
    pub center_zoom: u8,
    pub center_lon_e7: i32,
    pub center_lat_e7: i32,
}

fn read_u64(b: &[u8], off: usize) -> u64 {
    u64::from_le_bytes(b[off..off + 8].try_into().unwrap())
}

fn read_i32(b: &[u8], off: usize) -> i32 {
    i32::from_le_bytes(b[off..off + 4].try_into().unwrap())
}

impl Header {
    pub fn parse(bytes: &[u8]) -> Result<Self> {
        if bytes.len() < HEADER_LEN {
            return Err(PackError::Format("header is shorter than 127 bytes".into()));
        }
        if &bytes[0..7] != MAGIC {
            return Err(PackError::Format("bad PMTiles magic".into()));
        }
        if bytes[7] != VERSION {
            return Err(PackError::Format(format!(
                "unsupported PMTiles version {}",
                bytes[7]
            )));
        }
        Ok(Header {
            root_dir_offset: read_u64(bytes, 8),
            root_dir_length: read_u64(bytes, 16),
            metadata_offset: read_u64(bytes, 24),
            metadata_length: read_u64(bytes, 32),
            leaf_dirs_offset: read_u64(bytes, 40),
            leaf_dirs_length: read_u64(bytes, 48),
            tile_data_offset: read_u64(bytes, 56),
            tile_data_length: read_u64(bytes, 64),
            addressed_tiles_count: read_u64(bytes, 72),
            tile_entries_count: read_u64(bytes, 80),
            tile_contents_count: read_u64(bytes, 88),
            clustered: bytes[96] != 0,
            internal_compression: bytes[97],
            tile_compression: bytes[98],
            tile_type: bytes[99],
            min_zoom: bytes[100],
            max_zoom: bytes[101],
            min_lon_e7: read_i32(bytes, 102),
            min_lat_e7: read_i32(bytes, 106),
            max_lon_e7: read_i32(bytes, 110),
            max_lat_e7: read_i32(bytes, 114),
            center_zoom: bytes[118],
            center_lon_e7: read_i32(bytes, 119),
            center_lat_e7: read_i32(bytes, 123),
        })
    }

    pub fn to_bytes(&self) -> [u8; HEADER_LEN] {
        let mut b = [0u8; HEADER_LEN];
        b[0..7].copy_from_slice(MAGIC);
        b[7] = VERSION;
        b[8..16].copy_from_slice(&self.root_dir_offset.to_le_bytes());
        b[16..24].copy_from_slice(&self.root_dir_length.to_le_bytes());
        b[24..32].copy_from_slice(&self.metadata_offset.to_le_bytes());
        b[32..40].copy_from_slice(&self.metadata_length.to_le_bytes());
        b[40..48].copy_from_slice(&self.leaf_dirs_offset.to_le_bytes());
        b[48..56].copy_from_slice(&self.leaf_dirs_length.to_le_bytes());
        b[56..64].copy_from_slice(&self.tile_data_offset.to_le_bytes());
        b[64..72].copy_from_slice(&self.tile_data_length.to_le_bytes());
        b[72..80].copy_from_slice(&self.addressed_tiles_count.to_le_bytes());
        b[80..88].copy_from_slice(&self.tile_entries_count.to_le_bytes());
        b[88..96].copy_from_slice(&self.tile_contents_count.to_le_bytes());
        b[96] = self.clustered as u8;
        b[97] = self.internal_compression;
        b[98] = self.tile_compression;
        b[99] = self.tile_type;
        b[100] = self.min_zoom;
        b[101] = self.max_zoom;
        b[102..106].copy_from_slice(&self.min_lon_e7.to_le_bytes());
        b[106..110].copy_from_slice(&self.min_lat_e7.to_le_bytes());
        b[110..114].copy_from_slice(&self.max_lon_e7.to_le_bytes());
        b[114..118].copy_from_slice(&self.max_lat_e7.to_le_bytes());
        b[118] = self.center_zoom;
        b[119..123].copy_from_slice(&self.center_lon_e7.to_le_bytes());
        b[123..127].copy_from_slice(&self.center_lat_e7.to_le_bytes());
        b
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn header_roundtrip() {
        let h = Header {
            root_dir_offset: 127,
            root_dir_length: 123,
            metadata_offset: 250,
            metadata_length: 456,
            leaf_dirs_offset: 706,
            leaf_dirs_length: 789,
            tile_data_offset: 1495,
            tile_data_length: 1_234_567,
            addressed_tiles_count: 10,
            tile_entries_count: 9,
            tile_contents_count: 8,
            clustered: true,
            internal_compression: COMPRESSION_GZIP,
            tile_compression: COMPRESSION_GZIP,
            tile_type: TILE_TYPE_MVT,
            min_zoom: 0,
            max_zoom: 15,
            min_lon_e7: 401_297_760,
            min_lat_e7: 435_580_260,
            max_lon_e7: 406_399_540,
            max_lat_e7: 437_286_780,
            center_zoom: 12,
            center_lon_e7: 403_850_000,
            center_lat_e7: 436_430_000,
        };
        let bytes = h.to_bytes();
        assert_eq!(Header::parse(&bytes).unwrap(), h);
    }

    #[test]
    fn rejects_bad_magic() {
        let mut b = [0u8; HEADER_LEN];
        assert!(Header::parse(&b).is_err());
        b[0..7].copy_from_slice(MAGIC);
        b[7] = VERSION;
        assert!(Header::parse(&b).is_ok());
    }
}
