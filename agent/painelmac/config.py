"""Configuração do agente em ``~/.painel-mac`` (ou ``$PAINELMAC_HOME``).

A pasta tem permissão 0700 e os arquivos 0600. ``PAINELMAC_HOME`` existe
para isolar a configuração em testes e no modo demonstração; no uso normal
vale ``~/.painel-mac``.
"""

from __future__ import annotations

import contextlib
import json
import os
import socket
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

DEFAULT_IGNORED_APPS = [
    "com.1password.1password",
    "com.agilebits.onepassword7",
    "com.bitwarden.desktop",
    "org.keepassxc.keepassxc",
    "com.apple.keychainaccess",
    "com.apple.Passwords",
]


def home_dir() -> Path:
    """Pasta de configuração: ``$PAINELMAC_HOME`` ou ``~/.painel-mac``."""
    override = os.environ.get("PAINELMAC_HOME")
    if override:
        return Path(override).expanduser()
    return Path.home() / ".painel-mac"


def ensure_home() -> Path:
    """Cria a pasta de configuração com permissão 0700, se preciso."""
    path = home_dir()
    path.mkdir(parents=True, exist_ok=True)
    with contextlib.suppress(OSError):
        os.chmod(path, 0o700)
    return path


def write_private_json(path: Path, data: Any) -> None:
    """Grava JSON de forma atômica com permissão 0600."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with contextlib.suppress(OSError):
        os.chmod(path.parent, 0o700)
    tmp = path.with_suffix(path.suffix + ".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(data, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    os.replace(tmp, path)
    with contextlib.suppress(OSError):
        os.chmod(path, 0o600)


def read_json(path: Path, default: Any) -> Any:
    """Lê JSON; devolve ``default`` se o arquivo não existir ou estiver inválido."""
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return default


@dataclass
class ClipboardImagesConfig:
    enabled: bool = False
    max_image_mb: float = 5.0
    max_images: int = 10
    expire_hours: float = 6.0

    @classmethod
    def from_dict(cls, data: dict[str, Any] | None) -> ClipboardImagesConfig:
        data = data or {}
        return cls(
            enabled=bool(data.get("enabled", False)),
            max_image_mb=min(20.0, max(1.0, float(data.get("max_image_mb", 5.0)))),
            max_images=min(30, max(1, int(data.get("max_images", 10)))),
            expire_hours=min(48.0, max(1.0, float(data.get("expire_hours", 6.0)))),
        )


@dataclass
class ClipboardConfig:
    enabled: bool = False
    max_items: int = 50
    max_item_kb: int = 100
    expire_hours: float = 24.0
    poll_ms: int = 500
    ignore_secret_like: bool = True
    ignored_apps: list[str] = field(default_factory=lambda: list(DEFAULT_IGNORED_APPS))
    images: ClipboardImagesConfig = field(default_factory=ClipboardImagesConfig)

    @classmethod
    def from_dict(cls, data: dict[str, Any] | None) -> ClipboardConfig:
        data = data or {}
        ignored = data.get("ignored_apps")
        return cls(
            enabled=bool(data.get("enabled", False)),
            max_items=min(200, max(10, int(data.get("max_items", 50)))),
            max_item_kb=min(1024, max(1, int(data.get("max_item_kb", 100)))),
            expire_hours=min(168.0, max(1.0, float(data.get("expire_hours", 24.0)))),
            poll_ms=min(5000, max(100, int(data.get("poll_ms", 500)))),
            ignore_secret_like=bool(data.get("ignore_secret_like", True)),
            ignored_apps=[str(item) for item in ignored]
            if isinstance(ignored, list)
            else list(DEFAULT_IGNORED_APPS),
            images=ClipboardImagesConfig.from_dict(data.get("images")),
        )


@dataclass
class TlsConfig:
    enabled: bool = False

    @classmethod
    def from_dict(cls, data: dict[str, Any] | None) -> TlsConfig:
        data = data or {}
        return cls(enabled=bool(data.get("enabled", False)))


@dataclass
class Config:
    port: int = 8765
    interval_seconds: float = 1.0
    idle_interval_seconds: float = 5.0
    history_seconds: int = 3600
    machine_name: str = field(default_factory=socket.gethostname)
    enable_temperature: bool = False
    clipboard: ClipboardConfig = field(default_factory=ClipboardConfig)
    tls: TlsConfig = field(default_factory=TlsConfig)

    @classmethod
    def from_dict(cls, data: dict[str, Any] | None) -> Config:
        data = data or {}
        name = str(data.get("machine_name") or socket.gethostname())
        return cls(
            port=int(data.get("port", 8765)),
            interval_seconds=float(data.get("interval_seconds", 1.0)),
            idle_interval_seconds=float(data.get("idle_interval_seconds", 5.0)),
            history_seconds=int(data.get("history_seconds", 3600)),
            machine_name=name,
            enable_temperature=bool(data.get("enable_temperature", False)),
            clipboard=ClipboardConfig.from_dict(data.get("clipboard")),
            tls=TlsConfig.from_dict(data.get("tls")),
        )

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    def public_dict(self) -> dict[str, Any]:
        """Configuração sem segredos (não há segredos nela) para diagnóstico."""
        return self.to_dict()


def config_path() -> Path:
    return home_dir() / "config.json"


def load_config(create: bool = True) -> Config:
    """Carrega a configuração, criando os padrões na primeira execução.

    ``PAINELMAC_PORT`` e ``PAINELMAC_INTERVAL`` sobrescrevem o arquivo.
    """
    ensure_home()
    path = config_path()
    data = read_json(path, None)
    if not isinstance(data, dict):
        config = Config()
        if create:
            save_config(config)
    else:
        config = Config.from_dict(data)
    port_env = os.environ.get("PAINELMAC_PORT")
    if port_env:
        with contextlib.suppress(ValueError):
            config.port = int(port_env)
    interval_env = os.environ.get("PAINELMAC_INTERVAL")
    if interval_env:
        with contextlib.suppress(ValueError):
            config.interval_seconds = float(interval_env)
    return config


def save_config(config: Config) -> Path:
    """Grava a configuração em ``config.json`` com permissão 0600."""
    ensure_home()
    path = config_path()
    write_private_json(path, config.to_dict())
    return path


def mdns_disabled() -> bool:
    """``PAINELMAC_NO_MDNS=1`` desliga o anúncio mDNS (testes)."""
    return os.environ.get("PAINELMAC_NO_MDNS", "").strip() in {"1", "true", "sim"}
