"""Testes da CLI ``painelmac`` (__main__): comandos com home temporário."""

import argparse
import json
import logging
import os
import re
import stat
import threading

import pytest
from fastapi.testclient import TestClient

from painelmac.__main__ import (
    SensitiveQueryFilter,
    _http_json,
    _temperature_diagnosis,
    build_parser,
    cmd_clipboard,
    cmd_devices,
    cmd_diagnose,
    cmd_pair,
    cmd_run,
    cmd_status,
    cmd_tls,
    main,
    mask_sensitive,
    parent_is_gone,
    parse_parent_pid,
    prepare_demo_env,
    setup_logging,
    start_parent_watchdog,
    uvicorn_kwargs,
)
from painelmac.config import Config, load_config, save_config
from painelmac.devices import DeviceStore


@pytest.fixture()
def home(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    monkeypatch.delenv("PAINELMAC_TOKEN", raising=False)
    return tmp_path


# ---------------------------------------------------------- auditoria A13
class _FakeResponse:
    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False

    def read(self, amount=-1):
        body = b'{"ok": true}'
        return body[:amount] if amount >= 0 else body


@pytest.mark.parametrize(
    "url",
    [
        "https://exemplo.com:8765/api/v1/health",
        "https://192.0.2.10:8765/api/v1/health",
        "https://meu-mac.local:8765/api/v1/health",
        "http://127.0.0.1:8765/api/v1/health",
    ],
)
def test_http_json_no_unverified_context_outside_loopback(monkeypatch, url):
    """A13: fora de loopback HTTPS, contexto padrão (verificação ligada)."""
    captured = {}

    def fake_urlopen(request, timeout=None, context=None):
        captured["context"] = context
        return _FakeResponse()

    def forbidden():
        raise AssertionError("contexto sem verificação fora de loopback")

    monkeypatch.setattr("painelmac.__main__.urllib.request.urlopen", fake_urlopen)
    monkeypatch.setattr("painelmac.__main__.ssl._create_unverified_context", forbidden)
    assert _http_json(url) == {"ok": True}
    assert captured["context"] is None


@pytest.mark.parametrize(
    "url",
    [
        "https://127.0.0.1:8765/api/v1/health",
        "https://localhost:8765/api/v1/health",
        "https://[::1]:8765/api/v1/health",
    ],
)
def test_http_json_unverified_context_only_on_loopback(monkeypatch, url):
    """A13: certificado autoassinado local só é aceito em loopback."""
    sentinel = object()
    captured = {}

    def fake_urlopen(request, timeout=None, context=None):
        captured["context"] = context
        return _FakeResponse()

    monkeypatch.setattr("painelmac.__main__.urllib.request.urlopen", fake_urlopen)
    monkeypatch.setattr(
        "painelmac.__main__.ssl._create_unverified_context", lambda: sentinel
    )
    assert _http_json(url) == {"ok": True}
    assert captured["context"] is sentinel


# ------------------------------------------------------------- bind (A9)
def test_bind_config_default_and_validation():
    assert Config().bind == "0.0.0.0"
    assert Config.from_dict({"bind": "127.0.0.1"}).bind == "127.0.0.1"
    assert Config.from_dict({"bind": "::1"}).bind == "::1"
    assert Config.from_dict({"bind": "meu-mac.local"}).bind == "meu-mac.local"
    for invalid in ("", "com espaco", "a/b", 123, None, ["127.0.0.1"]):
        assert Config.from_dict({"bind": invalid}).bind == "0.0.0.0", invalid


def test_uvicorn_kwargs_uses_configured_bind():
    assert uvicorn_kwargs(Config())["host"] == "0.0.0.0"
    assert uvicorn_kwargs(Config(bind="127.0.0.1"))["host"] == "127.0.0.1"


def test_run_bind_option_parsed_and_validated(home, capsys):
    args = build_parser().parse_args(["run", "--bind", "127.0.0.1"])
    assert args.bind == "127.0.0.1"
    bad = argparse.Namespace(port=None, demo=False, demo_seed=42, bind="com espaco")
    assert cmd_run(bad) == 2
    assert "inválido" in capsys.readouterr().err
    assert not (home / "config.json").exists()  # não persistiu nada


# ---------------------------------------------------------------- comandos
def test_cmd_pair_creates_code(home, capsys):
    assert cmd_pair(argparse.Namespace()) == 0
    out = capsys.readouterr().out
    assert re.search(r"[A-Z2-9]{4}-[A-Z2-9]{4}", out)
    assert (home / "pairing.json").exists()


def test_main_pair_and_no_command(home, capsys):
    assert main(["pair"]) == 0
    assert (home / "pairing.json").exists()
    capsys.readouterr()
    assert main([]) == 2
    assert "usage" in capsys.readouterr().out.lower()


def test_cmd_devices_list_revoke_all(home, capsys):
    empty = argparse.Namespace(action=None, device_id=None, all=False)
    assert cmd_devices(empty) == 0
    assert "Nenhum dispositivo" in capsys.readouterr().out

    store = DeviceStore()
    device, _token = store.add_device("Aparelho de teste")
    assert cmd_devices(empty) == 0
    out = capsys.readouterr().out
    assert device.device_id in out and "Aparelho de teste" in out

    missing = argparse.Namespace(action="revoke", device_id="d_inexistente", all=False)
    assert cmd_devices(missing) == 1
    assert "não encontrado" in capsys.readouterr().err

    no_id = argparse.Namespace(action="revoke", device_id=None, all=False)
    assert cmd_devices(no_id) == 2
    capsys.readouterr()

    revoke = argparse.Namespace(action="revoke", device_id=device.device_id, all=False)
    assert cmd_devices(revoke) == 0
    assert "revogado" in capsys.readouterr().out
    assert store.list_devices() == []

    store.add_device("Um")
    store.add_device("Dois")
    revoke_all = argparse.Namespace(action="revoke", device_id=None, all=True)
    assert cmd_devices(revoke_all) == 0
    assert "2 dispositivo(s)" in capsys.readouterr().out
    assert store.list_devices() == []


def test_cmd_clipboard_on_off_status_images(home, capsys):
    def clip(action, images_action=None):
        return argparse.Namespace(action=action, images_action=images_action)

    assert cmd_clipboard(clip("status")) == 0
    out = capsys.readouterr().out
    assert "Histórico de texto: desligado" in out
    assert "Agente em execução: não" in out

    assert cmd_clipboard(clip("on")) == 0
    assert "LIGADO" in capsys.readouterr().out
    assert load_config().clipboard.enabled is True

    assert cmd_clipboard(clip("images", "on")) == 0
    assert "LIGADAS" in capsys.readouterr().out
    assert load_config().clipboard.images.enabled is True

    assert cmd_clipboard(clip("images", "off")) == 0
    capsys.readouterr()
    assert load_config().clipboard.images.enabled is False

    assert cmd_clipboard(clip("off")) == 0
    assert "DESLIGADO" in capsys.readouterr().out
    assert load_config().clipboard.enabled is False


def test_cmd_clipboard_clear_local_request(home, capsys):
    args = argparse.Namespace(action="clear", images_action=None)
    assert cmd_clipboard(args) == 0
    assert "Pedido de limpeza gravado" in capsys.readouterr().out
    assert (home / "clipboard-clear.request").exists()


def test_cmd_clipboard_clear_with_token(home, monkeypatch, capsys):
    monkeypatch.setenv("PAINELMAC_TOKEN", "token-de-teste")
    calls = []
    monkeypatch.setattr(
        "painelmac.__main__._http_json",
        lambda url, token=None, method="GET": calls.append((url, token, method)) or {},
    )
    args = argparse.Namespace(action="clear", images_action=None)
    assert cmd_clipboard(args) == 0
    assert "apagado" in capsys.readouterr().out
    assert calls and calls[0][1] == "token-de-teste" and calls[0][2] == "DELETE"
    assert not (home / "clipboard-clear.request").exists()

    # Agente inacessível com token: cai para o pedido local.
    monkeypatch.setattr(
        "painelmac.__main__._http_json", lambda *a, **k: None
    )
    assert cmd_clipboard(args) == 0
    assert "pedido local" in capsys.readouterr().out
    assert (home / "clipboard-clear.request").exists()


def test_cmd_status(home, monkeypatch, capsys):
    monkeypatch.setattr(
        "painelmac.__main__._http_json",
        lambda url, **k: {"name": "Mac-de-Teste", "version": "1.0.0"},
    )
    assert cmd_status(argparse.Namespace()) == 0
    assert "Mac-de-Teste" in capsys.readouterr().out
    monkeypatch.setattr("painelmac.__main__._http_json", lambda url, **k: None)
    assert cmd_status(argparse.Namespace()) == 1
    assert "não respondeu" in capsys.readouterr().out


def test_cmd_diagnose(home, capsys):
    save_config(Config(port=59999, machine_name="Mac-de-Teste"))
    DeviceStore().add_device("Aparelho de teste")
    assert cmd_diagnose(argparse.Namespace()) == 0
    out = capsys.readouterr().out
    assert "Diagnóstico do Painel Mac (sem segredos)" in out
    assert "Dispositivos pareados: 1" in out
    assert "Porta configurada: 59999" in out
    assert "Porta respondendo localmente: não" in out
    assert "token" not in out.lower().split("configuração:")[1].splitlines()[0]


# --------------------------------------------------------------- N16/N17
def test_temperature_diagnosis_explains_arm64():
    config = Config(enable_temperature=True)
    line = _temperature_diagnosis(config, machine="arm64", system="Darwin")
    assert "Apple Silicon" in line
    assert "features.temperature=false" in line
    assert "enable_temperature" in line
    line = _temperature_diagnosis(config, machine="x86_64", system="Darwin")
    assert "ligada" in line and "Intel" in line


def test_status_and_diagnose_warn_about_tls_expiry(home, monkeypatch, capsys):
    config = Config(port=59999, machine_name="Mac-de-Teste")
    config.tls.enabled = True
    save_config(config)
    warning = (
        "Certificado TLS expira em 10 dia(s) (2027-01-15); ao expirar, "
        "um certificado novo será gerado, o fingerprint vai mudar e os "
        "aparelhos pareados precisarão parear de novo."
    )
    monkeypatch.setattr("painelmac.tls.expiry_warning", lambda base=None: warning)
    from datetime import UTC, datetime

    monkeypatch.setattr(
        "painelmac.tls.certificate_not_after",
        lambda base=None: datetime(2027, 1, 15, tzinfo=UTC),
    )
    monkeypatch.setattr(
        "painelmac.__main__._http_json",
        lambda url, **k: {"name": "Mac-de-Teste", "version": "1.1.0"},
    )
    assert cmd_status(argparse.Namespace()) == 0
    out = capsys.readouterr().out
    assert "Aviso:" in out and "expira em 10 dia(s)" in out

    assert cmd_diagnose(argparse.Namespace()) == 0
    out = capsys.readouterr().out
    assert "Certificado TLS expira em: 2027-01-15" in out
    assert "Aviso:" in out and "parear de novo" in out
    assert "Temperatura:" in out


def test_cmd_tls_status_on_off(home, capsys):
    assert cmd_tls(argparse.Namespace(action="status")) == 0
    out = capsys.readouterr().out
    assert "HTTPS: desligado" in out

    assert cmd_tls(argparse.Namespace(action="on")) == 0
    out = capsys.readouterr().out
    assert "HTTPS LIGADO" in out and "Fingerprint" in out
    assert load_config().tls.enabled is True

    assert cmd_tls(argparse.Namespace(action="status")) == 0
    assert "HTTPS: ligado" in capsys.readouterr().out

    assert cmd_tls(argparse.Namespace(action="off")) == 0
    capsys.readouterr()
    assert load_config().tls.enabled is False


def test_main_clipboard_images_requires_action(home):
    with pytest.raises(SystemExit) as excinfo:
        main(["clipboard", "images"])
    assert excinfo.value.code == 2


def test_config_roundtrip_keeps_bind(home):
    save_config(Config(bind="127.0.0.1"))
    raw = json.loads((home / "config.json").read_text(encoding="utf-8"))
    assert raw["bind"] == "127.0.0.1"
    assert load_config().bind == "127.0.0.1"


# ------------------------------------------- regressões das auditorias
# (movidas de test_regressions*.py, reagrupadas por módulo — A14)


# --------------------------------------------------------------- item 1
def test_uvicorn_kwargs_no_access_log_no_proxy_headers():
    kwargs = uvicorn_kwargs(Config())
    assert kwargs["access_log"] is False  # token do WS não vai para o log
    assert kwargs["proxy_headers"] is False
    assert kwargs["ws_max_size"] == 64 * 1024


def test_run_invalid_port_not_persisted(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    args = argparse.Namespace(port=70000, demo=False, demo_seed=42)
    assert cmd_run(args) == 2
    assert not (tmp_path / "config.json").exists()


# --------------------------------------------------------------- item 11
def test_demo_env_isolated(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    save_config(Config(port=9999))
    previous = os.environ.get("PAINELMAC_HOME")
    try:
        demo_home = prepare_demo_env()
        assert demo_home != tmp_path
        config = load_config()
        assert config.port == 8765  # não leu a config real
        assert config.clipboard.enabled is False
        assert DeviceStore().list_devices() == []
    finally:
        if previous is None:
            os.environ.pop("PAINELMAC_HOME", None)
        else:
            os.environ["PAINELMAC_HOME"] = previous


# --------------------------------------------------------------- item 20
def test_setup_logging_permissions_and_no_console(tmp_path, monkeypatch):
    import logging

    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_CONSOLE_LOG", "1")
    root = logging.getLogger()
    previous = root.handlers
    try:
        path = setup_logging()
        assert len(root.handlers) == 1  # só arquivo, sem duplicar console
        assert stat.S_IMODE(path.parent.stat().st_mode) == 0o700
        assert stat.S_IMODE(path.stat().st_mode) == 0o600
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = previous


# --------------------------------------------------------------- item 1
def test_uvicorn_ws_token_masked_in_log_record():
    record = logging.LogRecord(
        "uvicorn.error", logging.INFO, __file__, 1,
        '%s - "WebSocket %s" [accepted]',
        ("127.0.0.1:1234", "/api/v1/ws/stats?token=SEGREDO123&interval_ms=1000"),
        None,
    )
    assert SensitiveQueryFilter().filter(record) is True
    formatted = logging.Formatter("%(message)s").format(record)
    assert "SEGREDO123" not in formatted
    assert "token=***" in formatted
    assert "interval_ms=1000" in formatted  # log continua útil
    assert "abc" not in mask_sensitive("GET /x?code=abc&password=xyz Bearer abc12345678")
    kwargs = uvicorn_kwargs(Config())
    assert kwargs["access_log"] is False
    filters = kwargs["log_config"]["filters"]
    assert filters["mask_sensitive"]["()"].endswith("SensitiveQueryFilter")
    for handler in kwargs["log_config"]["handlers"].values():
        assert "mask_sensitive" in handler["filters"]


# --------------------------------------------------------------- item 13
def test_log_rotation_born_private(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_CONSOLE_LOG", "1")
    root = logging.getLogger()
    previous = root.handlers
    try:
        path = setup_logging()
        handler = root.handlers[0]
        assert any(isinstance(f, SensitiveQueryFilter) for f in handler.filters)
        logging.getLogger("teste").info("linha")
        handler.flush()
        handler.doRollover()
        assert stat.S_IMODE(path.stat().st_mode) == 0o600
        rotated = path.with_name(path.name + ".1")
        assert rotated.exists()
        assert stat.S_IMODE(rotated.stat().st_mode) == 0o600
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = previous


def test_http_json_bounded_and_dict_only(monkeypatch):
    class FakeResponse:
        def __init__(self, body):
            self.body = body

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

        def read(self, amount=-1):
            return self.body[:amount] if amount >= 0 else self.body

    for body, expected in [
        (b'{"ok": true}', {"ok": True}),
        (b"[1, 2, 3]", None),
        (b"x" * (128 * 1024), None),
        (b"[" * 5000 + b"]" * 5000, None),
    ]:
        monkeypatch.setattr(
            "painelmac.__main__.urllib.request.urlopen",
            lambda *a, _body=body, **k: FakeResponse(_body),
        )
        assert _http_json("http://127.0.0.1:8765/api/v1/health") == expected


def test_devices_all_without_revoke_is_usage_error(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    args = argparse.Namespace(action=None, device_id=None, all=True)
    assert cmd_devices(args) == 2
    args = argparse.Namespace(action="revoke", device_id="d_x", all=True)
    assert cmd_devices(args) == 2


def test_cmd_pair_validates_tls_before_creating_code(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    config = load_config()
    config.tls.enabled = True
    save_config(config)

    def boom():
        assert not (tmp_path / "pairing.json").exists()  # código ainda não nasceu
        raise RuntimeError("tls quebrado")

    monkeypatch.setattr("painelmac.tls.ensure_certificate", boom)
    assert cmd_pair(argparse.Namespace()) == 1
    assert not (tmp_path / "pairing.json").exists()


# --------------------------------------------------------------- item 1
def test_mask_sensitive_percent_encoding_variants():
    variants = [
        "/api/v1/ws/stats?%74oken=SEGREDO123&interval_ms=1000",
        "/api/v1/ws/stats?token%3dSEGREDO123&interval_ms=1000",
        "/api/v1/ws/stats?%74oken%3DSEGREDO123&interval_ms=1000",
        "/api/v1/ws/stats?%2574oken=SEGREDO123&interval_ms=1000",  # dupla
        "/x?access_token=SEGREDO123&interval_ms=1000",
        "/x?access%5Ftoken=SEGREDO123&interval_ms=1000",
        "/x?refresh-token=SEGREDO123&interval_ms=1000",
        "/x?api%5Fkey=SEGREDO123&interval_ms=1000",
        "/x?client_secret=SEGREDO123&interval_ms=1000",
    ]
    for line in variants:
        masked = mask_sensitive(line)
        assert "SEGREDO123" not in masked, line
        assert "***" in masked, line
        assert "interval_ms=1000" in masked, line  # log continua útil
    # Não sensíveis intactos; Bearer e userinfo mascarados.
    assert mask_sensitive("port=8765 demo=False") == "port=8765 demo=False"
    assert "abc12345678" not in mask_sensitive("Bearer abc12345678")
    assert "senha123" not in mask_sensitive("https://usuario:senha123@host:8765/")
    # Registro de log do uvicorn com nome codificado.
    record = logging.LogRecord(
        "uvicorn.error", logging.INFO, __file__, 1,
        '%s - "WebSocket %s" [accepted]',
        ("127.0.0.1:1234", "/api/v1/ws/stats?%74oken=SEGREDO123"),
        None,
    )
    assert SensitiveQueryFilter().filter(record) is True
    assert "SEGREDO123" not in logging.Formatter("%(message)s").format(record)


# --------------------------------------------------------------- item 2
def test_demo_prints_own_pairing_code_and_pairs(tmp_path, monkeypatch, capsys):
    real_home = tmp_path / "real"
    monkeypatch.setenv("PAINELMAC_HOME", str(real_home))
    monkeypatch.setenv("PAINELMAC_NO_MDNS", "1")
    save_config(Config(port=9999))
    captured = {}

    def fake_uvicorn_run(app, **kwargs):
        captured["app"] = app
        captured["kwargs"] = kwargs

    monkeypatch.setattr("uvicorn.run", fake_uvicorn_run)
    root = logging.getLogger()
    old_handlers = list(root.handlers)
    try:
        args = argparse.Namespace(port=8899, demo=True, demo_seed=42)
        assert cmd_run(args) == 0
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = old_handlers
    out = capsys.readouterr().out
    match = re.search(r"Código de pareamento: ([A-Z2-9]{4}-[A-Z2-9]{4})", out)
    assert match, out
    assert "8899" in out  # endereço com a porta da demo
    assert "Home temporário da demonstração:" in out
    # Home real intacto: sem pairing.json, config sem mudança.
    assert not (real_home / "pairing.json").exists()
    assert json.loads((real_home / "config.json").read_text())["port"] == 9999
    # O código impresso pareia na demo (antes: 401) e é uso único.
    with TestClient(captured["app"], base_url="http://127.0.0.1") as client:
        paired = client.post(
            "/api/v1/pair",
            json={"code": match.group(1), "device_name": "Aparelho demo"},
        )
        assert paired.status_code == 200, paired.text
        again = client.post(
            "/api/v1/pair",
            json={"code": match.group(1), "device_name": "Outro"},
        )
        assert again.status_code == 401


# --------------------------------------------------------------- item 3
def test_uvicorn_kwargs_slowloris_limits():
    kwargs = uvicorn_kwargs(Config())
    assert kwargs["limit_concurrency"] == 64
    assert kwargs["timeout_graceful_shutdown"] == 5


# -------------------------------------------------------------- item 10
def test_parent_pid_parsing_and_gone_logic(monkeypatch):
    monkeypatch.delenv("PAINELMAC_PARENT_PID", raising=False)
    assert parse_parent_pid(None) is None
    assert parse_parent_pid("") is None
    assert parse_parent_pid("abc") is None
    assert parse_parent_pid("1") is None
    assert parse_parent_pid(str(os.getpid())) is None
    assert parse_parent_pid("4242") == 4242
    assert start_parent_watchdog() is None  # sem env: comportamento atual

    def alive_kill(pid, sig):
        return None

    def dead_kill(pid, sig):
        raise ProcessLookupError

    def denied_kill(pid, sig):
        raise PermissionError

    # Pai vivo e ainda é o ppid: não sai.
    assert parent_is_gone(4242, getppid=lambda: 4242, kill=alive_kill) is False
    # Reparentado: sai mesmo se o PID antigo parecer vivo (reuso).
    assert parent_is_gone(4242, getppid=lambda: 1, kill=alive_kill) is True
    # Pai sumiu: sai.
    assert parent_is_gone(4242, getppid=lambda: 4242, kill=dead_kill) is True
    # Erro ambíguo não mata o agente.
    assert parent_is_gone(4242, getppid=lambda: 4242, kill=denied_kill) is False
    # Inválido/próprio PID nunca mata.
    assert parent_is_gone(1, getppid=lambda: 999, kill=dead_kill) is False
    assert parent_is_gone(
        4242, getppid=lambda: 999, kill=dead_kill, own_pid=4242
    ) is False
    # Lançamento via wrapper: ppid inicial != PID do app não é morte;
    # ppid mudar depois, ou o PID do app sumir, é.
    assert parent_is_gone(
        4242, getppid=lambda: 5555, kill=alive_kill, initial_ppid=5555
    ) is False
    assert parent_is_gone(
        4242, getppid=lambda: 1, kill=alive_kill, initial_ppid=5555
    ) is True
    assert parent_is_gone(
        4242, getppid=lambda: 5555, kill=dead_kill, initial_ppid=5555
    ) is True


def test_parent_watchdog_fires_on_gone():
    fired = threading.Event()
    ppids = iter([4242, 1, 1, 1])  # filho direto, depois reparentado
    thread = start_parent_watchdog(
        4242,
        interval_seconds=0.01,
        on_gone=fired.set,
        getppid=lambda: next(ppids, 1),
        kill=lambda pid, sig: None,
    )
    assert thread is not None
    assert fired.wait(timeout=2.0)
    thread.join(timeout=2.0)
    assert not thread.is_alive()


def test_cmd_run_bind_persisted_and_used(home, monkeypatch, capsys):
    import logging

    captured = {}
    monkeypatch.setattr(
        "uvicorn.run", lambda app, **kwargs: captured.update(kwargs)
    )
    root = logging.getLogger()
    old_handlers = list(root.handlers)
    try:
        args = argparse.Namespace(
            port=None, demo=False, demo_seed=42, bind="127.0.0.1"
        )
        assert cmd_run(args) == 0
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = old_handlers
    assert captured["host"] == "127.0.0.1"
    assert load_config().bind == "127.0.0.1"  # persistido p/ outros comandos
    capsys.readouterr()
