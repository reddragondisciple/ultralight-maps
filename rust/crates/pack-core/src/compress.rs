//! Сжатие внутренних секций PMTiles (gzip) и плиток.

use std::io::{Read, Write};

use flate2::read::GzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression;

use crate::header::{COMPRESSION_GZIP, COMPRESSION_NONE};
use crate::{PackError, Result};

pub fn gzip_compress(data: &[u8]) -> Result<Vec<u8>> {
    let mut enc = GzEncoder::new(Vec::new(), Compression::default());
    enc.write_all(data)
        .map_err(|e| PackError::Compression(e.to_string()))?;
    enc.finish()
        .map_err(|e| PackError::Compression(e.to_string()))
}

pub fn gzip_decompress(data: &[u8]) -> Result<Vec<u8>> {
    let mut dec = GzDecoder::new(data);
    let mut out = Vec::new();
    dec.read_to_end(&mut out)
        .map_err(|e| PackError::Compression(e.to_string()))?;
    Ok(out)
}

pub fn decompress_with(compression: u8, data: &[u8]) -> Result<Vec<u8>> {
    match compression {
        COMPRESSION_NONE => Ok(data.to_vec()),
        COMPRESSION_GZIP => gzip_decompress(data),
        other => Err(PackError::Compression(format!(
            "unsupported compression id {other}"
        ))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn gzip_roundtrip() {
        let data = b"hello hello hello hello".repeat(50);
        let c = gzip_compress(&data).unwrap();
        assert!(c.len() < data.len());
        assert_eq!(gzip_decompress(&c).unwrap(), data);
        assert_eq!(decompress_with(COMPRESSION_NONE, &data).unwrap(), data);
        assert!(decompress_with(9, &data).is_err());
    }
}
