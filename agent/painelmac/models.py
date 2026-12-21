"""Modelos Pydantic: a única definição do contrato da API (seção 7).

O contrato público vive em ``docs/API.md``; /docs e /openapi.json ficam
desligados no servidor.
"""

from __future__ import annotations

from datetime import UTC, datetime

from pydantic import BaseModel, Field


def iso_utc(epoch: float) -> str:
    """Epoch em segundos -> ISO 8601 UTC com milissegundos e sufixo Z."""
    moment = datetime.fromtimestamp(epoch, tz=UTC)
    return moment.strftime("%Y-%m-%dT%H:%M:%S.") + f"{moment.microsecond // 1000:03d}Z"


def iso_utc_seconds(epoch: float) -> str:
    """Epoch em segundos -> ISO 8601 UTC sem fração, com sufixo Z."""
    return datetime.fromtimestamp(epoch, tz=UTC).strftime("%Y-%m-%dT%H:%M:%SZ")


class HealthResponse(BaseModel):
    status: str = "ok"
    version: str
    name: str


class Features(BaseModel):
    temperature: bool = False
    battery: bool = False
    clipboard: str = "off"  # off | on | unavailable
    clipboard_images: str = "off"  # off | on | unavailable


class InfoResponse(BaseModel):
    machine_name: str
    os: str
    arch: str
    chip: str
    model: str
    cores_physical: int
    cores_logical: int
    memory_total: int
    agent_version: str
    api_version: int = 1
    interval_seconds: float = 1.0
    features: Features = Field(default_factory=Features)
    clipboard_access: str = "unknown"


class CpuInfo(BaseModel):
    percent: float
    per_core: list[float]
    load_avg: list[float]
    freq_mhz: float | None = None


class MemoryInfo(BaseModel):
    total: int
    used: int
    available: int
    percent: float
    swap_total: int
    swap_used: int
    swap_percent: float


class DiskInfo(BaseModel):
    mount: str
    label: str
    total: int
    used: int
    free: int
    percent: float
    primary: bool = False


class NetworkInfo(BaseModel):
    bytes_sent: int
    bytes_recv: int
    upload_bps: float
    download_bps: float


class BatteryInfo(BaseModel):
    percent: int
    plugged: bool
    secs_left: int | None = None


class Aggregate(BaseModel):
    seconds: float
    samples: int
    cpu_avg: float
    cpu_max: float
    mem_max: float
    net_up_avg_bps: float
    net_down_avg_bps: float
    net_up_max_bps: float
    net_down_max_bps: float


class StatsResponse(BaseModel):
    timestamp: str
    cpu: CpuInfo
    memory: MemoryInfo
    disks: list[DiskInfo]
    network: NetworkInfo
    battery: BatteryInfo | None = None
    temperature: float | None = None
    uptime_seconds: int
    aggregate: Aggregate | None = None


# Uma amostra do coletor é exatamente o objeto de /stats (sem aggregate).
Sample = StatsResponse


class HistoryPoint(BaseModel):
    ts: str
    cpu: float
    mem: float
    swap: float
    disk: float
    net_up: float
    net_down: float
    battery: int | None = None


class HistoryResponse(BaseModel):
    interval_seconds: float
    points: list[HistoryPoint]


class ProcessInfo(BaseModel):
    pid: int
    name: str
    cpu_percent: float
    memory_bytes: int
    memory_percent: float
    user: str | None = None


class ProcessesResponse(BaseModel):
    timestamp: str
    processes: list[ProcessInfo]


class PairRequest(BaseModel):
    code: str = Field(min_length=1, max_length=32)
    device_name: str = Field(min_length=1, max_length=40)


class PairResponse(BaseModel):
    token: str
    device_id: str
    machine_name: str
    api_version: int = 1


class DeviceInfo(BaseModel):
    device_id: str
    name: str
    created_at: str
    last_seen: str | None = None
    is_current: bool = False


class ClipboardImageMeta(BaseModel):
    width: int
    height: int
    mime: str = "image/png"
    thumb_bytes: int


class ClipboardListItem(BaseModel):
    id: int
    ts: str
    kind: str  # text | url | email | image
    preview: str
    size: int
    truncated: bool = False
    source_app: str | None = None
    image: ClipboardImageMeta | None = None


class ClipboardItemFull(BaseModel):
    id: int
    ts: str
    kind: str
    text: str
    size: int
    source_app: str | None = None
    image: ClipboardImageMeta | None = None


class ClipboardListResponse(BaseModel):
    enabled: bool = True
    items: list[ClipboardListItem]


class ErrorBody(BaseModel):
    code: str
    message: str


class ErrorResponse(BaseModel):
    error: ErrorBody
