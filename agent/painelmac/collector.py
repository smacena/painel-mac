"""Coletor de métricas com psutil (seção 6.3).

O disco principal é ``/System/Volumes/Data`` quando existe — mesmo com a
marca ``nobrowse`` (exceção obrigatória, seção 3.1) — porque ``/`` é o volume
de sistema selado e somente leitura do APFS.
"""

from __future__ import annotations

import contextlib
import logging
import os
import platform
import subprocess
import sys
import threading
import time
from typing import Any, Protocol

import psutil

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

logger = logging.getLogger("painelmac.collector")

PRIMARY_MOUNT = "/System/Volumes/Data"
IGNORED_MOUNTS = {
    "/System/Volumes/VM",
    "/System/Volumes/Preboot",
    "/System/Volumes/Update",
    "/System/Volumes/xarts",
    "/System/Volumes/iSCPreboot",
    "/System/Volumes/Hardware",
    "/private/var/vm",
}


class CollectorProtocol(Protocol):
    """Interface do coletor (o modo demonstração implementa a mesma)."""

    def sample(self) -> StatsResponse: ...

    def processes(self, sort: str = "cpu", limit: int = 15) -> list[ProcessInfo]: ...

    def static_info(self) -> dict[str, Any]: ...

    def has_battery(self) -> bool: ...


def filter_partitions(partitions: list[Any]) -> list[Any]:
    """Filtra volumes conforme a seção 6.3, com exceção para o disco principal."""
    mounts = [getattr(p, "mountpoint", "") for p in partitions]
    has_primary = PRIMARY_MOUNT in mounts
    kept: list[Any] = []
    for partition in partitions:
        mount = getattr(partition, "mountpoint", "")
        opts = getattr(partition, "opts", "") or ""
        if mount == PRIMARY_MOUNT:
            kept.append(partition)  # exceção: entra mesmo com nobrowse
            continue
        if mount in IGNORED_MOUNTS:
            continue
        if "nobrowse" in opts:
            continue
        if mount == "/" and has_primary:
            continue  # volume selado só entra se não houver o de dados
        if mount.startswith("/System/Volumes/") or mount.startswith("/private/"):
            continue
        kept.append(partition)
    kept.sort(key=lambda p: (getattr(p, "mountpoint", "") != PRIMARY_MOUNT,
                             getattr(p, "mountpoint", "")))
    return kept


def network_rates(
    previous: tuple[int, int, float] | None,
    bytes_sent: int,
    bytes_recv: int,
    now: float,
) -> tuple[float, float]:
    """Taxa em bytes/s; nunca negativa (contador reiniciado vira 0)."""
    if previous is None:
        return (0.0, 0.0)
    prev_sent, prev_recv, prev_time = previous
    elapsed = now - prev_time
    if elapsed <= 0:
        return (0.0, 0.0)
    upload = max(0, bytes_sent - prev_sent) / elapsed
    download = max(0, bytes_recv - prev_recv) / elapsed
    return (round(upload, 1), round(download, 1))


def battery_from_psutil(raw: Any) -> BatteryInfo | None:
    """Converte ``sensors_battery()``; ``None`` em Mac de mesa."""
    if raw is None:
        return None
    secs_left = raw.secsleft
    if secs_left in (psutil.POWER_TIME_UNKNOWN, psutil.POWER_TIME_UNLIMITED) or secs_left < 0:
        secs_left = None
    return BatteryInfo(
        percent=int(round(raw.percent)),
        plugged=bool(raw.power_plugged),
        secs_left=int(secs_left) if secs_left is not None else None,
    )


def temperature_supported(
    machine: str | None = None, system: str | None = None
) -> bool:
    """Temperatura só em Mac Intel (N16).

    A leitura usa ``powermetrics --samplers smc``, amostrador dos Macs
    Intel; no Apple Silicon (arm64) ele não entrega a temperatura da
    CPU. Em arm64 o recurso é informado como indisponível
    (``features.temperature = false``) mesmo se a configuração pedir.
    """
    os_name = (system if system is not None else sys.platform).lower()
    arch = (machine if machine is not None else platform.machine()).lower()
    return os_name == "darwin" and arch not in ("arm64", "aarch64")


def _sysctl(name: str) -> str | None:
    if sys.platform != "darwin":
        return None
    try:
        result = subprocess.run(
            ["sysctl", "-n", name], capture_output=True, text=True, timeout=2, check=False
        )
    except (OSError, subprocess.TimeoutExpired):
        return None
    value = result.stdout.strip()
    return value or None


class Collector:
    """Lê as métricas reais da máquina."""

    def __init__(self, enable_temperature: bool = False) -> None:
        self.enable_temperature = enable_temperature
        self._temperature_cache: tuple[float, float | None] | None = None
        self._temperature_lock = threading.Lock()
        self._temperature_refreshing = False
        self._temperature_warned = False
        self._prev_network: tuple[int, int, float] | None = None
        self._process_objects: dict[int, psutil.Process] = {}
        self._process_cache: tuple[float, list[ProcessInfo]] | None = None
        self._processes_lock = threading.Lock()
        self._static_cache: dict[str, Any] | None = None
        with contextlib.suppress(Exception):
            psutil.cpu_percent(interval=None, percpu=True)  # aquecimento

    # -- amostra ---------------------------------------------------------
    def sample(self) -> StatsResponse:
        now = time.time()
        per_core = [round(float(v), 1) for v in psutil.cpu_percent(interval=None, percpu=True)]
        cpu_percent = round(sum(per_core) / len(per_core), 1) if per_core else 0.0
        try:
            load_avg = [round(float(v), 2) for v in os.getloadavg()]
        except (OSError, AttributeError):
            load_avg = [0.0, 0.0, 0.0]
        freq_mhz: float | None = None
        try:
            freq = psutil.cpu_freq()
            if freq is not None and freq.current:
                freq_mhz = round(float(freq.current), 1)
        except Exception:
            freq_mhz = None

        virtual = psutil.virtual_memory()
        swap = psutil.swap_memory()
        # N12: no macOS o psutil calcula `used` como ativa+fixa, mas o
        # percentual como (total-disponível)/total — "X de Y" não batia
        # com o %. Enviar used = total-available mantém os dois coerentes
        # (contrato inalterado).
        memory_total = int(virtual.total)
        memory_used = min(
            memory_total, max(0, memory_total - int(virtual.available))
        )
        memory = MemoryInfo(
            total=memory_total,
            used=memory_used,
            available=int(virtual.available),
            percent=round(float(virtual.percent), 1),
            swap_total=int(swap.total),
            swap_used=int(swap.used),
            swap_percent=round(float(swap.percent), 1),
        )

        counters = psutil.net_io_counters()
        bytes_sent = int(counters.bytes_sent) if counters else 0
        bytes_recv = int(counters.bytes_recv) if counters else 0
        monotonic = time.monotonic()
        upload, download = network_rates(self._prev_network, bytes_sent, bytes_recv, monotonic)
        self._prev_network = (bytes_sent, bytes_recv, monotonic)

        battery = None
        try:
            battery = battery_from_psutil(psutil.sensors_battery())
        except Exception:
            battery = None

        return StatsResponse(
            timestamp=iso_utc(now),
            cpu=CpuInfo(
                percent=cpu_percent, per_core=per_core, load_avg=load_avg, freq_mhz=freq_mhz
            ),
            memory=memory,
            disks=self._disks(),
            network=NetworkInfo(
                bytes_sent=bytes_sent,
                bytes_recv=bytes_recv,
                upload_bps=upload,
                download_bps=download,
            ),
            battery=battery,
            temperature=self._temperature(),
            uptime_seconds=max(0, int(now - psutil.boot_time())),
        )

    def _disks(self) -> list[DiskInfo]:
        try:
            partitions = psutil.disk_partitions(all=False)
        except Exception:
            partitions = []
        disks: list[DiskInfo] = []
        for partition in filter_partitions(partitions):
            mount = partition.mountpoint
            try:
                usage = psutil.disk_usage(mount)
            except (OSError, PermissionError):
                continue
            label = "Macintosh HD" if mount == PRIMARY_MOUNT else (os.path.basename(mount) or mount)
            disks.append(
                DiskInfo(
                    mount=mount,
                    label=label,
                    total=int(usage.total),
                    used=int(usage.used),
                    free=int(usage.free),
                    percent=round(float(usage.percent), 1),
                    primary=False,
                )
            )
        if disks:
            primary = next((d for d in disks if d.mount == PRIMARY_MOUNT), disks[0])
            primary.primary = True
        return disks

    def _temperature(self) -> float | None:
        """Temperatura com cache de ~30 s, sem bloquear a amostra.

        ``powermetrics`` exige root: ``sudo -n`` falha na hora (sem pedir
        senha) se não houver regra NOPASSWD, e a falha vira ``None``
        silencioso. A leitura roda em thread; a amostra usa o cache.
        """
        if not self.enable_temperature:
            return None
        if not temperature_supported():
            # N16: arm64 (Apple Silicon) não tem o amostrador smc do
            # powermetrics; nem tenta (sem sudo à toa) e avisa uma vez.
            if not self._temperature_warned:
                self._temperature_warned = True
                logger.warning(
                    "Temperatura indisponível nesta máquina (%s/%s): a "
                    "leitura via powermetrics --samplers smc é de Macs "
                    "Intel; no Apple Silicon (arm64) o recurso fica "
                    "desligado mesmo com enable_temperature ligado.",
                    sys.platform, platform.machine(),
                )
            return None
        now = time.monotonic()
        with self._temperature_lock:
            cache = self._temperature_cache
            stale = cache is None or now - cache[0] >= 30.0
            if stale and not self._temperature_refreshing:
                self._temperature_refreshing = True
                try:
                    threading.Thread(
                        target=self._refresh_temperature,
                        name="painelmac-temperature",
                        daemon=True,
                    ).start()
                except Exception:
                    self._temperature_refreshing = False
            return cache[1] if cache else None

    def _refresh_temperature(self) -> None:
        value: float | None = None
        try:
            result = subprocess.run(
                ["sudo", "-n", "/usr/bin/powermetrics", "--samplers", "smc", "-n", "1"],
                capture_output=True, text=True, timeout=2, check=False,
            )
            value = _parse_temperature(result.stdout)
        except Exception:
            value = None
        finally:
            # A flag SEMPRE destrava, mesmo com erro inesperado: senão a
            # temperatura nunca mais é tentada até reiniciar o agente.
            with self._temperature_lock:
                self._temperature_cache = (time.monotonic(), value)
                self._temperature_refreshing = False

    # -- processos -------------------------------------------------------
    def processes(self, sort: str = "cpu", limit: int = 15) -> list[ProcessInfo]:
        # Trava + cache: N chamadas concorrentes viram 1 varredura; as
        # demais esperam (na thread do executor dedicado) e pegam o cache.
        with self._processes_lock:
            return self._processes_locked(sort, limit)

    def _processes_locked(self, sort: str, limit: int) -> list[ProcessInfo]:
        now = time.monotonic()
        if self._process_cache and now - self._process_cache[0] < 2.0:
            cached = self._process_cache[1]
            return _sort_processes(cached, sort)[:limit]
        cores = psutil.cpu_count(logical=True) or 1
        memory_total = psutil.virtual_memory().total or 1
        results: list[ProcessInfo] = []
        seen: set[int] = set()
        for proc in psutil.process_iter(["pid", "name", "username"]):
            try:
                pid = int(proc.info["pid"])
                seen.add(pid)
                known = self._process_objects.get(pid)
                if known is None:
                    known = proc
                    self._process_objects[pid] = proc
                    known.cpu_percent(interval=None)  # aquecimento
                    cpu = 0.0
                else:
                    cpu = known.cpu_percent(interval=None) / cores
                memory_bytes = int(known.memory_info().rss)
                results.append(
                    ProcessInfo(
                        pid=pid,
                        name=str(proc.info.get("name") or "?"),
                        cpu_percent=round(min(100.0, max(0.0, cpu)), 1),
                        memory_bytes=memory_bytes,
                        memory_percent=round(memory_bytes / memory_total * 100, 1),
                        user=proc.info.get("username"),
                    )
                )
            except (psutil.NoSuchProcess, psutil.AccessDenied, psutil.ZombieProcess):
                continue
        self._process_objects = {
            pid: proc for pid, proc in self._process_objects.items() if pid in seen
        }
        self._process_cache = (now, results)
        return _sort_processes(results, sort)[:limit]

    # -- informações estáticas ------------------------------------------
    def has_battery(self) -> bool:
        try:
            return psutil.sensors_battery() is not None
        except Exception:
            return False

    def static_info(self) -> dict[str, Any]:
        if self._static_cache is not None:
            return dict(self._static_cache)
        mac_version = platform.mac_ver()[0]
        os_name = f"macOS {mac_version}" if mac_version else (
            f"{platform.system()} {platform.release()}".strip()
        )
        chip = _sysctl("machdep.cpu.brand_string") or platform.processor() or platform.machine()
        model = _sysctl("hw.model") or platform.machine()
        info: dict[str, Any] = {
            "os": os_name,
            "arch": platform.machine(),
            "chip": chip,
            "model": model,
            "cores_physical": psutil.cpu_count(logical=False) or psutil.cpu_count() or 1,
            "cores_logical": psutil.cpu_count(logical=True) or 1,
            "memory_total": int(psutil.virtual_memory().total),
            "agent_version": __version__,
            "battery": self.has_battery(),
        }
        self._static_cache = info
        return dict(info)


def _sort_processes(processes: list[ProcessInfo], sort: str) -> list[ProcessInfo]:
    if sort == "memory":
        return sorted(processes, key=lambda p: p.memory_bytes, reverse=True)
    return sorted(processes, key=lambda p: p.cpu_percent, reverse=True)


def _parse_temperature(output: str) -> float | None:
    for line in output.splitlines():
        if "CPU die temperature" in line:
            for token in line.replace(":", " ").split():
                try:
                    return round(float(token), 1)
                except ValueError:
                    continue
    return None
