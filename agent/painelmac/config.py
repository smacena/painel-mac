"""Configuração do agente em ``~/.painel-mac`` (ou ``$PAINELMAC_HOME``).

A pasta tem permissão 0700 e os arquivos 0600. ``PAINELMAC_HOME`` existe
para isolar a configuração em testes e no modo demonstração; no uso normal
vale ``~/.painel-mac``.

Concorrência entre processos (agente via launchd x CLI separada): toda
sequência ler-modificar-gravar de ``config.json``/``devices.json``/
``pairing.json`` roda sob :func:`file_lock` (``fcntl.flock`` quando
disponível), relendo o arquivo dentro da trava.
"""

from __future__ import annotations

import contextlib
import copy
import ipaddress
import json
import logging
import math
import os
import re
import socket
import tempfile
import threading
import time
from collections.abc import Callable, Iterator
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any

try:
    import fcntl
except ImportError:  # pragma: no cover - plataformas sem fcntl
    fcntl = None  # type: ignore[assignment]

logger = logging.getLogger("painelmac.config")

DEFAULT_IGNORED_APPS = [
    "com.1password.1password",
    "com.agilebits.onepassword7",
    "com.bitwarden.desktop",
    "org.keepassxc.keepassxc",
    "com.apple.keychainaccess",
    "com.apple.Passwords",
]

DEFAULT_PORT = 8765
DEFAULT_BIND = "0.0.0.0"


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


# --------------------------------------------------------------------- trava
_lock_state = threading.local()


@contextlib.contextmanager
def file_lock(target: Path, timeout: float = 10.0) -> Iterator[None]:
    """Trava exclusiva entre processos para ``target`` (arquivo ``.lock``).

    Reentrante na mesma thread (evita deadlock quando quem já segura a
    trava chama algo que também a pede). A chave de reentrância é o caminho
    resolvido: o mesmo arquivo alcançado por symlink não pede um segundo
    ``flock`` (que bloquearia contra si mesmo). Sem ``fcntl``, com erro ao
    abrir/travar ou estourando ``timeout``, falha fechado (exceção + log
    alto) em vez de seguir sem trava e perder atualizações em silêncio.
    """
    lock_path = target.with_name(target.name + ".lock")
    held: dict[str, int] = getattr(_lock_state, "held", None) or {}
    _lock_state.held = held
    key = str(lock_path.resolve())
    if held.get(key, 0) > 0:
        held[key] += 1
        try:
            yield
        finally:
            held[key] -= 1
        return
    if fcntl is None:  # pragma: no cover - plataformas sem fcntl
        logger.error("fcntl indisponível: impossível travar %s; abortando.", lock_path.name)
        raise OSError(f"trava de arquivo indisponível para {lock_path.name}")
    fd: int | None = None
    try:
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(lock_path, os.O_RDWR | os.O_CREAT, 0o600)
        deadline = time.monotonic() + timeout
        while True:
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                break
            except BlockingIOError:
                if time.monotonic() >= deadline:
                    raise TimeoutError(
                        f"trava de {lock_path.name} ocupada por mais de {timeout:.0f}s"
                    ) from None
                time.sleep(0.02)
    except BaseException:
        if fd is not None:
            os.close(fd)
        logger.error("Não foi possível obter a trava de %s; abortando sem gravar.",
                     lock_path.name)
        raise
    held[key] = 1
    try:
        yield
    finally:
        held.pop(key, None)
        with contextlib.suppress(OSError):
            fcntl.flock(fd, fcntl.LOCK_UN)
        os.close(fd)


def fsync_dir(directory: Path) -> None:
    with contextlib.suppress(OSError):
        fd = os.open(directory, os.O_RDONLY)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def write_private_bytes(path: Path, data: bytes) -> None:
    """Grava bytes de forma atômica (tmp único no mesmo diretório), 0600.

    Nome temporário único evita colisão entre processos/threads; ``fsync``
    do arquivo e do diretório garante que a troca sobreviva a uma queda.
    """
    path.parent.mkdir(parents=True, exist_ok=True)
    with contextlib.suppress(OSError):
        os.chmod(path.parent, 0o700)
    fd, tmp_name = tempfile.mkstemp(dir=path.parent, prefix=path.name + ".", suffix=".tmp")
    tmp = Path(tmp_name)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(tmp, path)
    except BaseException:
        tmp.unlink(missing_ok=True)
        raise
    with contextlib.suppress(OSError):
        os.chmod(path, 0o600)
    fsync_dir(path.parent)


def strip_surrogates(value: Any) -> Any:
    """Remove surrogates soltos de strings/chaves (recursivo).

    JSON com ``"\\ud800"`` é aceito pelo ``json.loads`` mas explode com
    UnicodeEncodeError ao gravar em UTF-8 ou responder — um config.json
    ou nome de dispositivo assim derrubava modify_config/pareamento.
    Surrogate solto vira U+FFFD; pares válidos já viram o caractere.
    """
    if isinstance(value, str):
        if not any(0xD800 <= ord(ch) <= 0xDFFF for ch in value):
            return value
        return "".join(
            "\ufffd" if 0xD800 <= ord(ch) <= 0xDFFF else ch for ch in value
        )
    if isinstance(value, list):
        return [strip_surrogates(item) for item in value]
    if isinstance(value, dict):
        return {
            strip_surrogates(key): strip_surrogates(item)
            for key, item in value.items()
        }
    return value


def write_private_json(path: Path, data: Any) -> None:
    """Grava JSON de forma atômica com permissão 0600 (sem NaN/Infinity)."""
    payload = json.dumps(
        strip_surrogates(data), ensure_ascii=False, indent=2, allow_nan=False
    ) + "\n"
    write_private_bytes(path, payload.encode("utf-8"))


# Arquivos locais (config/devices/pairing) são pequenos; teto generoso
# contra arquivo gigante/corrompido derrubando o agente na leitura.
MAX_JSON_BYTES = 1024 * 1024


def _reject_constant(value: str) -> Any:
    raise ValueError(f"constante JSON inválida: {value}")


MAX_JSON_DEPTH = 100


def _json_depth_exceeded(raw: bytes) -> bool:
    """Profundidade de aninhamento (fora de strings) acima do teto."""
    depth = 0
    in_string = False
    escaped = False
    for byte in raw:
        if in_string:
            if escaped:
                escaped = False
            elif byte == 0x5C:  # backslash
                escaped = True
            elif byte == 0x22:  # aspas
                in_string = False
        elif byte == 0x22:
            in_string = True
        elif byte in (0x7B, 0x5B):  # { [
            depth += 1
            if depth > MAX_JSON_DEPTH:
                return True
        elif byte in (0x7D, 0x5D):  # } ]
            depth -= 1
    return False


def parse_json_bytes(raw: bytes, default: Any) -> Any:
    """JSON estrito de bytes: teto de tamanho/profundidade, sem NaN/Infinity."""
    if len(raw) > MAX_JSON_BYTES:
        logger.warning("Arquivo JSON local grande demais (%d bytes); ignorado.", len(raw))
        return default
    if _json_depth_exceeded(raw):
        logger.warning("Arquivo JSON local aninhado demais; ignorado.")
        return default
    try:
        parsed = json.loads(raw.decode("utf-8"), parse_constant=_reject_constant)
    except (ValueError, RecursionError, MemoryError):
        return default
    return strip_surrogates(parsed)


def read_json(path: Path, default: Any) -> Any:
    """Lê JSON; devolve ``default`` se o arquivo não existir ou estiver inválido."""
    try:
        with path.open("rb") as handle:
            raw = handle.read(MAX_JSON_BYTES + 1)
    except OSError:
        return default
    return parse_json_bytes(raw, default)


# ------------------------------------------------------------------ validação
def _as_bool(value: Any, default: bool) -> bool:
    """Só ``bool`` de verdade vale; ``"false"``/``1`` caem no padrão."""
    return value if isinstance(value, bool) else default


def _as_int(value: Any, default: int, minimum: int, maximum: int) -> int:
    if isinstance(value, bool) or not isinstance(value, int | float):
        return default
    if isinstance(value, float) and not math.isfinite(value):
        return default
    return min(maximum, max(minimum, int(value)))


def _as_float(value: Any, default: float, minimum: float, maximum: float) -> float:
    if isinstance(value, bool) or not isinstance(value, int | float):
        return default
    number = float(value)
    if not math.isfinite(number):
        return default
    return min(maximum, max(minimum, number))


def _as_port(value: Any, default: int = DEFAULT_PORT) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return value if 1 <= value <= 65535 else default


def _as_bind(value: Any, default: str = DEFAULT_BIND) -> str:
    """Endereço de escuta: IP literal ou nome de host simples; resto cai no padrão.

    Sem espaços, ``/`` ou ``:`` solto (IPv6 literal é aceito como veio):
    um bind inválido no config.json não pode derrubar a subida do agente.
    """
    if not isinstance(value, str):
        return default
    candidate = value.strip()
    if not candidate or len(candidate) > 253 or any(ch.isspace() for ch in candidate):
        return default
    try:
        ipaddress.ip_address(candidate)
        return candidate
    except ValueError:
        pass
    hostname = re.fullmatch(r"[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?", candidate)
    if hostname and ".." not in candidate:
        return candidate
    return default


def _as_dict(value: Any) -> dict[str, Any]:
    return value if isinstance(value, dict) else {}


@dataclass
class ClipboardImagesConfig:
    enabled: bool = False
    max_image_mb: float = 5.0
    max_images: int = 10
    expire_hours: float = 6.0

    @classmethod
    def from_dict(cls, data: Any) -> ClipboardImagesConfig:
        data = _as_dict(data)
        return cls(
            enabled=_as_bool(data.get("enabled"), False),
            max_image_mb=_as_float(data.get("max_image_mb"), 5.0, 1.0, 20.0),
            max_images=_as_int(data.get("max_images"), 10, 1, 30),
            expire_hours=_as_float(data.get("expire_hours"), 6.0, 1.0, 48.0),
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
    def from_dict(cls, data: Any) -> ClipboardConfig:
        data = _as_dict(data)
        ignored = data.get("ignored_apps")
        if isinstance(ignored, list):
            ignored_apps = [
                item[:200] for item in ignored[:1000] if isinstance(item, str)
            ][:100]
        else:
            ignored_apps = list(DEFAULT_IGNORED_APPS)
        return cls(
            enabled=_as_bool(data.get("enabled"), False),
            max_items=_as_int(data.get("max_items"), 50, 10, 200),
            max_item_kb=_as_int(data.get("max_item_kb"), 100, 1, 1024),
            expire_hours=_as_float(data.get("expire_hours"), 24.0, 1.0, 168.0),
            poll_ms=_as_int(data.get("poll_ms"), 500, 100, 5000),
            ignore_secret_like=_as_bool(data.get("ignore_secret_like"), True),
            ignored_apps=ignored_apps,
            images=ClipboardImagesConfig.from_dict(data.get("images")),
        )


@dataclass
class TlsConfig:
    enabled: bool = False

    @classmethod
    def from_dict(cls, data: Any) -> TlsConfig:
        return cls(enabled=_as_bool(_as_dict(data).get("enabled"), False))


@dataclass
class Config:
    port: int = DEFAULT_PORT
    bind: str = DEFAULT_BIND
    interval_seconds: float = 1.0
    idle_interval_seconds: float = 5.0
    history_seconds: int = 3600
    machine_name: str = field(default_factory=socket.gethostname)
    enable_temperature: bool = False
    clipboard: ClipboardConfig = field(default_factory=ClipboardConfig)
    tls: TlsConfig = field(default_factory=TlsConfig)

    @classmethod
    def from_dict(cls, data: Any) -> Config:
        """Campo a campo: tipo errado cai no padrão daquele campo, sem derrubar."""
        data = _as_dict(data)
        raw_name = data.get("machine_name")
        name = ""
        if isinstance(raw_name, str):
            name = "".join(
                ch for ch in raw_name[:512].strip() if ch.isprintable()
            )[:64].strip()
        return cls(
            port=_as_port(data.get("port")),
            bind=_as_bind(data.get("bind")),
            interval_seconds=_as_float(data.get("interval_seconds"), 1.0, 0.2, 60.0),
            idle_interval_seconds=_as_float(
                data.get("idle_interval_seconds"), 5.0, 0.5, 300.0
            ),
            history_seconds=_as_int(data.get("history_seconds"), 3600, 60, 86400),
            machine_name=name or socket.gethostname(),
            enable_temperature=_as_bool(data.get("enable_temperature"), False),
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


def _preserve_invalid_config(path: Path) -> None:
    """Guarda o config.json inválido em ``config.json.bak`` antes de usar padrões."""
    try:
        with path.open("rb") as handle:
            raw = handle.read(MAX_JSON_BYTES + 1)
    except OSError:
        return
    if len(raw) > MAX_JSON_BYTES:
        logger.warning("config.json inválido e grande demais para preservar cópia .bak.")
        return
    backup = path.with_name(path.name + ".bak")
    try:
        if backup.exists() and backup.read_bytes() == raw:
            return
        write_private_bytes(backup, raw)
        logger.warning("config.json inválido preservado em %s; usando padrões.", backup.name)
    except OSError:
        logger.warning("config.json inválido e não foi possível preservar cópia .bak.")


def apply_env_overrides(config: Config) -> Config:
    """``PAINELMAC_PORT``/``PAINELMAC_INTERVAL`` por cima do arquivo (só memória)."""
    port_env = os.environ.get("PAINELMAC_PORT")
    if port_env:
        with contextlib.suppress(ValueError):
            config.port = _as_port(int(port_env), config.port)
    interval_env = os.environ.get("PAINELMAC_INTERVAL")
    if interval_env:
        with contextlib.suppress(ValueError):
            config.interval_seconds = _as_float(
                float(interval_env), config.interval_seconds, 0.2, 60.0
            )
    return config


def _deep_merge(base: dict[str, Any], overlay: dict[str, Any]) -> dict[str, Any]:
    """``overlay`` por cima de ``base``, preservando chaves desconhecidas."""
    merged = copy.deepcopy(base)
    for key, value in overlay.items():
        if isinstance(value, dict) and isinstance(merged.get(key), dict):
            merged[key] = _deep_merge(merged[key], value)
        else:
            merged[key] = copy.deepcopy(value)
    return merged


def _merged_for_write_locked(
    path: Path, config: Config, strip_env: bool = True
) -> dict[str, Any]:
    """Dict a gravar: valores de ``config`` + chaves desconhecidas do arquivo.

    Overrides de ambiente nunca são persistidos: se ``PAINELMAC_PORT``/
    ``PAINELMAC_INTERVAL`` estão definidos, o valor do arquivo (se houver)
    é mantido em vez do valor efetivo em memória.
    """
    raw = read_json(path, {})
    base = raw if isinstance(raw, dict) else {}
    merged = _deep_merge(base, config.to_dict())
    if strip_env and os.environ.get("PAINELMAC_PORT"):
        if "port" in base:
            merged["port"] = base["port"]
        else:
            merged.pop("port", None)
    if strip_env and os.environ.get("PAINELMAC_INTERVAL"):
        if "interval_seconds" in base:
            merged["interval_seconds"] = base["interval_seconds"]
        else:
            merged.pop("interval_seconds", None)
    return merged


def load_config(create: bool = True) -> Config:
    """Carrega a configuração, criando os padrões na primeira execução.

    JSON inválido (ou que não é objeto) é preservado em ``.bak`` e os
    padrões são usados. ``PAINELMAC_PORT``/``PAINELMAC_INTERVAL``
    sobrescrevem o arquivo, validados como os campos do arquivo. A
    sequência checar-criar roda sob a trava: dois processos subindo juntos
    não sobrescrevem a configuração um do outro com padrões.
    """
    ensure_home()
    path = config_path()
    with file_lock(path):
        if not path.exists():
            config = Config()
            if create:
                write_private_json(path, _merged_for_write_locked(path, config))
        else:
            data = read_json(path, None)
            if isinstance(data, dict):
                config = Config.from_dict(data)
            else:
                _preserve_invalid_config(path)
                config = Config()
                if create:
                    write_private_json(
            path, _merged_for_write_locked(path, config, strip_env=False)
        )
    return apply_env_overrides(config)


def save_config(config: Config) -> Path:
    """Grava a configuração em ``config.json`` com permissão 0600, sob trava.

    Chaves desconhecidas do arquivo atual são preservadas e overrides de
    ambiente não são persistidos.
    """
    ensure_home()
    path = config_path()
    with file_lock(path):
        write_private_json(path, _merged_for_write_locked(path, config))
    return path


def modify_config(mutator: Callable[[Config], None]) -> Config:
    """Ler-modificar-gravar atômico entre processos: relê dentro da trava.

    O mutator enxerga os valores do arquivo (sem override de ambiente, que
    não pode vazar para o disco); o retorno já traz o override aplicado
    para quem vai usar a configuração efetiva.
    """
    ensure_home()
    path = config_path()
    with file_lock(path):
        raw = read_json(path, None)
        if isinstance(raw, dict):
            config = Config.from_dict(raw)
        elif path.exists():
            _preserve_invalid_config(path)
            config = Config()
        else:
            config = Config()
        mutator(config)
        write_private_json(
            path, _merged_for_write_locked(path, config, strip_env=False)
        )
    return apply_env_overrides(config)


def mdns_disabled() -> bool:
    """``PAINELMAC_NO_MDNS=1`` desliga o anúncio mDNS (testes)."""
    return os.environ.get("PAINELMAC_NO_MDNS", "").strip() in {"1", "true", "sim"}
