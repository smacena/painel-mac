"""Testes do anúncio mDNS/Bonjour (discovery.py)."""

import sys
from types import SimpleNamespace
from unittest.mock import patch

from painelmac.discovery import INSTANCE_SUFFIX, Discovery, sanitize_service_name

# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


# --------------------------------------------------------------- item 24
def test_discovery_sanitizes_name_and_closes_on_failure():
    assert sanitize_service_name("Mac.do Exemplo\n") == "Macdo Exemplo"
    assert sanitize_service_name("...") == "Painel Mac"
    assert Discovery("Mac.do Exemplo", 8765).machine_name == "Macdo Exemplo"

    closed = []

    class FakeZeroconf:
        def register_service(self, info):
            raise RuntimeError("falhou")

        def close(self):
            closed.append(True)

    fake_module = SimpleNamespace(
        ServiceInfo=lambda *args, **kwargs: SimpleNamespace(),
        Zeroconf=FakeZeroconf,
    )
    with patch.dict(sys.modules, {"zeroconf": fake_module}):
        assert Discovery("Mac", 8765).start() is False
    assert closed == [True]


def test_mdns_label_max_63_bytes():
    name = sanitize_service_name("áéíóú" * 20)
    assert len((name + INSTANCE_SUFFIX).encode("utf-8")) <= 63
