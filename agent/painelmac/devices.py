"""Dispositivos pareados e código de pareamento (seções 7.11 e 8.8).

Decisão de desenho (agente via launchd x CLI separada): o código de
pareamento vive em ``~/.painel-mac/pairing.json`` (0600), gravado pela CLI
``painelmac pair`` e relido pelo servidor a cada tentativa — guardando só o
hash do código, a expiração e o contador de erros. Da mesma forma,
``devices.json`` é relido quando o mtime muda, para a revogação feita pela
CLI valer sem reiniciar o agente (inclusive fechando os WebSockets).
"""

from __future__ import annotations

import secrets
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .config import home_dir, read_json, write_private_json
from .models import iso_utc_seconds
from .security import hash_token, token_matches

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # sem 0, O, 1, I
CODE_LENGTH = 8
CODE_TTL_SECONDS = 300.0
CODE_MAX_ERRORS = 5
MAX_DEVICES = 10
LAST_SEEN_MIN_INTERVAL = 60.0


class DeviceLimitError(Exception):
    """Já existem 10 dispositivos pareados."""


def generate_code() -> str:
    """Código de 8 caracteres exibido como ``XXXX-XXXX``."""
    raw = "".join(secrets.choice(CODE_ALPHABET) for _ in range(CODE_LENGTH))
    return f"{raw[:4]}-{raw[4:]}"


def normalize_code(code: str) -> str:
    """Aceita minúsculas e com ou sem hífen."""
    return code.replace("-", "").replace(" ", "").strip().upper()


def sanitize_device_name(name: str) -> str:
    cleaned = "".join(ch for ch in name.strip() if ch.isprintable())
    return cleaned[:40].strip()


@dataclass
class Device:
    device_id: str
    name: str
    token_hash: str
    created_at: float
    last_seen: float | None = None

    def to_dict(self) -> dict[str, Any]:
        return {
            "device_id": self.device_id,
            "name": self.name,
            "token_hash": self.token_hash,
            "created_at": iso_utc_seconds(self.created_at),
            "last_seen": iso_utc_seconds(self.last_seen) if self.last_seen else None,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> Device:
        return cls(
            device_id=str(data["device_id"]),
            name=str(data.get("name", "")),
            token_hash=str(data["token_hash"]),
            created_at=_parse_iso(data.get("created_at")),
            last_seen=_parse_iso(data.get("last_seen")) or None,
        )


def _parse_iso(value: Any) -> float:
    if isinstance(value, int | float):
        return float(value)
    if not isinstance(value, str) or not value:
        return 0.0
    from datetime import UTC, datetime

    try:
        parsed = datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=UTC)
    except ValueError:
        return 0.0
    return parsed.timestamp()


class DeviceStore:
    """``devices.json`` (0600) só com hashes; relido quando o mtime muda."""

    def __init__(self, base: Path | None = None) -> None:
        self._base = base
        self._lock = threading.Lock()
        self._cache: list[Device] = []
        self._cache_key: tuple[int, int, int] | None = None

    @property
    def path(self) -> Path:
        return (self._base or home_dir()) / "devices.json"

    def _stat_key(self) -> tuple[int, int, int] | None:
        # mtime em ns + tamanho + inode: detecta a escrita de outro processo
        # (CLI revogando) mesmo dentro do mesmo segundo.
        try:
            stat = self.path.stat()
        except OSError:
            return None
        return (stat.st_mtime_ns, stat.st_size, stat.st_ino)

    def _load_locked(self) -> list[Device]:
        key = self._stat_key()
        if key != self._cache_key:
            raw = read_json(self.path, [])
            devices: list[Device] = []
            if isinstance(raw, list):
                for item in raw:
                    if isinstance(item, dict) and "device_id" in item and "token_hash" in item:
                        devices.append(Device.from_dict(item))
            self._cache = devices
            self._cache_key = key
        return self._cache

    def _save_locked(self) -> None:
        write_private_json(self.path, [device.to_dict() for device in self._cache])
        self._cache_key = self._stat_key()

    def list_devices(self) -> list[Device]:
        with self._lock:
            return list(self._load_locked())

    def exists(self, device_id: str) -> bool:
        with self._lock:
            return any(d.device_id == device_id for d in self._load_locked())

    def add_device(self, name: str, now: float | None = None) -> tuple[Device, str]:
        """Cria o dispositivo e devolve ``(device, token em claro)`` uma única vez."""
        moment = time.time() if now is None else now
        with self._lock:
            devices = self._load_locked()
            if len(devices) >= MAX_DEVICES:
                raise DeviceLimitError(
                    "Limite de 10 dispositivos pareados. Revogue algum com "
                    "'painelmac devices revoke <id>' e tente de novo."
                )
            token = secrets.token_urlsafe(32)
            device = Device(
                device_id=f"d_{secrets.token_hex(3)}",
                name=sanitize_device_name(name) or "Dispositivo",
                token_hash=hash_token(token),
                created_at=moment,
                last_seen=moment,
            )
            devices.append(device)
            self._save_locked()
            return device, token

    def authenticate(self, token: str, now: float | None = None) -> Device | None:
        """Valida o token; atualiza ``last_seen`` no máximo 1 vez por minuto."""
        if not token:
            return None
        moment = time.time() if now is None else now
        with self._lock:
            for device in self._load_locked():
                if token_matches(token, device.token_hash):
                    if device.last_seen is None or moment - device.last_seen >= (
                        LAST_SEEN_MIN_INTERVAL
                    ):
                        device.last_seen = moment
                        self._save_locked()
                    return device
            return None

    def revoke(self, device_id: str) -> bool:
        with self._lock:
            devices = self._load_locked()
            remaining = [d for d in devices if d.device_id != device_id]
            if len(remaining) == len(devices):
                return False
            self._cache = remaining
            self._save_locked()
            return True

    def revoke_all(self) -> int:
        with self._lock:
            count = len(self._load_locked())
            self._cache = []
            self._save_locked()
            return count


class PairingManager:
    """Código de uso único em ``pairing.json`` (hash + expiração + erros)."""

    def __init__(self, base: Path | None = None) -> None:
        self._base = base
        self._lock = threading.Lock()

    @property
    def path(self) -> Path:
        return (self._base or home_dir()) / "pairing.json"

    def create_code(self, now: float | None = None) -> tuple[str, float]:
        """Gera um código novo (invalida o anterior); devolve (código, expira_em)."""
        moment = time.time() if now is None else now
        code = generate_code()
        expires_at = moment + CODE_TTL_SECONDS
        with self._lock:
            write_private_json(
                self.path,
                {
                    "code_hash": hash_token(normalize_code(code)),
                    "expires_at": expires_at,
                    "attempts": 0,
                },
            )
        return code, expires_at

    def verify_and_consume(self, code: str, now: float | None = None) -> bool:
        """Confere o código: uso único, 5 min, 5 erros invalidam."""
        moment = time.time() if now is None else now
        normalized = normalize_code(code)
        with self._lock:
            data = read_json(self.path, None)
            if not isinstance(data, dict):
                return False
            if moment > float(data.get("expires_at", 0)):
                self.path.unlink(missing_ok=True)
                return False
            if len(normalized) == CODE_LENGTH and token_matches(
                normalized, str(data.get("code_hash", ""))
            ):
                self.path.unlink(missing_ok=True)  # uso único
                return True
            attempts = int(data.get("attempts", 0)) + 1
            if attempts >= CODE_MAX_ERRORS:
                self.path.unlink(missing_ok=True)
            else:
                data["attempts"] = attempts
                write_private_json(self.path, data)
            return False

    def has_active_code(self, now: float | None = None) -> bool:
        moment = time.time() if now is None else now
        data = read_json(self.path, None)
        return isinstance(data, dict) and moment <= float(data.get("expires_at", 0))
