"""Testes da janela agregada e da coleta adaptativa (seção 7.10)."""

import time

from fastapi.testclient import TestClient

from painelmac.config import Config, load_config
from painelmac.demo import DemoCollector
from painelmac.devices import PairingManager
from painelmac.history import History, compute_aggregate
from painelmac.models import HistoryPoint
from painelmac.server import create_app, effective_interval


def point(cpu, mem, up, down):
    return HistoryPoint(
        ts="2026-12-20T15:00:00Z", cpu=cpu, mem=mem, swap=0.0, disk=0.0,
        net_up=up, net_down=down, battery=None,
    )


def test_aggregate_average_and_peak():
    entries = [
        (1000.0, point(10.0, 50.0, 100.0, 1000.0)),
        (1005.0, point(70.0, 63.0, 300.0, 3000.0)),
        (1010.0, point(20.0, 55.0, 200.0, 2000.0)),
    ]
    aggregate = compute_aggregate(entries, seconds=30)
    assert aggregate is not None
    assert aggregate.samples == 3
    assert aggregate.cpu_avg == 33.3
    assert aggregate.cpu_max == 70.0
    assert aggregate.mem_max == 63.0
    assert aggregate.net_up_avg_bps == 200.0
    assert aggregate.net_down_max_bps == 3000.0


def test_aggregate_null_below_two_samples():
    assert compute_aggregate([], seconds=30) is None
    assert compute_aggregate([(1000.0, point(10, 50, 0, 0))], seconds=30) is None


def test_adaptive_collection_logic():
    config = Config()
    assert effective_interval([], config) == 5.0
    assert effective_interval([5000], config) == 5.0
    assert effective_interval([60000], config) == 5.0
    assert effective_interval([1000], config) == 1.0
    assert effective_interval([4999], config) == 1.0
    assert effective_interval([60000, 2000], config) == 1.0


def test_stats_aggregate_seconds_via_api(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    config = load_config()
    app = create_app(config=config, collector=DemoCollector(seed=5), enable_mdns=False)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        token = client.post(
            "/api/v1/pair", json={"code": code, "device_name": "Teste"}
        ).json()["token"]
        headers = {"Authorization": f"Bearer {token}"}
        state = app.state.painelmac
        now = time.time()
        for index, cpu in enumerate((10.0, 90.0, 20.0)):
            state.history.add_point(
                point(cpu, 60.0, 100.0, 500.0), epoch=now - 10 + index * 5
            )
        stats = client.get("/api/v1/stats?aggregate_seconds=30", headers=headers).json()
        assert stats["aggregate"] is not None
        assert stats["aggregate"]["cpu_max"] == 90.0
        assert stats["aggregate"]["samples"] >= 3
        bad = client.get("/api/v1/stats?aggregate_seconds=4", headers=headers)
        assert bad.status_code == 422


def test_history_window_for_aggregate():
    history = History()
    history.add_point(point(10, 50, 0, 0), epoch=1000.0)
    history.add_point(point(20, 50, 0, 0), epoch=1030.0)
    assert len(history.window(60, now=1040.0)) == 2
    assert len(history.window(10, now=1040.0)) == 1
    assert len(history.points_since(1000.0)) == 1
