"""Anúncio mDNS/Bonjour ``_painelmac._tcp`` (seção 6.7), sem token."""

from __future__ import annotations

import contextlib
import logging
import re
import socket
from typing import Any

logger = logging.getLogger("painelmac.discovery")

SERVICE_TYPE = "_painelmac._tcp.local."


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
    """Registra o serviço; falha de mDNS não é fatal."""

    def __init__(self, machine_name: str, port: int) -> None:
        self.machine_name = sanitize_service_name(machine_name)
        self.port = port
        self._zeroconf: Any = None
        self._info: Any = None

    def start(self) -> bool:
        try:
            from zeroconf import ServiceInfo, Zeroconf

            from .pairing import local_ip

            ip = local_ip()
            self._info = ServiceInfo(
                SERVICE_TYPE,
                f"{self.machine_name}{INSTANCE_SUFFIX}.{SERVICE_TYPE}",
                addresses=[socket.inet_aton(ip)],
                port=self.port,
                properties={"v": "1", "name": self.machine_name, "auth": "token"},
                server=f"{_sanitize_host_label(socket.gethostname())}.local.",
            )
            self._zeroconf = Zeroconf()
            try:
                self._zeroconf.register_service(self._info)
            except Exception:
                with contextlib.suppress(Exception):
                    self._zeroconf.close()
                raise
            logger.info("Anúncio mDNS ativo em %s:%d.", ip, self.port)
            return True
        except Exception:
            logger.warning("Não foi possível anunciar via mDNS; seguindo sem ele.")
            self._zeroconf = None
            self._info = None
            return False

    def stop(self) -> None:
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
