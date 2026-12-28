# Энергоспайк: скрипты

Отчёт: [`docs/energy-spike.md`](../../docs/energy-spike.md).

`energy_probe.py` измеряет через `adb`:

- новые кадры SurfaceView-слоя приложения (`dumpsys SurfaceFlinger --latency`);
- CPU процесса и потоков (`/proc/<pid>/stat`, `/proc/<pid>/task/*/stat`);
- сценарий активных свайпов для сравнения.

Требуется подключённое устройство с запущенным `dev.ultralightmaps.app` на переднем плане.

```sh
python3 energy_probe.py idle   --seconds 40 --out out/idle40.json
python3 energy_probe.py active --seconds 10 --out out/active.json
```

Результаты замеров 2026-12-28 лежат в `out/` (`idle.json`, `idle40.json`, `active.json`).
