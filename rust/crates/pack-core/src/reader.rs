//! Чтение PMTiles v3 через произвольный RangeSource.

use crate::compress::decompress_with;
use crate::directory::{deserialize_directory, find_entry, Entry};
use crate::header::{Header, HEADER_LEN};
use crate::source::{read_in_chunks, RangeSource};
use crate::Result;

/// Удалённый (или локальный) PMTiles-архив.
/// Все чтения идут через `RangeSource`; большие диапазоны режутся на порции `chunk_size`.
pub struct RemoteArchive<S: RangeSource> {
    source: S,
    header: Header,
    chunk_size: usize,
}

impl<S: RangeSource> RemoteArchive<S> {
    pub fn open(source: S, chunk_size: usize) -> Result<Self> {
        let head = read_in_chunks(&source, 0, HEADER_LEN, chunk_size.max(HEADER_LEN))?;
        let header = Header::parse(&head)?;
        Ok(Self {
            source,
            header,
            chunk_size,
        })
    }

    pub fn header(&self) -> &Header {
        &self.header
    }

    pub fn source(&self) -> &S {
        &self.source
    }

    fn read(&self, offset: u64, length: usize) -> Result<Vec<u8>> {
        read_in_chunks(&self.source, offset, length, self.chunk_size)
    }

    fn read_directory_at(&self, offset: u64, length: usize) -> Result<Vec<Entry>> {
        let raw = self.read(offset, length)?;
        let plain = decompress_with(self.header.internal_compression, &raw)?;
        deserialize_directory(&plain)
    }

    /// Метаданные в распакованном виде (JSON-байты).
    pub fn read_metadata_raw(&self) -> Result<Vec<u8>> {
        let raw = self.read(
            self.header.metadata_offset,
            self.header.metadata_length as usize,
        )?;
        decompress_with(self.header.internal_compression, &raw)
    }

    pub fn read_root(&self) -> Result<Vec<Entry>> {
        self.read_directory_at(
            self.header.root_dir_offset,
            self.header.root_dir_length as usize,
        )
    }

    /// Читает leaf-директорию по указателю из root.
    pub fn read_leaf(&self, leaf_pointer: &Entry) -> Result<Vec<Entry>> {
        debug_assert_eq!(leaf_pointer.run_length, 0);
        self.read_directory_at(
            self.header.leaf_dirs_offset + leaf_pointer.offset,
            leaf_pointer.length as usize,
        )
    }

    /// Сырые (сжатые, как в архиве) байты тайла по записи директории.
    pub fn tile_payload_raw(&self, entry: &Entry) -> Result<Vec<u8>> {
        debug_assert!(entry.run_length > 0);
        self.read(
            self.header.tile_data_offset + entry.offset,
            entry.length as usize,
        )
    }

    /// Полный путь к тайлу: root -> (leaf ->)* -> запись тайла.
    /// Для мелких архивов без leaf-директорий вернёт запись из root.
    pub fn find_tile(&self, tile_id: u64) -> Result<Option<Entry>> {
        let mut dir = self.read_root()?;
        for _ in 0..4 {
            let Some(found) = find_entry(&dir, tile_id).copied() else {
                return Ok(None);
            };
            if found.run_length == 0 {
                if found.length == 0 {
                    return Ok(None);
                }
                dir = self.read_leaf(&found)?;
            } else {
                return Ok(Some(found));
            }
        }
        Ok(None)
    }
}
