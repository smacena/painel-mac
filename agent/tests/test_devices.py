"""Testes de dispositivos/pareamento (seções 7.11, 8.8 e 13.1)."""

import json

import pytest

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
