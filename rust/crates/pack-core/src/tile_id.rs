//! Hilbert TileID (PMTiles v3): соответствие (z, x, y) <-> tile_id.
//!
//! Порт алгоритмов из эталонной реализации Protomaps PMTiles (JS).

/// (z, x, y) -> tile_id.
pub fn zxy_to_tile_id(z: u8, x: u32, y: u32) -> u64 {
    assert!(z <= 26, "zoom > 26 is not supported by PMTiles");
    let n = 1u64 << z;
    assert!((x as u64) < n && (y as u64) < n, "tile x/y out of bounds");
    let mut acc = (n * n - 1) / 3;
    let mut a = z as i32 - 1;
    let mut tx = x as i64;
    let mut ty = y as i64;
    while a >= 0 {
        let s = 1i64 << a;
        let ux = tx as u64;
        let uy = ty as u64;
        let rx = ux & (s as u64);
        let ry = uy & (s as u64);
        acc += ((3 * rx) ^ ry) * (1u64 << a);
        if ry == 0 {
            if rx != 0 {
                let nx = s - 1 - ty;
                let ny = s - 1 - tx;
                tx = nx;
                ty = ny;
            } else {
                std::mem::swap(&mut tx, &mut ty);
            }
        }
        a -= 1;
    }
    acc
}

/// tile_id -> (z, x, y).
pub fn tile_id_to_zxy(mut i: u64) -> (u8, u32, u32) {
    let c = 3 * i + 1;
    let z = ((63 - c.leading_zeros() as u64) / 2) as u8;
    let n = 1u64 << z;
    let acc = (n * n - 1) / 3;
    let mut t = (i - acc) as i64;
    let mut x: i64 = 0;
    let mut y: i64 = 0;
    let mut s: i64 = 1;
    while s < n as i64 {
        let rx = s & (t / 2);
        let ry = s & (t ^ rx);
        // rotate(s, x, y, rx, ry)
        if ry == 0 {
            if rx != 0 {
                let nx = s - 1 - y;
                let ny = s - 1 - x;
                x = nx;
                y = ny;
            } else {
                std::mem::swap(&mut x, &mut y);
            }
        }
        t /= 2;
        x += rx;
        y += ry;
        s <<= 1;
    }
    let _ = &mut i;
    (z, x as u32, y as u32)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_values() {
        assert_eq!(zxy_to_tile_id(0, 0, 0), 0);
        // Проверено по pmtiles JS (data.source.coop Protomaps v4).
        assert_eq!(zxy_to_tile_id(14, 10027, 5978), 316_017_782);
        assert_eq!(zxy_to_tile_id(10, 626, 373), 1_234_444);
    }

    #[test]
    fn roundtrip_small_zooms() {
        for z in 0..=8u8 {
            let n = 1u32 << z;
            for x in 0..n {
                for y in 0..n {
                    let id = zxy_to_tile_id(z, x, y);
                    assert_eq!(tile_id_to_zxy(id), (z, x, y), "z{z} {x}/{y}");
                }
            }
        }
    }

    #[test]
    fn roundtrip_selected_high_zooms() {
        let cases = [
            (10u8, 626u32, 373u32),
            (14, 10027, 5978),
            (15, 20054, 11957),
            (20, 634_912, 378_112),
        ];
        for (z, x, y) in cases {
            let id = zxy_to_tile_id(z, x, y);
            assert_eq!(tile_id_to_zxy(id), (z, x, y));
        }
    }
}
