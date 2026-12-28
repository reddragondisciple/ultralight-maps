//! PMTiles v3: чтение через RangeSource мелкими порциями, запись локального пака,
//! выбор тайлов для области.
//!
//! Крейт не зависит от ОС и сети: HTTP-транспорт передаётся снаружи через
//! [`source::RangeSource`] (в CLI — ureq, в Android — Kotlin/OkHttp или наш адаптер).

pub mod compress;
pub mod directory;
pub mod extract;
pub mod header;
pub mod reader;
pub mod selection;
pub mod source;
pub mod tile_id;
pub mod writer;

use thiserror::Error;

#[derive(Debug, Error)]
pub enum PackError {
    #[error("I/O: {0}")]
    Io(#[from] std::io::Error),
    #[error("PMTiles format: {0}")]
    Format(String),
    #[error("compression: {0}")]
    Compression(String),
    #[error("range source: {0}")]
    Source(String),
}

pub type Result<T> = std::result::Result<T, PackError>;
