"""Anúncio mDNS/Bonjour ``_painelmac._tcp`` (seção 6.7), sem token."""

from __future__ import annotations

import contextlib
import logging
import re
import socket
import threading
import time
from collections.abc import Callable
from typing import Any

from .pairing import is_announceable_ip, local_ip

logger = logging.getLogger("painelmac.discovery")

SERVICE_TYPE = "_painelmac._tcp.local."

# Reverificação do IP (N11): o agente pode subir no login antes do
# Wi-Fi (local_ip devolve loopback) ou o IP pode mudar depois; a cada
# ~30 s o anúncio é conferido e refeito se o endereço mudou/apareceu.
RECHECK_INTERVAL_SECONDS = 30.0

INSTANCE_SUFFIX = " (Painel Mac)"


def _truncate_utf8(text: str, max_bytes: int) -> str:
    encoded = text.encode("utf-8")
    if len(encoded) <= max_bytes:
        return text
    return encoded[:max_bytes].decode("utf-8", errors="ignore").strip()


def sanitize_service_name(name: str) -> str:
    """Nome seguro para instância DNS-SD: sem ponto/controle.

    O label completo (nome + sufixo) cabe em 63 BYTES UTF-8, o teto de
    um label DNS — nome multibyte longo não quebra o anúncio.
    """
    cleaned = "".join(ch for ch in name if ch.isprintable() and ch != ".")
    cleaned = " ".join(cleaned.split())[:40].strip()
    cleaned = _truncate_utf8(cleaned, 63 - len(INSTANCE_SUFFIX.encode("utf-8")))
    return cleaned or "Painel Mac"


def _sanitize_host_label(hostname: str) -> str:
    label = re.sub(r"[^A-Za-z0-9-]", "-", hostname.split(".")[0]).strip("-")
    return label[:63] or "painel-mac"


class Discovery:
    """Registra o serviço; falha de mDNS não é fatal.

    Nunca anuncia loopback (N11): sem IP de rede, fica sem anunciar e
    ``refresh`` (chamado periodicamente pelo agente, a cada
    ``check_interval_seconds``) registra quando a rede aparecer e
    re-registra quando o IP mudar. Se a rede sumir, retira o anúncio
    em vez de deixar um endereço velho publicado.
    """

    def __init__(
        self,
        machine_name: str,
        port: int,
        *,
        ip_provider: Callable[[], str] = local_ip,
        check_interval_seconds: float = RECHECK_INTERVAL_SECONDS,
    ) -> None:
        self.machine_name = sanitize_service_name(machine_name)
        self.port = port
        self._ip_provider = ip_provider
        self.check_interval_seconds = check_interval_seconds
        self._zeroconf: Any = None
        self._info: Any = None
        self._announced_ip: str | None = None
        self._last_check: float | None = None
        self._stopped = False
        self._lock = threading.Lock()

    @property
    def announced_ip(self) -> str | None:
        """IP atualmente anunciado, ou ``None`` se não há anúncio."""
        with self._lock:
            return self._announced_ip

    def start(self) -> bool:
        """Primeira tentativa de anúncio; ``refresh`` segue tentando."""
        with self._lock:
            self._stopped = False
        return self.refresh()

    def due(self, now: float | None = None) -> bool:
        """True se já passou o intervalo desde a última verificação."""
        moment = time.monotonic() if now is None else now
        with self._lock:
            if self._stopped:
                return False
            return (
                self._last_check is None
                or moment - self._last_check >= self.check_interval_seconds
            )

    def refresh(self, now: float | None = None) -> bool:
        """Confere o IP e ajusta o anúncio; devolve se está anunciado."""
        moment = time.monotonic() if now is None else now
        with self._lock:
            if self._stopped:
                return False
            self._last_check = moment
            try:
                ip = self._ip_provider()
            except Exception:
                ip = ""
            if not is_announceable_ip(ip):
                if self._announced_ip is not None:
                    logger.warning(
                        "Rede local indisponível (%s); retirando o anúncio mDNS.",
                        ip or "sem IP",
                    )
                    self._unregister_locked()
                else:
                    logger.info(
                        "Sem IP de rede local ainda (%s); mDNS aguarda a rede.",
                        ip or "sem IP",
                    )
                return False
            if ip == self._announced_ip:
                return True  # já anunciado neste endereço
            if self._announced_ip is not None:
                logger.info(
                    "IP local mudou de %s para %s; re-anunciando via mDNS.",
                    self._announced_ip,
                    ip,
                )
                self._unregister_locked()
            return self._register_locked(ip)

    def _register_locked(self, ip: str) -> bool:
        try:
            from zeroconf import ServiceInfo, Zeroconf

            info = ServiceInfo(
                SERVICE_TYPE,
                f"{self.machine_name}{INSTANCE_SUFFIX}.{SERVICE_TYPE}",
                addresses=[socket.inet_aton(ip)],
                port=self.port,
                properties={
                    "v": "1",
                    "name": self.machine_name,
                    "auth": "token",
                    "host": f"{_sanitize_host_label(socket.gethostname())}.local",
                },
                server=f"{_sanitize_host_label(socket.gethostname())}.local.",
            )
            zeroconf = Zeroconf()
            try:
                zeroconf.register_service(info)
            except Exception:
                with contextlib.suppress(Exception):
                    zeroconf.close()
                raise
        except Exception:
            logger.warning("Não foi possível anunciar via mDNS; seguindo sem ele.")
            self._zeroconf = None
            self._info = None
            self._announced_ip = None
            return False
        self._zeroconf = zeroconf
        self._info = info
        self._announced_ip = ip
        logger.info("Anúncio mDNS ativo em %s:%d.", ip, self.port)
        return True

    def _unregister_locked(self) -> None:
        try:
            if self._zeroconf is not None and self._info is not None:
                self._zeroconf.unregister_service(self._info)
            if self._zeroconf is not None:
                self._zeroconf.close()
        except Exception:
            logger.warning("Falha ao encerrar o anúncio mDNS.")
        finally:
            self._zeroconf = None
            self._info = None
            self._announced_ip = None

    def stop(self) -> None:
        with self._lock:
            # Marca parado ANTES de retirar: um refresh concorrente ou
            # posterior não re-anuncia um Discovery já encerrado.
            self._stopped = True
            self._unregister_locked()
