"""Testes de dispositivos/pareamento (seções 7.11, 8.8 e 13.1)."""

import json
import os
import threading
from unittest.mock import patch

import pytest
from conftest import make_app, pair_token
from fastapi.testclient import TestClient

from painelmac.devices import (
    CODE_ALPHABET,
    DeviceLimitError,
    DeviceStore,
    PairingManager,
    generate_code,
    normalize_code,
)


def test_code_alphabet_and_format():
    for _ in range(50):
        code = generate_code()
        assert len(code) == 9 and code[4] == "-"
        raw = code.replace("-", "")
        assert len(raw) == 8
        assert all(ch in CODE_ALPHABET for ch in raw)
        assert not set(raw) & set("0O1I")
    assert normalize_code("k7p4-9qxm") == "K7P49QXM"
    assert normalize_code("K7P49QXM") == "K7P49QXM"


def test_code_single_use(tmp_path):
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    assert pairing.verify_and_consume(code.lower(), now=1010.0) is True
    assert pairing.verify_and_consume(code, now=1020.0) is False


def test_code_expires_in_5_minutes(tmp_path):
    pairing = PairingManager(base=tmp_path)
    code, expires = pairing.create_code(now=1000.0)
    assert expires == 1300.0
    assert pairing.verify_and_consume(code, now=1301.0) is False


def test_code_invalidated_after_5_errors(tmp_path):
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    for _ in range(5):
        assert pairing.verify_and_consume("AAAA-AAAA", now=1010.0) is False
    assert pairing.verify_and_consume(code, now=1020.0) is False


def test_new_code_invalidates_previous(tmp_path):
    pairing = PairingManager(base=tmp_path)
    first, _ = pairing.create_code(now=1000.0)
    second, _ = pairing.create_code(now=1010.0)
    if first != second:
        assert pairing.verify_and_consume(first, now=1020.0) is False
    assert pairing.verify_and_consume(second, now=1030.0) is True


def test_pairing_file_has_no_clear_code(tmp_path):
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    content = (tmp_path / "pairing.json").read_text(encoding="utf-8")
    assert normalize_code(code) not in content
    assert oct((tmp_path / "pairing.json").stat().st_mode & 0o777) == "0o600"


def test_device_token_hash_only_and_auth(tmp_path):
    store = DeviceStore(base=tmp_path)
    device, token = store.add_device("Fire HD 8", now=1000.0)
    assert len(token) == 43
    content = (tmp_path / "devices.json").read_text(encoding="utf-8")
    assert token not in content
    data = json.loads(content)
    assert data[0]["device_id"] == device.device_id
    assert "token_hash" in data[0]
    assert oct((tmp_path / "devices.json").stat().st_mode & 0o777) == "0o600"
    assert store.authenticate(token, now=1010.0).device_id == device.device_id
    assert store.authenticate("token-errado", now=1010.0) is None
    assert store.authenticate("", now=1010.0) is None


def test_last_seen_at_most_once_per_minute(tmp_path):
    store = DeviceStore(base=tmp_path)
    device, token = store.add_device("Celular", now=1000.0)
    store.authenticate(token, now=1030.0)
    assert store.list_devices()[0].last_seen == 1000.0
    store.authenticate(token, now=1061.0)
    assert store.list_devices()[0].last_seen == 1061.0
    assert device.device_id


def test_revoke_and_revoke_all(tmp_path):
    store = DeviceStore(base=tmp_path)
    first, first_token = store.add_device("Um", now=1000.0)
    _second, second_token = store.add_device("Dois", now=1000.0)
    assert store.revoke(first.device_id) is True
    assert store.authenticate(first_token, now=1010.0) is None
    assert store.authenticate(second_token, now=1010.0) is not None
    assert store.revoke("d_inexistente") is False
    assert store.revoke_all() == 1
    assert store.authenticate(second_token, now=1020.0) is None


def test_revocation_seen_by_other_instance(tmp_path):
    """Revogação via CLI (outra instância/processo) vale sem reiniciar."""
    server_store = DeviceStore(base=tmp_path)
    device, token = server_store.add_device("Tablet", now=1000.0)
    assert server_store.authenticate(token, now=1010.0) is not None
    cli_store = DeviceStore(base=tmp_path)
    assert cli_store.revoke(device.device_id) is True
    assert server_store.authenticate(token, now=1020.0) is None
    assert server_store.exists(device.device_id) is False


def test_device_limit_10(tmp_path):
    store = DeviceStore(base=tmp_path)
    for index in range(10):
        store.add_device(f"Aparelho {index}", now=1000.0)
    with pytest.raises(DeviceLimitError):
        store.add_device("Décimo primeiro", now=1000.0)


# ---------------------------------------------------------- auditoria A10
def test_code_errors_block_only_the_ip(tmp_path):
    """5 erros do IP A bloqueiam só A; o código segue válido para B."""
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    for _ in range(5):
        assert pairing.verify_and_consume(
            "AAAA-AAAA", now=1010.0, ip="192.0.2.1"
        ) is False
    # Nem o código certo entra pelo IP bloqueado (401 no /pair)...
    assert pairing.verify_and_consume(code, now=1020.0, ip="192.0.2.1") is False
    # ...mas outro IP pareia normalmente, e o uso continua único.
    assert pairing.verify_and_consume(code, now=1020.0, ip="192.0.2.2") is True
    assert pairing.verify_and_consume(code, now=1030.0, ip="192.0.2.3") is False


def test_blocked_ip_does_not_burn_global_budget(tmp_path):
    """Repetir o erro já bloqueado não invalida o código para os outros."""
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    for _ in range(40):
        assert pairing.verify_and_consume(
            "AAAA-AAAA", now=1010.0, ip="192.0.2.1"
        ) is False
    assert pairing.verify_and_consume(code, now=1020.0, ip="192.0.2.2") is True


def test_code_invalidated_after_25_global_errors(tmp_path):
    """25 erros somados (5 IPs x 5) invalidam para todo mundo."""
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    for index in range(5):
        for _ in range(5):
            assert pairing.verify_and_consume(
                "AAAA-AAAA", now=1010.0, ip=f"192.0.2.{index + 1}"
            ) is False
    assert not (tmp_path / "pairing.json").exists()
    assert pairing.verify_and_consume(code, now=1020.0, ip="192.0.2.99") is False


def test_code_survives_24_global_errors(tmp_path):
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    for index in range(4):
        for _ in range(5):
            pairing.verify_and_consume("AAAA-AAAA", now=1010.0, ip=f"192.0.2.{index}")
    for _ in range(4):
        pairing.verify_and_consume("AAAA-AAAA", now=1010.0, ip="192.0.2.50")
    assert pairing.verify_and_consume(code, now=1020.0, ip="192.0.2.99") is True


def test_ip_error_map_has_entry_cap(tmp_path):
    """Mapa por IP tem teto com despejo do mais velho (sem vazar memória)."""
    from painelmac.devices import CODE_IP_ERROR_MAX_ENTRIES

    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    for index in range(CODE_IP_ERROR_MAX_ENTRIES):
        pairing._ip_errors[(f"hash-velho-{index}", "192.0.2.1")] = 1
    assert pairing.verify_and_consume(
        "AAAA-AAAA", now=1010.0, ip="192.0.2.2"
    ) is False
    assert len(pairing._ip_errors) <= CODE_IP_ERROR_MAX_ENTRIES
    assert ("hash-velho-0", "192.0.2.1") not in pairing._ip_errors
    assert pairing.verify_and_consume(code, now=1020.0, ip="192.0.2.3") is True


def test_tampered_attempts_counter_invalidates(tmp_path):
    pairing = PairingManager(base=tmp_path)
    code, _ = pairing.create_code(now=1000.0)
    data = json.loads((tmp_path / "pairing.json").read_text(encoding="utf-8"))
    data["attempts"] = "zero"
    (tmp_path / "pairing.json").write_text(json.dumps(data), encoding="utf-8")
    assert pairing.verify_and_consume(code, now=1010.0, ip="192.0.2.1") is False
    assert not (tmp_path / "pairing.json").exists()


# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


def test_devices_concurrent_adds_no_lost_update(tmp_path):
    def add(index):
        DeviceStore(base=tmp_path).add_device(f"Aparelho {index}")

    threads = [threading.Thread(target=add, args=(i,)) for i in range(8)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join()
    devices = DeviceStore(base=tmp_path).list_devices()
    assert len(devices) == 8
    assert len({d.device_id for d in devices}) == 8
    assert all(len(d.device_id) == len("d_") + 12 for d in devices)  # item 24


# --------------------------------------------------------------- item 17
def test_device_limit_checked_before_consuming_code(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    devices = [store.add_device(f"Aparelho {i}")[0] for i in range(10)]
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        full = client.post("/api/v1/pair",
                           json={"code": code, "device_name": "Novo"})
        assert full.status_code == 409
        assert full.json()["error"]["code"] == "device_limit"
        # O código NÃO foi consumido: revogando um, o mesmo código funciona.
        assert store.revoke(devices[0].device_id)
        ok = client.post("/api/v1/pair",
                         json={"code": code, "device_name": "Novo"})
        assert ok.status_code == 200


def test_add_device_save_failure_no_ghost(tmp_path, monkeypatch):
    store = DeviceStore(base=tmp_path)
    store.add_device("Um")
    with patch("painelmac.devices.write_private_json",
               side_effect=OSError("disco cheio")), pytest.raises(OSError):
        store.add_device("Fantasma")
    assert [d.name for d in store.list_devices()] == ["Um"]


# --------------------------------------------------------------- item 20
def test_pair_full_counts_rate_limit(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    for index in range(10):
        store.add_device(f"Aparelho {index}")
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        response = client.post("/api/v1/pair",
                               json={"code": code, "device_name": "Novo"})
        assert response.status_code == 409
    limiter = app.state.painelmac.rate_limiter
    assert sum(len(f) for f in limiter._failures.values()) == 1


def test_devices_cache_detects_inplace_rewrite(tmp_path):
    store = DeviceStore(base=tmp_path)
    device, _token = store.add_device("Um")
    assert store.exists(device.device_id)
    path = tmp_path / "devices.json"
    stat_before = path.stat()
    raw = path.read_bytes().replace(b'"Um"', b'"Do"')  # mesmo tamanho
    assert len(raw) == stat_before.st_size
    with path.open("r+b") as handle:  # mesmo inode
        handle.write(raw)
    os.utime(path, ns=(stat_before.st_atime_ns, stat_before.st_mtime_ns))
    assert store.list_devices()[0].name == "Do"  # hash detecta a troca


def test_pairing_code_custom_ttl(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    _code, expires = PairingManager().create_code(now=1000.0, ttl_seconds=3600)
    assert expires == 4600.0


def test_surrogates_in_pairing_do_not_500(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    with TestClient(app, base_url="http://127.0.0.1") as client:
        # Código/nome com surrogate: rejeitado limpo (401/422), nunca 500.
        for payload in (
            b'{"code": "\\ud800abc", "device_name": "Teste"}',
            b'{"code": "ABCD-EFGH", "device_name": "Fire \\ud800 HD"}',
            b'{"code": "ABCD-EFGH", "device_name": "\\ud800"}',
        ):
            response = client.post(
                "/api/v1/pair", content=payload,
                headers={"Content-Type": "application/json"},
            )
            assert response.status_code in (401, 422), response.text
        # Pareamento normal segue funcionando depois.
        assert pair_token(client)
    # devices.json com surrogate no nome: lê, lista e grava sem explodir.
    from painelmac.devices import DeviceStore
    from painelmac.security import hash_token

    (tmp_path / "devices.json").write_bytes(
        b'[{"device_id": "d_x", "name": "Fire \\ud800", "token_hash": "'
        + hash_token("token").encode()
        + b'", "created_at": "2026-01-01T00:00:00Z", "last_seen": null}]'
    )
    store = DeviceStore()
    devices = store.list_devices()
    assert len(devices) == 1 and "\ud800" not in devices[0].name
    store.add_device("Novo aparelho")
    (tmp_path / "devices.json").read_bytes().decode("utf-8")


# --------------------------------------------------------------- R7-11
def test_replace_device_at_limit_in_store(tmp_path):
    store = DeviceStore(base=tmp_path)
    added = [store.add_device(f"Aparelho {i}", now=1000.0) for i in range(10)]
    old_device, old_token = added[0]
    assert store.find_by_token(old_token).device_id == old_device.device_id
    assert store.find_by_token("token-invalido") is None
    assert store.find_by_token("") is None

    new_device, new_token = store.add_device(
        "Mesmo aparelho", now=2000.0, replace_device_id=old_device.device_id
    )
    devices = store.list_devices()
    assert len(devices) == 10  # substituiu, não somou
    assert new_device.device_id != old_device.device_id
    assert store.authenticate(old_token, now=2010.0) is None
    assert store.authenticate(new_token, now=2010.0).device_id == (
        new_device.device_id
    )
    # Os outros 9 continuam pareados.
    assert {d.device_id for d in devices} == (
        {d.device_id for d, _t in added[1:]} | {new_device.device_id}
    )
    # Substituir id inexistente com a casa cheia segue recusado.
    with pytest.raises(DeviceLimitError):
        store.add_device("Extra", replace_device_id="d_inexistente")


def test_pair_with_valid_token_replaces_at_limit(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    added = [store.add_device(f"Aparelho {i}") for i in range(10)]
    old_device, old_token = added[0]
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        response = client.post(
            "/api/v1/pair",
            json={"code": code, "device_name": "Mesmo aparelho"},
            headers={"Authorization": f"Bearer {old_token}"},
        )
        assert response.status_code == 200, response.text
        body = response.json()
        assert body["api_version"] == 1  # contrato intacto
        assert body["device_id"] != old_device.device_id
        assert len(store.list_devices()) == 10
        # Token antigo não autentica mais; o novo, sim.
        assert client.get(
            "/api/v1/devices",
            headers={"Authorization": f"Bearer {old_token}"},
        ).status_code == 401
        assert client.get(
            "/api/v1/devices",
            headers={"Authorization": f"Bearer {body['token']}"},
        ).status_code == 200


def test_pair_with_invalid_or_absent_token_at_limit_unchanged(
    tmp_path, monkeypatch
):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    for index in range(10):
        store.add_device(f"Aparelho {index}")
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        for headers in ({}, {"Authorization": "Bearer token-invalido"}):
            response = client.post(
                "/api/v1/pair",
                json={"code": code, "device_name": "Novo"},
                headers=headers,
            )
            assert response.status_code == 409
            assert response.json()["error"]["code"] == "device_limit"
        # Código não foi consumido nas recusas (comportamento atual):
        # revogando um, o mesmo código pareia.
        assert store.revoke(store.list_devices()[0].device_id)
        ok = client.post(
            "/api/v1/pair", json={"code": code, "device_name": "Novo"}
        )
        assert ok.status_code == 200


def test_pair_valid_token_wrong_code_keeps_old_device(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    added = [store.add_device(f"Aparelho {i}") for i in range(10)]
    old_device, old_token = added[0]
    with TestClient(app, base_url="http://127.0.0.1") as client:
        PairingManager().create_code()
        response = client.post(
            "/api/v1/pair",
            json={"code": "AAAA-AAAA", "device_name": "Mesmo aparelho"},
            headers={"Authorization": f"Bearer {old_token}"},
        )
        assert response.status_code == 401
        assert response.json()["error"]["code"] == "invalid_code"
    # Código errado não revoga o aparelho antigo.
    assert store.exists(old_device.device_id)
    assert store.authenticate(old_token) is not None
    assert len(store.list_devices()) == 10


def test_pair_with_valid_token_below_limit_also_replaces(tmp_path, monkeypatch):
    app = make_app(tmp_path, monkeypatch)
    store = DeviceStore()
    old_device, old_token = store.add_device("Aparelho")
    with TestClient(app, base_url="http://127.0.0.1") as client:
        code, _ = PairingManager().create_code()
        response = client.post(
            "/api/v1/pair",
            json={"code": code, "device_name": "Aparelho"},
            headers={"Authorization": f"Bearer {old_token}"},
        )
        assert response.status_code == 200, response.text
    assert len(store.list_devices()) == 1  # substituiu, não duplicou
    assert not store.exists(old_device.device_id)
