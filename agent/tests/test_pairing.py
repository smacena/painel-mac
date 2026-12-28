"""QR/código de pareamento (pairing.py), incluindo R7-6 sem rede."""

from urllib.parse import parse_qs, urlsplit

from painelmac import pairing
from painelmac.pairing import local_hostname, pair_url, pairing_host, print_pairing


def test_local_hostname_sanitizes_label():
    assert local_hostname("MacBook-Air-de-Sandro.local") == (
        "macbook-air-de-sandro.local"
    )
    assert local_hostname("Mac do Exemplo!!!") == "mac-do-exemplo.local"
    assert local_hostname("...") == "painel-mac.local"
    assert local_hostname("") == "painel-mac.local"


def test_pairing_host_with_network_uses_ip(monkeypatch):
    monkeypatch.setattr(pairing, "local_ip", lambda: "192.168.0.42")
    assert pairing_host() == ("192.168.0.42", True)


def test_pairing_host_without_network_uses_local_name(monkeypatch):
    monkeypatch.setattr(pairing, "local_ip", lambda: "127.0.0.1")
    monkeypatch.setattr(
        pairing.socket, "gethostname", lambda: "MacBook-Air.local"
    )
    assert pairing_host() == ("macbook-air.local", False)


def test_print_pairing_without_network_warns_and_never_uses_loopback(
    monkeypatch, capsys
):
    # R7-6: sem rede, aviso "Mac sem rede local" e QR com nome .local;
    # nenhum 127.0.0.1 na tela nem na URL (formato intacto, só o host).
    monkeypatch.setattr(pairing, "local_ip", lambda: "127.0.0.1")
    monkeypatch.setattr(
        pairing.socket, "gethostname", lambda: "MacBook-Air.local"
    )
    url = print_pairing("ABCD-EFGH", 8765, "Mac de Teste")
    out = capsys.readouterr().out
    assert "Mac sem rede local" in out
    assert "127.0.0.1" not in out
    assert "127.0.0.1" not in url
    query = parse_qs(urlsplit(url).query)
    assert query["host"] == ["macbook-air.local"]
    assert query["port"] == ["8765"]
    assert query["code"] == ["ABCD-EFGH"]
    assert query["name"] == ["Mac de Teste"]


def test_print_pairing_with_network_unchanged(monkeypatch, capsys):
    monkeypatch.setattr(pairing, "local_ip", lambda: "192.168.0.42")
    url = print_pairing("ABCD-EFGH", 8765, "Mac de Teste")
    out = capsys.readouterr().out
    assert "sem rede local" not in out
    assert "http://192.168.0.42:8765/" in out
    assert url == pair_url("192.168.0.42", 8765, "ABCD-EFGH", "Mac de Teste")


def test_print_pairing_link_local_ip_also_warns(monkeypatch, capsys):
    # 169.254.x.x (DHCP não respondeu) também não é anunciável.
    monkeypatch.setattr(pairing, "local_ip", lambda: "169.254.10.20")
    monkeypatch.setattr(pairing.socket, "gethostname", lambda: "meu-mac")
    url = print_pairing("ABCD-EFGH", 8765, "Mac de Teste")
    out = capsys.readouterr().out
    assert "Mac sem rede local" in out
    assert "169.254.10.20" not in url
    assert parse_qs(urlsplit(url).query)["host"] == ["meu-mac.local"]
