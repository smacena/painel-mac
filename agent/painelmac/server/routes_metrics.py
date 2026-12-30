"""Rotas de métricas e saúde: health, info, stats, history, processes."""

from __future__ import annotations

import asyncio
import functools
import logging
import time

from fastapi import FastAPI, Query, Request

from .. import API_VERSION, __version__
from ..collector import temperature_supported
from ..history import compute_aggregate
from ..models import (
    Features,
    HealthResponse,
    HistoryResponse,
    InfoResponse,
    ProcessesResponse,
    StatsResponse,
    iso_utc,
)
from .auth import DeviceAuth
from .state import AgentState

logger = logging.getLogger("painelmac.server")


def register_metrics_routes(app: FastAPI, state: AgentState, auth: DeviceAuth) -> None:
    """Registra health/info/stats/history/processes."""
    @app.get("/api/v1/health", response_model=HealthResponse)
    async def health() -> HealthResponse:
        return HealthResponse(version=__version__, name=state.config.machine_name)


    @app.get("/api/v1/info", response_model=InfoResponse)
    async def info(request: Request) -> InfoResponse:
        await auth.require_device(request)
        static = await state._run_io(state.collector.static_info)
        return InfoResponse(
            machine_name=state.config.machine_name,
            os=str(static.get("os", "")),
            arch=str(static.get("arch", "")),
            chip=str(static.get("chip", "")),
            model=str(static.get("model", "")),
            cores_physical=int(static.get("cores_physical", 1)),
            cores_logical=int(static.get("cores_logical", 1)),
            memory_total=int(static.get("memory_total", 0)),
            agent_version=__version__,
            api_version=API_VERSION,
            interval_seconds=float(state.config.interval_seconds),
            features=Features(
                # N16: em arm64 (Apple Silicon) é sempre false, mesmo
                # com enable_temperature ligado na configuração.
                temperature=bool(
                    state.config.enable_temperature and temperature_supported()
                ),
                battery=bool(static.get("battery", False)),
                clipboard=state.clipboard_feature(),
                clipboard_images=state.clipboard_images_feature(),
            ),
            clipboard_access=state.clipboard_access(),
        )

    @app.get("/api/v1/stats", response_model=StatsResponse)
    async def stats(
        request: Request,
        aggregate_seconds: float | None = Query(default=None, ge=5, le=300),
    ) -> StatsResponse:
        await auth.require_device(request)
        sample = await state.ensure_sample_async()
        aggregate = None
        if aggregate_seconds is not None:
            aggregate = compute_aggregate(
                state.history.window(aggregate_seconds), aggregate_seconds
            )
        return sample.model_copy(update={"aggregate": aggregate})

    @app.get("/api/v1/history", response_model=HistoryResponse)
    async def history(
        request: Request,
        seconds: int = Query(default=300, ge=10, le=3600),
        max_points: int = Query(default=120, ge=10, le=600),
    ) -> HistoryResponse:
        await auth.require_device(request)
        await state.ensure_sample_async()
        interval, points = state.history.slice(seconds, max_points)
        return HistoryResponse(interval_seconds=interval, points=points)

    @app.get("/api/v1/processes", response_model=ProcessesResponse)
    async def processes(
        request: Request,
        sort: str = Query(default="cpu", pattern="^(cpu|memory)$"),
        limit: int = Query(default=15, ge=1, le=50),
    ) -> ProcessesResponse:
        await auth.require_device(request)
        loop = asyncio.get_running_loop()
        processes_list = await loop.run_in_executor(
            state._processes_executor,
            functools.partial(state.collector.processes, sort=sort, limit=limit),
        )
        return ProcessesResponse(
            timestamp=iso_utc(time.time()),
            processes=processes_list,
        )
