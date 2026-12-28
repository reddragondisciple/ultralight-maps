//! Сериализация/десериализация директорий PMTiles v3.

use crate::{PackError, Result};

/// Запись директории PMTiles.
/// `run_length == 0` означает указатель на leaf-директорию (offset относительно
/// начала секции leaf-директорий); иначе это тайл (offset относительно начала
/// секции данных).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Entry {
    pub tile_id: u64,
    pub offset: u64,
    pub length: u32,
    pub run_length: u32,
}

fn read_varint(buf: &[u8], pos: &mut usize) -> Result<u64> {
    let mut result: u64 = 0;
    let mut shift = 0u32;
    loop {
        let byte = *buf
            .get(*pos)
            .ok_or_else(|| PackError::Format("unexpected end of varint".into()))?;
        *pos += 1;
        if shift >= 64 {
            return Err(PackError::Format("varint overflow".into()));
        }
        result |= ((byte & 0x7f) as u64) << shift;
        if byte & 0x80 == 0 {
            return Ok(result);
        }
        shift += 7;
    }
}

fn write_varint(out: &mut Vec<u8>, mut value: u64) {
    while value >= 0x80 {
        out.push((value as u8 & 0x7f) | 0x80);
        value >>= 7;
    }
    out.push(value as u8);
}

pub fn deserialize_directory(buf: &[u8]) -> Result<Vec<Entry>> {
    let mut pos = 0usize;
    let n = read_varint(buf, &mut pos)? as usize;
    let mut entries = Vec::with_capacity(n);

    let mut last_id = 0u64;
    for _ in 0..n {
        last_id = last_id
            .checked_add(read_varint(buf, &mut pos)?)
            .ok_or_else(|| PackError::Format("tile_id overflow".into()))?;
        entries.push(Entry {
            tile_id: last_id,
            offset: 0,
            length: 0,
            run_length: 1,
        });
    }
    for e in entries.iter_mut() {
        e.run_length = u32::try_from(read_varint(buf, &mut pos)?)
            .map_err(|_| PackError::Format("run_length overflow".into()))?;
    }
    for e in entries.iter_mut() {
        e.length = u32::try_from(read_varint(buf, &mut pos)?)
            .map_err(|_| PackError::Format("length overflow".into()))?;
    }
    for i in 0..n {
        let v = read_varint(buf, &mut pos)?;
        entries[i].offset = if v == 0 && i > 0 {
            entries[i - 1].offset + entries[i - 1].length as u64
        } else {
            v.checked_sub(1)
                .ok_or_else(|| PackError::Format("invalid offset 0".into()))?
        };
    }
    Ok(entries)
}

pub fn serialize_directory(entries: &[Entry]) -> Vec<u8> {
    let mut out = Vec::new();
    write_varint(&mut out, entries.len() as u64);

    let mut last_id = 0u64;
    for e in entries {
        write_varint(&mut out, e.tile_id - last_id);
        last_id = e.tile_id;
    }
    for e in entries {
        write_varint(&mut out, e.run_length as u64);
    }
    for e in entries {
        write_varint(&mut out, e.length as u64);
    }
    for (i, e) in entries.iter().enumerate() {
        let contiguous = i > 0 && e.offset == entries[i - 1].offset + entries[i - 1].length as u64;
        if contiguous {
            write_varint(&mut out, 0);
        } else {
            write_varint(&mut out, e.offset + 1);
        }
    }
    out
}

/// Бинарный поиск записи для `tile_id`. Для leaf-указателя (`run_length == 0`)
/// возвращается указатель, если его tile_id <= искомого.
pub fn find_entry(entries: &[Entry], tile_id: u64) -> Option<&Entry> {
    let mut lo: isize = 0;
    let mut hi: isize = entries.len() as isize - 1;
    while lo <= hi {
        let mid = ((lo + hi) / 2) as usize;
        let e = &entries[mid];
        if tile_id > e.tile_id {
            lo = mid as isize + 1;
        } else if tile_id < e.tile_id {
            hi = mid as isize - 1;
        } else {
            return Some(e);
        }
    }
    if hi >= 0 {
        let e = &entries[hi as usize];
        if e.run_length == 0 || tile_id - e.tile_id < e.run_length as u64 {
            return Some(e);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn varint_roundtrip() {
        for v in [0u64, 1, 127, 128, 300, 16_384, 1 << 40, u64::MAX >> 1] {
            let mut b = Vec::new();
            write_varint(&mut b, v);
            let mut pos = 0;
            assert_eq!(read_varint(&b, &mut pos).unwrap(), v);
            assert_eq!(pos, b.len());
        }
    }

    #[test]
    fn directory_roundtrip() {
        let entries = vec![
            Entry {
                tile_id: 0,
                offset: 0,
                length: 100,
                run_length: 1,
            },
            Entry {
                tile_id: 1,
                offset: 100,
                length: 0,
                run_length: 1,
            },
            Entry {
                tile_id: 5,
                offset: 100,
                length: 500,
                run_length: 3,
            },
            Entry {
                tile_id: 100,
                offset: 600,
                length: 42,
                run_length: 0,
            },
            Entry {
                tile_id: 1000,
                offset: 700,
                length: 17,
                run_length: 1,
            },
        ];
        let raw = serialize_directory(&entries);
        let parsed = deserialize_directory(&raw).unwrap();
        assert_eq!(parsed, entries);
    }

    #[test]
    fn find_entry_handles_runs_and_leaf_pointers() {
        let entries = vec![
            Entry {
                tile_id: 10,
                offset: 0,
                length: 10,
                run_length: 1,
            },
            Entry {
                tile_id: 20,
                offset: 10,
                length: 0,
                run_length: 1,
            },
            Entry {
                tile_id: 30,
                offset: 20,
                length: 30,
                run_length: 5,
            },
            Entry {
                tile_id: 100,
                offset: 0,
                length: 120,
                run_length: 0,
            },
        ];
        assert_eq!(find_entry(&entries, 9), None);
        assert_eq!(find_entry(&entries, 10).unwrap().offset, 0);
        assert_eq!(find_entry(&entries, 20).unwrap().length, 0);
        assert_eq!(find_entry(&entries, 34).unwrap().tile_id, 30);
        assert_eq!(find_entry(&entries, 35), None);
        // leaf pointer 100 покрывает всё до следующего; 99 не найден -> None.
        assert_eq!(find_entry(&entries, 99), None);
        assert_eq!(find_entry(&entries, 100).unwrap().run_length, 0);
        assert_eq!(find_entry(&entries, 5000).unwrap().run_length, 0);
    }
}
