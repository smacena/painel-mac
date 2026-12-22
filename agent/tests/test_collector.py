"""Testes do coletor (seção 13.1): disco Data nobrowse, rede, bateria None."""

import sys
from collections import namedtuple
from types import SimpleNamespace
from unittest.mock import patch

import psutil

from painelmac.collector import Collector, battery_from_psutil, filter_partitions, network_rates

Partition = namedtuple("Partition", ["device", "mountpoint", "fstype", "opts"])


def mac_partitions():
    return [
        Partition("/dev/disk3s1", "/", "apfs", "ro"),
        Partition("/dev/disk3s5", "/System/Volumes/Data", "apfs", "rw,nobrowse"),
        Partition("/dev/disk3s2", "/System/Volumes/Preboot", "apfs", "rw,nobrowse"),
        Partition("/dev/disk3s6", "/System/Volumes/VM", "apfs", "rw,nobrowse"),
        Partition("/dev/disk4s1", "/Volumes/Recovery", "apfs", "rw,nobrowse"),
        Partition(
            "/dev/disk5s1",
            "/Library/Developer/CoreSimulator/Volumes/iOS",
            "apfs",
            "rw,nobrowse",
        ),
        Partition("/dev/disk6s1", "/Volumes/Backup", "apfs", "rw"),
    ]


def test_primary_disk_data_even_with_nobrowse():
    kept = [p.mountpoint for p in filter_partitions(mac_partitions())]
    assert kept[0] == "/System/Volumes/Data"
    assert "/Volumes/Backup" in kept
    assert "/" not in kept  # volume selado fora quando existe o de dados
    assert not any("Recovery" in mount for mount in kept)
    assert not any("CoreSimulator" in mount for mount in kept)
    assert not any("Preboot" in mount or mount.endswith("/VM") for mount in kept)


def test_root_listed_when_no_data_volume():
    partitions = [Partition("/dev/disk1", "/", "ext4", "rw")]
    kept = [p.mountpoint for p in filter_partitions(partitions)]
    assert kept == ["/"]


def test_network_rate_never_negative():
    upload, download = network_rates((1000, 2000, 10.0), 500, 100, 11.0)
    assert upload == 0.0
    assert download == 0.0
    upload, download = network_rates((1000, 2000, 10.0), 3000, 6000, 12.0)
    assert upload == 1000.0
    assert download == 2000.0
    assert network_rates(None, 10, 10, 1.0) == (0.0, 0.0)


def test_battery_none_and_unknown_times():
    assert battery_from_psutil(None) is None
    Battery = namedtuple("Battery", ["percent", "secsleft", "power_plugged"])
    unknown = battery_from_psutil(Battery(80, psutil.POWER_TIME_UNKNOWN, True))
    assert unknown is not None
    assert unknown.percent == 80
    assert unknown.plugged is True
    assert unknown.secs_left is None
    unlimited = battery_from_psutil(Battery(100, psutil.POWER_TIME_UNLIMITED, True))
    assert unlimited is not None and unlimited.secs_left is None
    discharging = battery_from_psutil(Battery(55, 14400, False))
    assert discharging is not None and discharging.secs_left == 14400


def test_sample_fields_and_ranges():
    collector = Collector()
    sample = collector.sample()
    assert 0 <= sample.cpu.percent <= 100
    assert sample.cpu.per_core
    assert all(0 <= value <= 100 for value in sample.cpu.per_core)
    assert len(sample.cpu.load_avg) == 3
    assert sample.memory.total > 0
    assert 0 <= sample.memory.percent <= 100
    assert sample.network.upload_bps >= 0
    assert sample.network.download_bps >= 0
    assert sample.uptime_seconds >= 0
    assert sample.timestamp.endswith("Z")


def test_sample_battery_none_on_desktop():
    collector = Collector()
    with patch("painelmac.collector.psutil.sensors_battery", return_value=None):
        sample = collector.sample()
    assert sample.battery is None


def test_processes_sorted_and_limited():
    collector = Collector()
    processes = collector.processes(sort="memory", limit=5)
    assert len(processes) <= 5
    memories = [p.memory_bytes for p in processes]
    assert memories == sorted(memories, reverse=True)


def test_static_info_shape():
    info = Collector().static_info()
    for key in ("os", "arch", "chip", "model", "cores_physical", "cores_logical",
                "memory_total", "agent_version", "battery"):
        assert key in info
    assert info["memory_total"] > 0


# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


# --------------------------------------------------------------- item 18
def test_temperature_sudo_n_cache_and_silent_failure(monkeypatch):
    from painelmac.collector import Collector

    monkeypatch.setattr(sys, "platform", "darwin")
    collector = Collector(enable_temperature=True)
    calls = []

    def fake_run(command, **kwargs):
        calls.append(command)
        return SimpleNamespace(stdout="CPU die temperature: 55.25 C\n")

    with patch("painelmac.collector.subprocess.run", side_effect=fake_run):
        collector._refresh_temperature()
    assert calls == [["sudo", "-n", "/usr/bin/powermetrics",
                      "--samplers", "smc", "-n", "1"]]
    assert collector._temperature() == 55.2  # cache, sem nova chamada
    assert len(calls) == 1

    def failing_run(command, **kwargs):
        raise OSError("sem sudo")

    with patch("painelmac.collector.subprocess.run", side_effect=failing_run):
        collector._refresh_temperature()
    assert collector._temperature_cache[1] is None


def test_temperature_thread_failure_releases_flag(monkeypatch):
    import sys

    from painelmac import collector as collector_module
    from painelmac.collector import Collector

    monkeypatch.setattr(sys, "platform", "darwin")
    collector = Collector(enable_temperature=True)
    collector._temperature_refreshing = True

    def boom(*args, **kwargs):
        raise RuntimeError("inesperado")

    with patch.object(collector_module.subprocess, "run", boom):
        collector._refresh_temperature()
    assert collector._temperature_refreshing is False
    assert collector._temperature_cache[1] is None
