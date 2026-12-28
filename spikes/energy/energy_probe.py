#!/usr/bin/env python3
"""Замер энергии/активности MapLibre на Android-устройстве через adb.

Что измеряем:
  * кадры, поставленные в очередь SurfaceView-слоя приложения (SurfaceFlinger --latency);
  * CPU процесса и потоков приложения (/proc/<pid>/stat, /proc/<pid>/task/*/stat);
  * для сравнения — сценарий активных свайпов по карте.

Ограничения:
  * абсолютный ток батареи через sysfs на тестовом OnePlus недоступен (permission denied),
    а устройство может стоять на зарядке; поэтому используем кадры и CPU как прокси.
  * USER_HZ в Android bionic равен 100.

Использование:
  python3 energy_probe.py idle --seconds 20 --out result.json
  python3 energy_probe.py active --seconds 10 --out result.json
  (нужен подключённый adb-девайс и запущенное приложение dev.ultralightmaps.app)
"""
import argparse
import json
import re
import subprocess
import time

PKG = "dev.ultralightmaps.app"
CLK_TCK = 100.0


def sh(cmd: str) -> str:
    return subprocess.run(["adb", "shell", cmd], capture_output=True, text=True).stdout


def adb(args: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(["adb", *args], capture_output=True, text=True)


def get_pid() -> str:
    pids = sh(f"pidof {PKG}").split()
    if not pids:
        raise SystemExit(f"{PKG} не запущен (pidof пуст)")
    return pids[0]


def find_layer() -> str | None:
    """Имя BLAST-слоя SurfaceView приложения для dumpsys SurfaceFlinger --latency."""
    out = sh("dumpsys SurfaceFlinger --list")
    for line in out.splitlines():
        if f"SurfaceView[{PKG}/" in line and "(BLAST)#" in line:
            # RequestedLayerState{<name> parentId=...}
            m = re.search(r"RequestedLayerState\{(.*?) parentId=", line)
            if m:
                return m.group(1)
    return None


def frame_rows(layer: str) -> list[tuple[int, int, int]]:
    out = sh(f"dumpsys SurfaceFlinger --latency '{layer}'").strip().splitlines()
    rows = []
    for line in out[1:]:
        parts = line.split()
        if len(parts) == 3:
            rows.append(tuple(int(x) for x in parts))
    return [r for r in rows if 0 < r[1] < (1 << 62)]


def parse_stat(text: str) -> tuple[str, int, int, int]:
    m = re.match(r"(\d+) \((.*)\) (.*)", text.strip())
    rest = m.group(3).split()
    return m.group(2), int(rest[11]), int(rest[12]), int(rest[17])


def read_proc(pid: str):
    comm, utime, stime, _ = parse_stat(sh(f"cat /proc/{pid}/stat"))
    tids = sh(f"ls /proc/{pid}/task").split()
    cmd = "; ".join(f"echo '@@{t}'; cat /proc/{pid}/task/{t}/stat" for t in tids)
    raw = sh(cmd)
    threads: dict[str, tuple[str, int, int]] = {}
    cur = None
    for line in raw.splitlines():
        line = line.strip()
        if line.startswith("@@"):
            cur = line[2:]
        elif cur and line:
            try:
                c, tu, ts, _ = parse_stat(line)
                threads[cur] = (c, tu, ts)
            except Exception:
                pass
    return {"comm": comm, "ticks": (utime, stime), "threads": threads, "tids": tids}


def device_state() -> dict:
    battery = sh("dumpsys battery")
    level = re.search(r"level:\s*(\d+)", battery)
    status = re.search(r"status:\s*(\d+)", battery)
    usb = re.search(r"USB powered:\s*(\w+)", battery)
    ac = re.search(r"AC powered:\s*(\w+)", battery)
    power = sh("dumpsys power")
    saver = re.search(r"mSettingBatterySaverEnabled=(\w+)", power)
    model = sh("getprop ro.product.model").strip()
    release = sh("getprop ro.build.version.release").strip()
    return {
        "model": model,
        "android": release,
        "battery_level": int(level.group(1)) if level else None,
        "battery_status": int(status.group(1)) if status else None,
        "usb_powered": usb.group(1) if usb else None,
        "ac_powered": ac.group(1) if ac else None,
        "battery_saver": saver.group(1) if saver else None,
    }


def measure(args, mode: str) -> dict:
    pid = get_pid()
    layer = find_layer()
    if layer is None:
        raise SystemExit("SurfaceView-слой приложения не найден (приложение на переднем плане?)")

    # Ждём затухания кадров после входа/переключения.
    time.sleep(2.0)
    if mode == "active":
        # Разогреваем взаимодействие, чтобы кадры уже шли.
        adb(["shell", "input", "swipe", "540", "1500", "700", "1400", "200"])
        time.sleep(0.3)

    frames_a = frame_rows(layer)
    last_a = max((r[1] for r in frames_a), default=0)
    proc_a = read_proc(pid)
    t0 = time.time()

    if mode == "active":
        end = t0 + args.seconds
        while time.time() < end:
            adb(["shell", "input", "swipe", "540", "1500", "700", "1400", "250"])
            time.sleep(0.15)
    else:
        time.sleep(args.seconds)

    dt = time.time() - t0
    proc_b = read_proc(pid)
    frames_b = frame_rows(layer)
    last_b = max((r[1] for r in frames_b), default=0)

    # Новые кадры: уникальные actual-present метки новее последней из первого снимка.
    # Внимание: буфер SurfaceFlinger хранит только последние ~127 кадров, поэтому при
    # активном взаимодействии счётчик новых кадров упирается в размер буфера;
    # реальную частоту кадров в этом случае даёт buffer_fps по меткам последнего снимка.
    new_ts = {r[1] for r in frames_b if r[1] > last_a}
    new_frames = len(new_ts)
    buffer_ts = sorted({r[1] for r in frames_b})
    buffer_span_s = (buffer_ts[-1] - buffer_ts[0]) / 1e9 if len(buffer_ts) > 1 else 0.0
    intervals_ms = sorted((b - a) / 1e6 for a, b in zip(buffer_ts, buffer_ts[1:]))
    buffer_fps = (len(buffer_ts) - 1) / buffer_span_s if buffer_span_s > 0 else 0.0
    median_interval_ms = intervals_ms[len(intervals_ms) // 2] if intervals_ms else None

    du = proc_b["ticks"][0] - proc_a["ticks"][0]
    ds = proc_b["ticks"][1] - proc_a["ticks"][1]
    total = du + ds

    thread_rows = []
    for tid, (comm, tu, ts) in proc_b["threads"].items():
        prev = proc_a["threads"].get(tid)
        if not prev:
            continue
        d = (tu - prev[1]) + (ts - prev[2])
        if d > 0:
            thread_rows.append({"comm": comm, "tid": tid, "ticks": d, "cpu_pct": round(d / CLK_TCK / dt * 100, 1)})
    thread_rows.sort(key=lambda r: r["ticks"], reverse=True)

    result = {
        "mode": mode,
        "seconds": round(dt, 2),
        "device": device_state(),
        "pid": pid,
        "layer": layer,
        "frames": {
            "new_frames": new_frames,
            "new_frames_fps_lower_bound": round(new_frames / dt, 2),
            "buffer_fps": round(buffer_fps, 2),
            "buffer_span_s": round(buffer_span_s, 3),
            "median_interval_ms": round(median_interval_ms, 2) if median_interval_ms else None,
            "layer_buffer_rows": len(frames_b),
            "last_ts_before": last_a,
            "last_ts_after": last_b,
        },
        "cpu": {
            "ticks_user": du,
            "ticks_sys": ds,
            "pct_of_one_core": round(total / CLK_TCK / dt * 100, 2),
            "user_pct_of_one_core": round(du / CLK_TCK / dt * 100, 2),
            "sys_pct_of_one_core": round(ds / CLK_TCK / dt * 100, 2),
            "threads": thread_rows[:12],
        },
    }
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["idle", "active"])
    ap.add_argument("--seconds", type=float, default=15.0)
    ap.add_argument("--out")
    args = ap.parse_args()

    res = measure(args, args.mode)
    text = json.dumps(res, ensure_ascii=False, indent=2)
    print(text)
    if args.out:
        with open(args.out, "w", encoding="utf-8") as f:
            f.write(text + "\n")


if __name__ == "__main__":
    main()
