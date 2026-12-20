"""Modo demonstração (seção 17.4): dados fictícios com seed repetível."""

from __future__ import annotations

import math
import random
import time
from typing import Any

from . import __version__
from .models import (
    BatteryInfo,
    CpuInfo,
    DiskInfo,
    MemoryInfo,
    NetworkInfo,
    ProcessInfo,
    StatsResponse,
    iso_utc,
)

_PROCESS_NAMES = [
    "Google Chrome Helper", "Xcode", "Finder", "WindowServer", "kernel_task",
    "Spotify", "Terminal", "python3", "mds_stores", "Safari",
]


class DemoCollector:
    """Mesma interface do coletor real, com números fictícios determinísticos."""

    def __init__(self, seed: int = 42) -> None:
        self._random = random.Random(seed)
        self._tick = 0
        self._bytes_sent = 123_456_789
        self._bytes_recv = 987_654_321
        self._started = time.time()

    def sample(self) -> StatsResponse:
        self._tick += 1
        rng = self._random
        wave = 35 + 25 * math.sin(self._tick / 9.0)
        cpu = round(min(97.0, max(2.0, wave + rng.uniform(-8, 8))), 1)
        per_core = [
            round(min(100.0, max(0.0, cpu + rng.uniform(-18, 18))), 1) for _ in range(8)
        ]
        memory_total = 16 * 1024**3
        mem_percent = round(min(94.0, max(30.0, 62 + 10 * math.sin(self._tick / 25.0)
                                         + rng.uniform(-2, 2))), 1)
        memory_used = int(memory_total * mem_percent / 100)
        swap_total = 2 * 1024**3
        swap_used = int(swap_total * 0.25)
        upload = round(rng.uniform(2_000, 180_000), 1)
        download = round(rng.uniform(20_000, 3_400_000), 1)
        self._bytes_sent += int(upload)
        self._bytes_recv += int(download)
        disk_total = 460 * 1024**3
        disk_used = int(disk_total * 0.89)
        now = time.time()
        return StatsResponse(
            timestamp=iso_utc(now),
            cpu=CpuInfo(
                percent=cpu,
                per_core=per_core,
                load_avg=[round(cpu / 25, 2), round(cpu / 30, 2), round(cpu / 35, 2)],
                freq_mhz=None,
            ),
            memory=MemoryInfo(
                total=memory_total,
                used=memory_used,
                available=memory_total - memory_used,
                percent=mem_percent,
                swap_total=swap_total,
                swap_used=swap_used,
                swap_percent=25.0,
            ),
            disks=[
                DiskInfo(
                    mount="/System/Volumes/Data", label="Macintosh HD",
                    total=disk_total, used=disk_used, free=disk_total - disk_used,
                    percent=89.0, primary=True,
                )
            ],
            network=NetworkInfo(
                bytes_sent=self._bytes_sent, bytes_recv=self._bytes_recv,
                upload_bps=upload, download_bps=download,
            ),
            battery=BatteryInfo(percent=80, plugged=True, secs_left=None),
            temperature=None,
            uptime_seconds=int(3 * 86400 + (now - self._started)),
        )

    def processes(self, sort: str = "cpu", limit: int = 15) -> list[ProcessInfo]:
        rng = random.Random(self._tick)
        processes = [
            ProcessInfo(
                pid=400 + index * 17,
                name=name,
                cpu_percent=round(rng.uniform(0.1, 18.0), 1),
                memory_bytes=int(rng.uniform(80, 900) * 1024 * 1024),
                memory_percent=round(rng.uniform(0.5, 6.0), 1),
                user="sandro",
            )
            for index, name in enumerate(_PROCESS_NAMES)
        ]
        if sort == "memory":
            processes.sort(key=lambda p: p.memory_bytes, reverse=True)
        else:
            processes.sort(key=lambda p: p.cpu_percent, reverse=True)
        return processes[:limit]

    def has_battery(self) -> bool:
        return True

    def static_info(self) -> dict[str, Any]:
        return {
            "os": "macOS 27.2.1 (demonstração)",
            "arch": "arm64",
            "chip": "Apple M1",
            "model": "MacBookAir10,1",
            "cores_physical": 8,
            "cores_logical": 8,
            "memory_total": 16 * 1024**3,
            "agent_version": __version__,
            "battery": True,
        }
