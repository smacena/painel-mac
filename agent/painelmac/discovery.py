"""Anúncio mDNS/Bonjour ``_painelmac._tcp`` (seção 6.7), sem token."""

from __future__ import annotations

import logging
import socket

logger = logging.getLogger("painelmac.discovery")

SERVICE_TYPE = "_painelmac._tcp.local."


class Discovery:
    """Registra o serviço; falha de mDNS não é fatal."""

    def __init__(self, machine_name: str, port: int) -> None:
        self.machine_name = machine_name
        self.port = port
        self._zeroconf = None
        self._info = None

    def start(self) -> bool:
        try:
            from zeroconf import ServiceInfo, Zeroconf

            from .pairing import local_ip

            ip = local_ip()
            self._info = ServiceInfo(
                SERVICE_TYPE,
                f"{self.machine_name} (Painel Mac).{SERVICE_TYPE}",
                addresses=[socket.inet_aton(ip)],
                port=self.port,
                properties={"v": "1", "name": self.machine_name, "auth": "token"},
                server=f"{socket.gethostname().split('.')[0]}.local.",
            )
            self._zeroconf = Zeroconf()
            self._zeroconf.register_service(self._info)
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
