"""Testes do histórico (seção 13.1): teto, idade, reamostragem, threads."""

import threading

from painelmac.demo import DemoCollector
from painelmac.history import History
from painelmac.models import HistoryPoint


def make_point(cpu: float, ts: str = "2026-12-20T15:00:00Z") -> HistoryPoint:
    return HistoryPoint(
        ts=ts, cpu=cpu, mem=50.0, swap=10.0, disk=80.0,
        net_up=100.0, net_down=200.0, battery=80,
    )


def test_hard_cap_3600():
    history = History(history_seconds=10**9)
    for index in range(3700):
        history.add_point(make_point(float(index % 100)), epoch=float(index))
    assert len(history) == 3600


def test_age_pruning():
    history = History(history_seconds=60)
    history.add_point(make_point(10), epoch=1000.0)
    history.add_point(make_point(20), epoch=1030.0)
    history.add_point(make_point(30), epoch=1070.0)
    points = history.window(3600, now=1070.0)
    assert [point.cpu for _, point in points] == [20.0, 30.0]


def test_slice_resamples_by_average():
    history = History(history_seconds=3600)
    for index in range(600):
        history.add_point(make_point(float(index % 60)), epoch=1000.0 + index)
    interval, points = history.slice(600, max_points=120, now=1599.0)
    assert len(points) <= 120
    assert interval == 5.0
    # Média do primeiro balde (0..4) = 2.0
    assert points[0].cpu == 2.0


def test_slice_small_keeps_points():
    history = History()
    for index in range(5):
        history.add_point(make_point(float(index)), epoch=1000.0 + index * 5)
    interval, points = history.slice(300, max_points=120, now=1020.0)
    assert len(points) == 5
    assert interval == 5.0


def test_add_sample_from_collector():
    history = History()
    sample = DemoCollector(seed=1).sample()
    point = history.add(sample, epoch=1000.0)
    assert point.cpu == sample.cpu.percent
    assert point.battery == 80
    assert len(history) == 1


def test_thread_safety():
    history = History(history_seconds=10**9)

    def writer(start: int) -> None:
        for index in range(200):
            history.add_point(make_point(1.0), epoch=float(start + index))

    threads = [threading.Thread(target=writer, args=(i * 1000,)) for i in range(5)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    assert len(history) == 1000
