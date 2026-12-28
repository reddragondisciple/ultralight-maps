//! packctl: извлечение офлайн-пака из публичного PMTiles-архива и его проверка.

use std::fs;
use std::path::{Path, PathBuf};
use std::process::ExitCode;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::thread;
use std::time::Duration;

use clap::{Parser, Subcommand};
use serde::Serialize;
use ultralight_pack_core::extract::{extract_pack, ExtractPhase, ExtractProgress, ExtractSpec};
use ultralight_pack_core::reader::RemoteArchive;
use ultralight_pack_core::source::{MemorySource, RangeSource};
use ultralight_pack_core::{PackError, Result};
use ultralight_track_core::read_gpx_file;

#[derive(Parser, Debug)]
#[command(
    name = "packctl",
    about = "Офлайн-паки Ultralight Maps: извлечение и проверка"
)]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand, Debug)]
enum Command {
    /// Извлечь офлайн-пак (PMTiles) для коридора вокруг GPX-трека.
    Extract {
        /// URL публичного PMTiles-архива.
        #[arg(long)]
        url: String,
        /// GPX-трек, вокруг которого строится коридор.
        #[arg(long)]
        gpx: PathBuf,
        /// Выходной файл .pmtiles.
        #[arg(long)]
        out: PathBuf,
        /// Полуширина коридора вокруг трека, км.
        #[arg(long, default_value_t = 5.0)]
        buffer_km: f64,
        /// Минимальный зум.
        #[arg(long, default_value_t = 0)]
        min_zoom: u8,
        /// Максимальный зум.
        #[arg(long, default_value_t = 15)]
        max_zoom: u8,
        /// Максимальный размер одного Range-запроса, байт.
        #[arg(long, default_value_t = 16_384)]
        chunk_size: usize,
        /// Число потоков загрузки листьев и тайлов.
        #[arg(long, default_value_t = 12)]
        concurrency: usize,
        /// Манифест (JSON). По умолчанию <out>.json.
        #[arg(long)]
        manifest: Option<PathBuf>,
    },
    /// Проверить локальный PMTiles-пак и вывести сводку.
    Inspect {
        /// Путь к .pmtiles.
        pack: PathBuf,
    },
}

fn main() -> ExitCode {
    let cli = Cli::parse();
    let res = match cli.command {
        Command::Extract {
            url,
            gpx,
            out,
            buffer_km,
            min_zoom,
            max_zoom,
            chunk_size,
            concurrency,
            manifest,
        } => cmd_extract(ExtractArgs {
            url,
            gpx,
            out,
            buffer_km,
            min_zoom,
            max_zoom,
            chunk_size,
            concurrency,
            manifest,
        }),
        Command::Inspect { pack } => cmd_inspect(&pack),
    };
    match res {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("packctl: {e}");
            ExitCode::FAILURE
        }
    }
}

// ---------------------------------------------------------------------------
// HTTP Range source через системный curl
// ---------------------------------------------------------------------------
//
// ureq в наших тестах зависал на ответах Source Cooperative (даже на 16 КБ),
// а curl с --http1.1 работает стабильно. Для Android-приложения транспорт свой
// (OkHttp + UniFFI), ядро от него не зависит.

struct CurlSource {
    url: String,
    max_attempts: u32,
    requests: AtomicU64,
    bytes: AtomicU64,
}

impl CurlSource {
    fn new(url: &str) -> Self {
        Self {
            url: url.to_string(),
            max_attempts: 5,
            requests: AtomicU64::new(0),
            bytes: AtomicU64::new(0),
        }
    }

    fn stats(&self) -> (u64, u64) {
        (
            self.requests.load(Ordering::Relaxed),
            self.bytes.load(Ordering::Relaxed),
        )
    }
}

impl RangeSource for CurlSource {
    fn read_range(&self, offset: u64, length: usize) -> Result<Vec<u8>> {
        if length == 0 {
            return Ok(Vec::new());
        }
        let end = offset + length as u64 - 1;
        let range = format!("{offset}-{end}");
        let mut last_err = String::new();

        for attempt in 0..self.max_attempts {
            if attempt > 0 {
                thread::sleep(Duration::from_millis(400 * (1 << (attempt - 1))));
            }
            self.requests.fetch_add(1, Ordering::Relaxed);
            let out = std::process::Command::new("curl")
                .args([
                    "-sS",
                    "--http1.1",
                    "-m",
                    "25",
                    "-r",
                    &range,
                    "-w",
                    "%{http_code}",
                    &self.url,
                ])
                .output();
            let out = match out {
                Ok(o) => o,
                Err(e) => {
                    return Err(PackError::Source(format!("не удалось запустить curl: {e}")));
                }
            };
            let stdout = out.stdout;
            // curl -w добавляет код ответа в конец тела; тело бинарное.
            let (body, status) = if stdout.len() >= 3 {
                let (b, s) = stdout.split_at(stdout.len() - 3);
                (b, std::str::from_utf8(s).unwrap_or("???").to_string())
            } else {
                (&[][..], "???".to_string())
            };
            let ok_status = status == "206" || (status == "200" && offset == 0);
            if out.status.success() && ok_status && body.len() == length {
                self.bytes.fetch_add(length as u64, Ordering::Relaxed);
                return Ok(body.to_vec());
            }
            let stderr = String::from_utf8_lossy(&out.stderr);
            last_err = if !out.status.success() {
                format!("curl exit {:?}: {}", out.status.code(), stderr.trim())
            } else if !ok_status {
                format!("HTTP {status} for {range}")
            } else {
                format!("got {} bytes instead of {length} for {range}", body.len())
            };
            // 4xx (кроме 429) повторять бессмысленно.
            if status.starts_with('4') && status != "429" {
                break;
            }
        }
        Err(PackError::Source(format!(
            "failed after up to {} attempts: {last_err}",
            self.max_attempts
        )))
    }
}

// ---------------------------------------------------------------------------
// extract
// ---------------------------------------------------------------------------

struct ExtractArgs {
    url: String,
    gpx: PathBuf,
    out: PathBuf,
    buffer_km: f64,
    min_zoom: u8,
    max_zoom: u8,
    chunk_size: usize,
    concurrency: usize,
    manifest: Option<PathBuf>,
}

#[derive(Debug, Serialize)]
struct ExtractManifest {
    source_url: String,
    source_name: Option<String>,
    source_version: Option<String>,
    gpx: String,
    track_name: Option<String>,
    buffer_km: f64,
    min_zoom: u8,
    max_zoom: u8,
    requested_tiles: usize,
    missing_tiles: usize,
    packed_tiles: usize,
    source_leaf_dirs: usize,
    output_bytes: usize,
    output_sha256: String,
    http_requests: u64,
    http_bytes: u64,
    chunk_size: usize,
}

fn print_progress(p: ExtractProgress) {
    match p.phase {
        ExtractPhase::Leaves => println!("leaf {}/{}", p.done, p.total),
        ExtractPhase::Tiles => {
            if p.total > 0 && (p.done.is_multiple_of(100) || p.done == p.total) {
                println!("тайлы: {}/{}", p.done, p.total);
            }
        }
        ExtractPhase::Building => {
            if p.done == 0 {
                println!("сборка пака…");
            }
        }
    }
}

fn cmd_extract(args: ExtractArgs) -> Result<()> {
    let gpx = read_gpx_file(&args.gpx).map_err(|e| PackError::Format(e.to_string()))?;
    let points: Vec<(f64, f64)> = gpx
        .tracks
        .iter()
        .flat_map(|t| t.points())
        .map(|p| (p.lat, p.lon))
        .collect();
    if points.is_empty() {
        return Err(PackError::Format("в GPX нет точек трека".into()));
    }
    let track_name = gpx.tracks.first().and_then(|t| t.name.clone());

    let curl = Arc::new(CurlSource::new(&args.url));
    let source: Arc<dyn RangeSource> = curl.clone();
    let spec = ExtractSpec {
        source_url: args.url.clone(),
        track_points: points,
        buffer_m: args.buffer_km * 1000.0,
        min_zoom: args.min_zoom,
        max_zoom: args.max_zoom,
        chunk_size: args.chunk_size,
        concurrency: args.concurrency,
    };
    println!(
        "извлечение: коридор {:.1} км, z{}–{}, порция {} Б, потоков {}",
        args.buffer_km, args.min_zoom, args.max_zoom, args.chunk_size, args.concurrency
    );

    let outcome = extract_pack(source, &spec, &|p| print_progress(p))?;

    if let Some(parent) = args.out.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    fs::write(&args.out, &outcome.pack)?;

    let (http_requests, http_bytes) = curl.stats();
    let manifest = ExtractManifest {
        source_url: args.url.clone(),
        source_name: outcome.source_name.clone(),
        source_version: outcome.source_version.clone(),
        gpx: args.gpx.display().to_string(),
        track_name,
        buffer_km: args.buffer_km,
        min_zoom: args.min_zoom,
        max_zoom: args.max_zoom,
        requested_tiles: outcome.requested_tiles,
        missing_tiles: outcome.missing_tiles,
        packed_tiles: outcome.resolved_tiles,
        source_leaf_dirs: outcome.source_leaf_dirs,
        output_bytes: outcome.pack.len(),
        output_sha256: sha256_hex(&outcome.pack),
        http_requests,
        http_bytes,
        chunk_size: args.chunk_size,
    };
    let manifest_path = args.manifest.unwrap_or_else(|| {
        let mut p = args.out.clone().into_os_string();
        p.push(".json");
        PathBuf::from(p)
    });
    fs::write(
        &manifest_path,
        serde_json::to_vec_pretty(&manifest).unwrap(),
    )?;

    println!(
        "готово: {} ({} тайлов, отсутствует {}, исходных leaf-директорий {}, {:.2} МБ; HTTP: {} запросов / {:.2} МБ)",
        args.out.display(),
        outcome.resolved_tiles,
        outcome.missing_tiles,
        outcome.source_leaf_dirs,
        outcome.pack.len() as f64 / 1_048_576.0,
        http_requests,
        http_bytes as f64 / 1_048_576.0
    );
    println!("манифест: {}", manifest_path.display());
    Ok(())
}

// ---------------------------------------------------------------------------
// inspect
// ---------------------------------------------------------------------------

fn cmd_inspect(path: &Path) -> Result<()> {
    let bytes = fs::read(path)?;
    let file_size = bytes.len();
    let archive = RemoteArchive::open(MemorySource::new(bytes), 16_384)?;
    let h = *archive.header();
    let root = archive.read_root()?;
    let mut leaf_entries = 0usize;
    let mut leaves = 0usize;
    for e in &root {
        if e.run_length == 0 {
            leaves += 1;
            let entries = archive.read_leaf(e)?;
            leaf_entries += entries.len();
        }
    }
    let meta: serde_json::Value = serde_json::from_slice(&archive.read_metadata_raw()?)
        .map_err(|e| PackError::Format(format!("метаданные не JSON: {e}")))?;

    let summary = serde_json::json!({
        "file": path.display().to_string(),
        "file_bytes": file_size,
        "name": meta.get("name"),
        "version": meta.get("version"),
        "attribution": meta.get("attribution"),
        "min_zoom": h.min_zoom,
        "max_zoom": h.max_zoom,
        "center_zoom": h.center_zoom,
        "bounds_lon_lat": [
            h.min_lon_e7 as f64 / 1e7, h.min_lat_e7 as f64 / 1e7,
            h.max_lon_e7 as f64 / 1e7, h.max_lat_e7 as f64 / 1e7
        ],
        "addressed_tiles_count": h.addressed_tiles_count,
        "tile_entries_count": h.tile_entries_count,
        "tile_contents_count": h.tile_contents_count,
        "tile_compression": h.tile_compression,
        "internal_compression": h.internal_compression,
        "tile_type": h.tile_type,
        "clustered": h.clustered,
        "root_entries": root.len(),
        "leaf_dirs": leaves,
        "leaf_entries_total": leaf_entries,
    });
    println!(
        "{}",
        serde_json::to_string_pretty(&summary).map_err(|e| PackError::Format(e.to_string()))?
    );
    Ok(())
}

// ---------------------------------------------------------------------------
// SHA-256 (небольшая реализация, чтобы не тянуть крейт)
// ---------------------------------------------------------------------------

fn sha256_hex(data: &[u8]) -> String {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4,
        0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe,
        0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f,
        0x4a7484aa, 0x5cb0a9dc, 0x76f988da, 0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7,
        0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc,
        0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b,
        0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070, 0x19a4c116,
        0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7,
        0xc67178f2,
    ];
    let mut h: [u32; 8] = [
        0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab,
        0x5be0cd19,
    ];
    let bit_len = (data.len() as u64).wrapping_mul(8);
    let mut msg = data.to_vec();
    msg.push(0x80);
    while msg.len() % 64 != 56 {
        msg.push(0);
    }
    msg.extend_from_slice(&bit_len.to_be_bytes());
    for chunk in msg.as_chunks::<64>().0 {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes(chunk[i * 4..i * 4 + 4].try_into().unwrap());
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16]
                .wrapping_add(s0)
                .wrapping_add(w[i - 7])
                .wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut hh] = h;
        for i in 0..64 {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let t1 = hh
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let t2 = s0.wrapping_add(maj);
            hh = g;
            g = f;
            f = e;
            e = d.wrapping_add(t1);
            d = c;
            c = b;
            b = a;
            a = t1.wrapping_add(t2);
        }
        for (slot, val) in h.iter_mut().zip([a, b, c, d, e, f, g, hh]) {
            *slot = slot.wrapping_add(val);
        }
    }
    h.iter().map(|v| format!("{v:08x}")).collect()
}

#[cfg(test)]
mod tests {
    use super::sha256_hex;

    #[test]
    fn sha256_known_vectors() {
        assert_eq!(
            sha256_hex(b""),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(
            sha256_hex(b"abc"),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
    }
}
