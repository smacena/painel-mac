"""Testes do anúncio mDNS/Bonjour (discovery.py)."""

import sys
from types import SimpleNamespace
from unittest.mock import patch

from painelmac.discovery import INSTANCE_SUFFIX, Discovery, sanitize_service_name
from painelmac.pairing import is_announceable_ip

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
        discovery = Discovery("Mac", 8765, ip_provider=lambda: "192.0.2.10")
        assert discovery.start() is False
    assert closed == [True]


# --------------------------------------------------------------- N11
def test_announceable_ip_rejects_loopback_and_friends():
    assert is_announceable_ip("127.0.0.1") is False
    assert is_announceable_ip("127.5.0.9") is False
    assert is_announceable_ip("0.0.0.0") is False
    assert is_announceable_ip("169.254.10.20") is False
    assert is_announceable_ip("::1") is False
    assert is_announceable_ip("nao-e-ip") is False
    assert is_announceable_ip("") is False
    assert is_announceable_ip("192.168.0.42") is True
    assert is_announceable_ip("10.0.0.7") is True


def test_discovery_loopback_then_network_appears_then_ip_changes():
    # Sequência da auditoria: 127.0.0.1 -> IP A -> IP B (e rede some).
    events = []

    class FakeZeroconf:
        def register_service(self, info):
            events.append(("register", info.addresses))

        def unregister_service(self, info):
            events.append(("unregister", info.addresses))

        def close(self):
            events.append(("close", None))

    def fake_service_info(_type, _name, addresses, port, properties, server):
        return SimpleNamespace(addresses=addresses, port=port)

    fake_module = SimpleNamespace(
        ServiceInfo=fake_service_info, Zeroconf=FakeZeroconf
    )
    current = {"ip": "127.0.0.1"}
    discovery = Discovery(
        "Mac", 8765, ip_provider=lambda: current["ip"],
        check_interval_seconds=30.0,
    )
    import socket

    ip_a = socket.inet_aton("192.168.0.42")
    ip_b = socket.inet_aton("192.168.0.99")
    with patch.dict(sys.modules, {"zeroconf": fake_module}):
        # Subiu antes do Wi-Fi: nada é anunciado (nunca loopback).
        assert discovery.start() is False
        assert discovery.announced_ip is None
        assert events == []
        # Rede apareceu: registra o IP A.
        current["ip"] = "192.168.0.42"
        assert discovery.refresh(now=1000.0) is True
        assert discovery.announced_ip == "192.168.0.42"
        assert events == [("register", [ip_a])]
        # Mesmo IP na reverificação: não re-registra à toa.
        assert discovery.refresh(now=1030.0) is True
        assert events == [("register", [ip_a])]
        # IP mudou: retira o anúncio velho e registra o IP B.
        current["ip"] = "192.168.0.99"
        assert discovery.refresh(now=1060.0) is True
        assert discovery.announced_ip == "192.168.0.99"
        assert events[1:] == [
            ("unregister", [ip_a]), ("close", None), ("register", [ip_b]),
        ]
        # Rede sumiu: retira o anúncio em vez de deixar endereço velho.
        current["ip"] = "127.0.0.1"
        assert discovery.refresh(now=1090.0) is False
        assert discovery.announced_ip is None
        assert events[-2:] == [("unregister", [ip_b]), ("close", None)]
        # Depois do stop, refresh não re-anuncia.
        discovery.stop()
        current["ip"] = "192.168.0.42"
        assert discovery.refresh(now=1120.0) is False
        assert discovery.announced_ip is None


def test_discovery_recheck_due_every_30_seconds():
    discovery = Discovery(
        "Mac", 8765, ip_provider=lambda: "127.0.0.1",
        check_interval_seconds=30.0,
    )
    assert discovery.due(now=0.0) is True  # nunca verificou
    assert discovery.refresh(now=100.0) is False  # loopback: sem anúncio
    assert discovery.due(now=129.9) is False
    assert discovery.due(now=130.0) is True
    discovery.stop()
    assert discovery.due(now=1000.0) is False


def test_mdns_label_max_63_bytes():
    name = sanitize_service_name("áéíóú" * 20)
    assert len((name + INSTANCE_SUFFIX).encode("utf-8")) <= 63
