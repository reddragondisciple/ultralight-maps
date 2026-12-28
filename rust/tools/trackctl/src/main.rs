//! Небольшая утилита для проверки треков и ядра track-core.

use std::path::PathBuf;
use std::process::ExitCode;

use clap::{Parser, Subcommand};
use serde::Serialize;
use ultralight_track_core::{read_gpx_file, track_stats, waypoint_distances};

#[derive(Parser, Debug)]
#[command(name = "trackctl", about = "Утилиты для GPX-треков Ultralight Maps")]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand, Debug)]
enum Command {
    /// Посчитать статистику по GPX-файлу и вывести JSON.
    Stats {
        /// Путь к GPX-файлу.
        gpx: PathBuf,
        /// Окно сглаживания высоты в точках (1 — без сглаживания).
        #[arg(long, default_value_t = 9)]
        smooth_window: usize,
    },
}

#[derive(Serialize)]
struct StatsOutput {
    file: String,
    tracks: Vec<ultralight_track_core::TrackStats>,
    waypoints: Vec<ultralight_track_core::WaypointDistance>,
}

fn main() -> ExitCode {
    let cli = Cli::parse();
    match cli.command {
        Command::Stats { gpx, smooth_window } => match run_stats(&gpx, smooth_window) {
            Ok(()) => ExitCode::SUCCESS,
            Err(e) => {
                eprintln!("trackctl: {e}");
                ExitCode::FAILURE
            }
        },
    }
}

fn run_stats(path: &PathBuf, smooth_window: usize) -> Result<(), Box<dyn std::error::Error>> {
    let gpx = read_gpx_file(path)?;
    let tracks: Vec<_> = gpx
        .tracks
        .iter()
        .map(|t| track_stats(t, smooth_window))
        .collect();

    // Путевые точки привязываем к первому треку (в наших файлах он один).
    let waypoints = match gpx.tracks.first() {
        Some(track) => waypoint_distances(track, &gpx.waypoints),
        None => Vec::new(),
    };

    let out = StatsOutput {
        file: path.display().to_string(),
        tracks,
        waypoints,
    };
    println!("{}", serde_json::to_string_pretty(&out)?);
    Ok(())
}
