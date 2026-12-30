"""Dispositivos pareados e código de pareamento (seções 7.11 e 8.8).

Decisão de desenho (agente via launchd x CLI separada): o código de
pareamento vive em ``~/.painel-mac/pairing.json`` (0600), gravado pela CLI
``painelmac pair`` e relido pelo servidor a cada tentativa — guardando só o
hash do código, a expiração e o contador de erros. Da mesma forma,
``devices.json`` é relido quando o mtime muda, para a revogação feita pela
CLI valer sem reiniciar o agente (inclusive fechando os WebSockets).
"""

from __future__ import annotations

import contextlib
import hashlib
import math
import re
import secrets
import threading
import time
from collections import OrderedDict
from collections.abc import Iterator
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from .config import (
    MAX_JSON_BYTES,
    file_lock,
    home_dir,
    parse_json_bytes,
    read_json,
    write_private_json,
)
from .models import iso_utc_seconds
from .security import hash_token, token_matches

CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # sem 0, O, 1, I
CODE_LENGTH = 8
CODE_TTL_SECONDS = 300.0
CODE_MAX_ERRORS = 5  # erros por IP (em memória): bloqueia só aquele IP
CODE_MAX_GLOBAL_ERRORS = 25  # erros somados (em disco): invalidam o código
CODE_IP_ERROR_MAX_ENTRIES = 1024  # teto do mapa IP->erros (despejo do mais velho)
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
    # isprintable já exclui surrogates soltos; o filtro explícito deixa
    # a garantia visível (nome com \ud800 não pode explodir a gravação).
    cleaned = "".join(
        ch for ch in name.strip()
        if ch.isprintable() and not 0xD800 <= ord(ch) <= 0xDFFF
    )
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
    def from_dict(cls, data: dict[str, Any]) -> Device | None:
        """``None`` para registro malformado (tipos errados, hash inválido).

        Nome gigante é truncado e datas NaN/Infinity/fora de faixa viram 0:
        um devices.json adulterado não derruba nem envenena o agente.
        """
        device_id = data.get("device_id")
        token_hash = data.get("token_hash")
        if not isinstance(device_id, str) or not device_id or len(device_id) > 64:
            return None
        if not isinstance(token_hash, str) or not re.fullmatch(
            r"[0-9a-fA-F]{64}", token_hash
        ):
            return None
        raw_name = data.get("name", "")
        name = sanitize_device_name(raw_name) if isinstance(raw_name, str) else ""
        return cls(
            device_id=device_id,
            name=name or "Dispositivo",
            token_hash=token_hash.lower(),
            created_at=_parse_iso(data.get("created_at")),
            last_seen=_parse_iso(data.get("last_seen")) or None,
        )


def _parse_iso(value: Any) -> float:
    if isinstance(value, bool):
        return 0.0
    if isinstance(value, int | float):
        number = float(value)
        # NaN/Infinity e épocas absurdas (ano 9999+) não são datas válidas.
        return number if math.isfinite(number) and 0 <= number <= 4_102_444_800 else 0.0
    if not isinstance(value, str) or not value:
        return 0.0
    from datetime import UTC, datetime

    try:
        parsed = datetime.strptime(value[:32], "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=UTC)
    except (ValueError, OverflowError, OSError):
        return 0.0
    return parsed.timestamp()


class DeviceStore:
    """``devices.json`` (0600) só com hashes; relido quando o mtime muda."""

    def __init__(self, base: Path | None = None) -> None:
        self._base = base
        self._lock = threading.RLock()
        self._cache: list[Device] = []
        self._cache_key: str | None = None

    @property
    def path(self) -> Path:
        return (self._base or home_dir()) / "devices.json"

    def _read_raw(self) -> bytes | None:
        try:
            with self.path.open("rb") as handle:
                return handle.read(MAX_JSON_BYTES + 1)
        except OSError:
            return None

    def _load_locked(self, force: bool = False) -> list[Device]:
        # Cache validado pelo HASH do conteúdo: troca in-place com mesmo
        # inode/tamanho/mtime (reescrita preservando timestamps) também é
        # detectada. O arquivo é pequeno (<=10 dispositivos).
        raw_bytes = self._read_raw()
        key = hashlib.sha256(raw_bytes).hexdigest() if raw_bytes is not None else None
        if force or key != self._cache_key:
            raw = parse_json_bytes(raw_bytes, []) if raw_bytes is not None else []
            devices: list[Device] = []
            if isinstance(raw, list):
                for item in raw[:100]:
                    if isinstance(item, dict):
                        device = Device.from_dict(item)
                        if device is not None:
                            devices.append(device)
            self._cache = devices
            self._cache_key = key
        return self._cache

    def _save_locked(self, devices: list[Device]) -> None:
        """Grava primeiro; só confirma o cache depois do sucesso.

        Se a escrita falhar, relê o arquivo para não deixar dispositivo
        fantasma no cache e propaga o erro.
        """
        try:
            write_private_json(self.path, [device.to_dict() for device in devices])
        except BaseException:
            self._load_locked(force=True)
            raise
        self._cache = devices
        raw_bytes = self._read_raw()
        self._cache_key = (
            hashlib.sha256(raw_bytes).hexdigest() if raw_bytes is not None else None
        )

    @contextlib.contextmanager
    def mutation_lock(self) -> Iterator[None]:
        """Trava de thread + entre processos para ler-modificar-gravar.

        Quem segura pode chamar os métodos do store (reentrante) — usado
        no pareamento para checar o limite, consumir o código e adicionar
        o dispositivo sem corrida com outro processo.
        """
        with self._lock, file_lock(self.path):
            yield

    def count(self) -> int:
        with self._lock:
            return len(self._load_locked())

    def is_full(self) -> bool:
        return self.count() >= MAX_DEVICES

    def list_devices(self) -> list[Device]:
        with self._lock:
            return list(self._load_locked())

    def exists(self, device_id: str) -> bool:
        with self._lock:
            return any(d.device_id == device_id for d in self._load_locked())

    def find_by_token(self, token: str) -> Device | None:
        """Dispositivo do token, sem tocar ``last_seen`` (R7-11).

        Leitura forçada do disco: quem chama sob ``mutation_lock``
        decide limite/substituição sobre o estado atual, inclusive
        revogação feita por outro processo. Token vazio/inválido: None.
        """
        if not token:
            return None
        with self._lock:
            return next(
                (
                    d
                    for d in self._load_locked(force=True)
                    if token_matches(token, d.token_hash)
                ),
                None,
            )

    def add_device(
        self,
        name: str,
        now: float | None = None,
        replace_device_id: str | None = None,
    ) -> tuple[Device, str]:
        """Cria o dispositivo e devolve ``(device, token em claro)`` uma única vez.

        Com ``replace_device_id`` (R7-11), o dispositivo antigo sai na
        mesma gravação em que o novo entra: parear de novo o mesmo
        aparelho não conta no limite de 10, e o token antigo deixa de
        valer no mesmo instante. Id inexistente não substitui nada e
        o limite vale como sempre.
        """
        moment = time.time() if now is None else now
        with self.mutation_lock():
            devices = list(self._load_locked(force=True))
            remaining = [
                d for d in devices if d.device_id != replace_device_id
            ]
            if len(remaining) >= MAX_DEVICES:
                raise DeviceLimitError(
                    "Limite de 10 dispositivos pareados. Revogue algum com "
                    "'painelmac devices revoke <id>' e tente de novo."
                )
            token = secrets.token_urlsafe(32)
            existing_ids = {d.device_id for d in devices}
            device_id = f"d_{secrets.token_hex(6)}"
            while device_id in existing_ids:
                device_id = f"d_{secrets.token_hex(6)}"
            device = Device(
                device_id=device_id,
                name=sanitize_device_name(name) or "Dispositivo",
                token_hash=hash_token(token),
                created_at=moment,
                last_seen=moment,
            )
            self._save_locked([*remaining, device])
            return device, token

    def authenticate(self, token: str, now: float | None = None) -> Device | None:
        """Valida o token; atualiza ``last_seen`` no máximo 1 vez por minuto."""
        if not token:
            return None
        moment = time.time() if now is None else now
        with self._lock:
            matched = next(
                (d for d in self._load_locked() if token_matches(token, d.token_hash)),
                None,
            )
            if matched is None:
                return None
            if matched.last_seen is not None and moment - matched.last_seen < (
                LAST_SEEN_MIN_INTERVAL
            ):
                return matched
        # Atualização de last_seen é ler-modificar-gravar: trava entre
        # processos e releitura dentro dela. Falha de escrita/trava não
        # derruba a autenticação já validada; o cache é recarregado.
        try:
            return self._touch_last_seen(token, moment, matched)
        except (OSError, TimeoutError):
            return matched

    def _touch_last_seen(
        self, token: str, moment: float, matched: Device
    ) -> Device | None:
        with self.mutation_lock():
            devices = list(self._load_locked(force=True))
            for device in devices:
                if token_matches(token, device.token_hash):
                    if device.last_seen is None or moment - device.last_seen >= (
                        LAST_SEEN_MIN_INTERVAL
                    ):
                        updated = Device(
                            device_id=device.device_id,
                            name=device.name,
                            token_hash=device.token_hash,
                            created_at=device.created_at,
                            last_seen=moment,
                        )
                        new_list = [
                            updated if d.device_id == device.device_id else d
                            for d in devices
                        ]
                        with contextlib.suppress(OSError):
                            self._save_locked(new_list)
                            return updated
                    return device
            return None

    def revoke(self, device_id: str) -> bool:
        with self.mutation_lock():
            devices = list(self._load_locked(force=True))
            remaining = [d for d in devices if d.device_id != device_id]
            if len(remaining) == len(devices):
                return False
            self._save_locked(remaining)
            return True

    def revoke_all(self) -> int:
        with self.mutation_lock():
            count = len(self._load_locked(force=True))
            self._save_locked([])
            return count


class PairingManager:
    """Código de uso único em ``pairing.json`` (hash + expiração + erros).

    Erros são contados em duas camadas (auditoria A10): por IP, em
    memória — 5 erros bloqueiam só aquele IP, sem invalidar o código
    para os outros aparelhos da casa — e no total, em disco
    (``attempts``) — 25 erros somados invalidam o código. Tentativa de
    IP já bloqueado não incrementa o contador global: um atacante não
    queima o orçamento dos demais repetindo o erro do mesmo endereço.
    O mapa por IP tem teto de entradas com despejo do mais velho, para
    flood de IPs distintos não vazar memória (o teto global em disco
    continua valendo mesmo com despejo).
    """

    def __init__(self, base: Path | None = None) -> None:
        self._base = base
        self._lock = threading.RLock()
        # (hash do código, IP) -> erros; chavear pelo hash faz código novo
        # (criado por outro processo) nascer sem herdar bloqueios do velho.
        self._ip_errors: OrderedDict[tuple[str, str], int] = OrderedDict()

    @property
    def path(self) -> Path:
        return (self._base or home_dir()) / "pairing.json"

    def create_code(
        self, now: float | None = None, ttl_seconds: float = CODE_TTL_SECONDS
    ) -> tuple[str, float]:
        """Gera um código novo (invalida o anterior); devolve (código, expira_em).

        ``ttl_seconds`` maior só para a demonstração (home temporário
        isolado, dados fictícios): o código impresso na subida precisa
        durar a sessão de teste, não 5 minutos.
        """
        moment = time.time() if now is None else now
        with self._lock:
            self._ip_errors.clear()
        code = generate_code()
        expires_at = moment + ttl_seconds
        with self._lock, file_lock(self.path):
            write_private_json(
                self.path,
                {
                    "code_hash": hash_token(normalize_code(code)),
                    "expires_at": expires_at,
                    "attempts": 0,
                },
            )
        return code, expires_at

    def _forget_code_locked(self, code_hash: object) -> None:
        if isinstance(code_hash, str):
            for key in [k for k in self._ip_errors if k[0] == code_hash]:
                del self._ip_errors[key]

    def verify_and_consume(
        self, code: str, now: float | None = None, ip: str | None = None
    ) -> bool:
        """Confere o código: uso único, 5 min, erros por IP e no total.

        ``ip`` identifica a origem para o bloqueio por IP; sem ele todas
        as tentativas caem no mesmo balde (uso interno/testes). Devolve
        só ``bool``: IP bloqueado recebe o mesmo 401 de código inválido,
        sem vazar o estado do bloqueio nem mudar o contrato da API.
        """
        moment = time.time() if now is None else now
        normalized = normalize_code(code)
        origin = ip or ""
        with self._lock, file_lock(self.path):
            data = read_json(self.path, None)
            if not isinstance(data, dict):
                return False
            expires_at = data.get("expires_at")
            if (
                isinstance(expires_at, bool)
                or not isinstance(expires_at, int | float)
                or not math.isfinite(float(expires_at))
                or moment > float(expires_at)
            ):
                self._forget_code_locked(data.get("code_hash"))
                self.path.unlink(missing_ok=True)
                return False
            code_hash = data.get("code_hash", "")
            raw_attempts = data.get("attempts", 0)
            if isinstance(raw_attempts, bool) or not isinstance(
                raw_attempts, int | float
            ) or not math.isfinite(float(raw_attempts)):
                # Contador adulterado: invalida (não confia no arquivo).
                self._forget_code_locked(code_hash)
                self.path.unlink(missing_ok=True)
                return False
            if int(raw_attempts) >= CODE_MAX_GLOBAL_ERRORS:
                self._forget_code_locked(code_hash)
                self.path.unlink(missing_ok=True)
                return False
            ip_key = (code_hash if isinstance(code_hash, str) else "", origin)
            if self._ip_errors.get(ip_key, 0) >= CODE_MAX_ERRORS:
                return False  # só este IP bloqueado; código segue válido
            if (
                len(normalized) == CODE_LENGTH
                and isinstance(code_hash, str)
                and token_matches(normalized, code_hash)
            ):
                self._forget_code_locked(code_hash)
                self.path.unlink(missing_ok=True)  # uso único
                return True
            attempts = max(0, int(raw_attempts)) + 1
            errors = self._ip_errors.get(ip_key, 0) + 1
            self._ip_errors[ip_key] = errors
            self._ip_errors.move_to_end(ip_key)
            while len(self._ip_errors) > CODE_IP_ERROR_MAX_ENTRIES:
                self._ip_errors.popitem(last=False)  # despeja o mais velho
            if attempts >= CODE_MAX_GLOBAL_ERRORS:
                self._forget_code_locked(code_hash)
                self.path.unlink(missing_ok=True)
            else:
                data["attempts"] = attempts
                write_private_json(self.path, data)
            return False

    def has_active_code(self, now: float | None = None) -> bool:
        moment = time.time() if now is None else now
        data = read_json(self.path, None)
        if not isinstance(data, dict):
            return False
        expires_at = data.get("expires_at")
        return (
            not isinstance(expires_at, bool)
            and isinstance(expires_at, int | float)
            and math.isfinite(float(expires_at))
            and moment <= float(expires_at)
        )
