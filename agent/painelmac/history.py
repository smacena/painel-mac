"""Buffer circular do histórico (seção 6.5): remoção por idade + teto de 3600."""

from __future__ import annotations

import threading
import time
from collections import deque

from .models import Aggregate, HistoryPoint, StatsResponse, iso_utc_seconds

MAX_SAMPLES = 3600


def point_from_sample(sample: StatsResponse, epoch: float) -> HistoryPoint:
    primary_disk = next((d for d in sample.disks if d.primary), None)
    if primary_disk is None and sample.disks:
        primary_disk = sample.disks[0]
    return HistoryPoint(
        ts=iso_utc_seconds(epoch),
        cpu=sample.cpu.percent,
        mem=sample.memory.percent,
        swap=sample.memory.swap_percent,
        disk=primary_disk.percent if primary_disk else 0.0,
        net_up=sample.network.upload_bps,
        net_down=sample.network.download_bps,
        battery=sample.battery.percent if sample.battery else None,
    )


class History:
    """Histórico em memória, thread-safe, com densidade variável (1 s ou 5 s)."""

    def __init__(self, history_seconds: int = 3600, max_samples: int = MAX_SAMPLES) -> None:
        self.history_seconds = history_seconds
        self.max_samples = max_samples
        self._items: deque[tuple[float, HistoryPoint]] = deque()
        self._lock = threading.Lock()

    def add(self, sample: StatsResponse, epoch: float | None = None) -> HistoryPoint:
        moment = time.time() if epoch is None else epoch
        point = point_from_sample(sample, moment)
        with self._lock:
            self._items.append((moment, point))
            self._prune_locked(moment)
        return point

    def add_point(self, point: HistoryPoint, epoch: float) -> None:
        with self._lock:
            self._items.append((epoch, point))
            self._prune_locked(epoch)

    def _prune_locked(self, now: float) -> None:
        cutoff = now - self.history_seconds
        while self._items and self._items[0][0] < cutoff:
            self._items.popleft()
        while len(self._items) > self.max_samples:
            self._items.popleft()

    def __len__(self) -> int:
        with self._lock:
            return len(self._items)

    def clear(self) -> None:
        with self._lock:
            self._items.clear()

    def resize(self, history_seconds: int, now: float | None = None) -> None:
        """Aplica novo ``history_seconds`` (reload) podando o excedente."""
        moment = time.time() if now is None else now
        with self._lock:
            self.history_seconds = history_seconds
            if self._items:
                self._prune_locked(max(moment, self._items[-1][0]))

    def points_since(self, epoch: float) -> list[tuple[float, HistoryPoint]]:
        with self._lock:
            return [(ts, point) for ts, point in self._items if ts > epoch]

    def window(self, seconds: float, now: float | None = None) -> list[tuple[float, HistoryPoint]]:
        moment = time.time() if now is None else now
        with self._lock:
            self._prune_locked(moment)
            return [(ts, point) for ts, point in self._items if ts >= moment - seconds]

    def slice(
        self, seconds: float, max_points: int = 120, now: float | None = None
    ) -> tuple[float, list[HistoryPoint]]:
        """Últimos ``seconds`` reamostrados por média em até ``max_points`` pontos.

        Devolve ``(interval_seconds, points)``; o intervalo é o espaçamento
        médio entre os pontos devolvidos.
        """
        entries = self.window(seconds, now=now)
        if not entries:
            return (float(seconds) / max(1, max_points), [])
        if len(entries) <= max_points:
            points = [point for _, point in entries]
            if len(entries) > 1:
                interval = (entries[-1][0] - entries[0][0]) / (len(entries) - 1)
            else:
                interval = float(seconds) / max(1, max_points)
            return (round(interval, 3), points)
        # Baldes por tempo (não por contagem): com densidade variável
        # (1 s ativo / 5 s ocioso) cada ponto cobre o mesmo intervalo.
        # A largura sai do span REAL dos dados: janela pedida maior que o
        # histórico disponível não pode esmagar a resolução existente.
        start_ts = entries[0][0]
        span = entries[-1][0] - start_ts
        width = span / max_points if span > 0 else float(seconds) / max_points
        buckets: dict[int, list[tuple[float, HistoryPoint]]] = {}
        for entry in entries:
            index = int((entry[0] - start_ts) / width) if width > 0 else 0
            buckets.setdefault(min(index, max_points - 1), []).append(entry)
        ordered = [buckets[index] for index in sorted(buckets)]
        points = [_average_point(chunk) for chunk in ordered]
        if len(ordered) > 1:
            first_center = sum(ts for ts, _ in ordered[0]) / len(ordered[0])
            last_center = sum(ts for ts, _ in ordered[-1]) / len(ordered[-1])
            interval = (last_center - first_center) / (len(ordered) - 1)
        else:
            interval = width
        return (round(interval, 3), points)


def _average_point(chunk: list[tuple[float, HistoryPoint]]) -> HistoryPoint:
    count = len(chunk)
    batteries = [point.battery for _, point in chunk if point.battery is not None]
    return HistoryPoint(
        ts=chunk[-1][1].ts,
        cpu=round(sum(p.cpu for _, p in chunk) / count, 1),
        mem=round(sum(p.mem for _, p in chunk) / count, 1),
        swap=round(sum(p.swap for _, p in chunk) / count, 1),
        disk=round(sum(p.disk for _, p in chunk) / count, 1),
        net_up=round(sum(p.net_up for _, p in chunk) / count, 1),
        net_down=round(sum(p.net_down for _, p in chunk) / count, 1),
        battery=round(sum(batteries) / len(batteries)) if batteries else None,
    )


def compute_aggregate(
    entries: list[tuple[float, HistoryPoint]], seconds: float
) -> Aggregate | None:
    """Janela agregada (seção 7.10); ``null`` com menos de 2 amostras."""
    if len(entries) < 2:
        return None
    points = [point for _, point in entries]
    count = len(points)
    return Aggregate(
        seconds=round(float(seconds), 1),
        samples=count,
        cpu_avg=round(sum(p.cpu for p in points) / count, 1),
        cpu_max=round(max(p.cpu for p in points), 1),
        mem_max=round(max(p.mem for p in points), 1),
        net_up_avg_bps=round(sum(p.net_up for p in points) / count, 1),
        net_down_avg_bps=round(sum(p.net_down for p in points) / count, 1),
        net_up_max_bps=round(max(p.net_up for p in points), 1),
        net_down_max_bps=round(max(p.net_down for p in points), 1),
    )
