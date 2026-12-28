//! Источник байтовых диапазонов: HTTP в приложении/CLI, память в тестах.

use crate::{PackError, Result};

/// Произвольный источник диапазонов байт (обычно HTTP Range).
/// Должен быть потокобезопасным: извлечение качает листья и тайлы параллельно.
pub trait RangeSource: Send + Sync {
    /// Вернуть ровно `length` байт, начиная со смещения `offset`.
    fn read_range(&self, offset: u64, length: usize) -> Result<Vec<u8>>;
}

impl<T: RangeSource + ?Sized> RangeSource for std::sync::Arc<T> {
    fn read_range(&self, offset: u64, length: usize) -> Result<Vec<u8>> {
        (**self).read_range(offset, length)
    }
}

/// Источник поверх уже загруженного буфера (тесты, локальный файл, inspect).
#[derive(Debug, Clone)]
pub struct MemorySource {
    data: Vec<u8>,
}

impl MemorySource {
    pub fn new(data: Vec<u8>) -> Self {
        Self { data }
    }
}

impl RangeSource for MemorySource {
    fn read_range(&self, offset: u64, length: usize) -> Result<Vec<u8>> {
        let start = usize::try_from(offset)
            .map_err(|_| PackError::Source("offset too large for memory source".into()))?;
        let end = start
            .checked_add(length)
            .ok_or_else(|| PackError::Source("range overflow".into()))?;
        self.data
            .get(start..end)
            .map(|s| s.to_vec())
            .ok_or_else(|| {
                PackError::Source(format!(
                    "range {offset}+{length} outside of {} bytes",
                    self.data.len()
                ))
            })
    }
}

/// Читает `length` байт, разбивая запрос на порции не больше `chunk_size`.
/// Это ключевой приём для публичного архива, который не отдаёт большие Range целиком.
pub fn read_in_chunks(
    source: &dyn RangeSource,
    offset: u64,
    length: usize,
    chunk_size: usize,
) -> Result<Vec<u8>> {
    if chunk_size == 0 {
        return Err(PackError::Source("chunk_size must be > 0".into()));
    }
    if length == 0 {
        return Ok(Vec::new());
    }
    let mut out = Vec::with_capacity(length);
    let mut pos = 0usize;
    while pos < length {
        let n = chunk_size.min(length - pos);
        let part = source.read_range(offset + pos as u64, n)?;
        if part.len() != n {
            return Err(PackError::Source(format!(
                "short read at {}+{}: got {} bytes, expected {n}",
                offset + pos as u64,
                n,
                part.len()
            )));
        }
        out.extend_from_slice(&part);
        pos += n;
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    struct CountingSource {
        data: Vec<u8>,
        requests: Mutex<Vec<(u64, usize)>>,
    }

    impl RangeSource for CountingSource {
        fn read_range(&self, offset: u64, length: usize) -> Result<Vec<u8>> {
            self.requests.lock().unwrap().push((offset, length));
            Ok(self.data[offset as usize..offset as usize + length].to_vec())
        }
    }

    #[test]
    fn chunks_are_split_and_reassembled() {
        let src = CountingSource {
            data: (0..100u8).collect(),
            requests: Mutex::new(Vec::new()),
        };
        let out = read_in_chunks(&src, 10, 25, 8).unwrap();
        assert_eq!(out, (10..35u8).collect::<Vec<_>>());
        assert_eq!(
            *src.requests.lock().unwrap(),
            vec![(10, 8), (18, 8), (26, 8), (34, 1)]
        );
    }
}
