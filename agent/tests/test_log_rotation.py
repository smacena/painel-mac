"""Rotação dos logs do launchd (N6, corrigida na R7-9).

O StandardErrorPath/StandardOutPath do launchd não têm rotação
própria: sem teto, um crash-loop faria agent.err.log e agent.out.log
crescerem sem limite. Acima de 1 MB, o conteúdo é copiado para .1
(um backup, 0600) e o original é TRUNCADO, nunca renomeado — o
launchd já abriu o arquivo (acréscimo) antes de o agente rodar, e
renomear faria o processo em execução seguir escrevendo no .1.
A verificação roda na inicialização e periodicamente no poll local.
"""

import logging
import os
import stat
from pathlib import Path

from painelmac.__main__ import ERR_LOG_MAX_BYTES, rotate_oversized_log, setup_logging


def test_missing_log_is_not_rotated(tmp_path):
    assert rotate_oversized_log(tmp_path / "agent.err.log") is False


def test_small_log_is_kept(tmp_path):
    err = tmp_path / "agent.err.log"
    err.write_bytes(b"erro\n")
    assert rotate_oversized_log(err) is False
    assert err.read_bytes() == b"erro\n"
    assert not (tmp_path / "agent.err.log.1").exists()


def test_log_at_the_limit_is_kept(tmp_path):
    err = tmp_path / "agent.err.log"
    err.write_bytes(b"x" * ERR_LOG_MAX_BYTES)
    assert rotate_oversized_log(err) is False
    assert err.exists()


def test_oversized_log_rotates_keeping_one_private_backup(tmp_path):
    err = tmp_path / "agent.err.log"
    backup = tmp_path / "agent.err.log.1"
    backup.write_bytes(b"backup antigo")
    err.write_bytes(b"y" * (ERR_LOG_MAX_BYTES + 1))
    err.chmod(0o644)

    inode = err.stat().st_ino
    assert rotate_oversized_log(err) is True

    # R7-9: original continua existindo (mesmo inode), truncado a
    # zero; o conteúdo foi para o .1. Nada de renomear.
    assert err.exists()
    assert err.stat().st_ino == inode
    assert err.stat().st_size == 0
    assert backup.read_bytes() == b"y" * (ERR_LOG_MAX_BYTES + 1)
    assert stat.S_IMODE(backup.stat().st_mode) == 0o600
    assert stat.S_IMODE(err.stat().st_mode) == 0o600
    # Um backup só: nada de .2 acumulando.
    assert not (tmp_path / "agent.err.log.2").exists()


def test_setup_logging_rotates_err_log_in_log_dir(tmp_path, monkeypatch):
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_CONSOLE_LOG", "1")
    # Isola o candidato fixo do launchd (~/Library/Logs/...) no tmp.
    monkeypatch.setattr(Path, "home", classmethod(lambda cls: tmp_path))
    log_dir = tmp_path / "logs"
    log_dir.mkdir()
    err = log_dir / "agent.err.log"
    err.write_bytes(b"z" * (ERR_LOG_MAX_BYTES + 1))

    root = logging.getLogger()
    previous = root.handlers
    try:
        setup_logging()
        assert err.exists() and err.stat().st_size == 0  # truncado (R7-9)
        assert (log_dir / "agent.err.log.1").stat().st_size == ERR_LOG_MAX_BYTES + 1
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = previous


def test_setup_logging_rotates_out_log_too(tmp_path, monkeypatch):
    # N6 (ponta): agent.out.log segue o mesmo mecanismo do err.log.
    monkeypatch.setenv("PAINELMAC_HOME", str(tmp_path))
    monkeypatch.setenv("PAINELMAC_NO_CONSOLE_LOG", "1")
    monkeypatch.setattr(Path, "home", classmethod(lambda cls: tmp_path))
    log_dir = tmp_path / "logs"
    log_dir.mkdir()
    out = log_dir / "agent.out.log"
    out.write_bytes(b"s" * (ERR_LOG_MAX_BYTES + 1))
    out.chmod(0o644)
    err = log_dir / "agent.err.log"
    err.write_bytes(b"erro pequeno\n")

    root = logging.getLogger()
    previous = root.handlers
    try:
        setup_logging()
        assert out.exists() and out.stat().st_size == 0  # truncado (R7-9)
        assert stat.S_IMODE(out.stat().st_mode) == 0o600
        backup = log_dir / "agent.out.log.1"
        assert backup.stat().st_size == ERR_LOG_MAX_BYTES + 1
        assert stat.S_IMODE(backup.stat().st_mode) == 0o600
        assert not (log_dir / "agent.out.log.2").exists()
        # Log pequeno fica como está.
        assert err.read_bytes() == b"erro pequeno\n"
    finally:
        for handler in root.handlers:
            handler.close()
        root.handlers = previous


def test_open_append_descriptor_writes_from_start_after_rotation(tmp_path):
    # R7-9, o coração do achado: o launchd mantém o arquivo aberto em
    # modo de acréscimo. Após copiar+truncar, a próxima escrita desse
    # descritor cai no início do original — não no .1, sem buraco.
    err = tmp_path / "agent.err.log"
    err.write_bytes(b"y" * (ERR_LOG_MAX_BYTES + 1))
    fd = os.open(err, os.O_WRONLY | os.O_APPEND)
    try:
        assert rotate_oversized_log(err) is True
        os.write(fd, b"linha nova\n")
    finally:
        os.close(fd)
    assert err.read_bytes() == b"linha nova\n"
    backup = tmp_path / "agent.err.log.1"
    assert backup.stat().st_size == ERR_LOG_MAX_BYTES + 1
    assert b"linha nova" not in backup.read_bytes()


def test_small_log_permission_is_tightened(tmp_path):
    err = tmp_path / "agent.err.log"
    err.write_bytes(b"erro\n")
    err.chmod(0o644)
    assert rotate_oversized_log(err) is False
    assert err.read_bytes() == b"erro\n"
    assert stat.S_IMODE(err.stat().st_mode) == 0o600


def test_symlink_log_is_never_followed_or_truncated(tmp_path):
    target = tmp_path / "alvo.txt"
    target.write_bytes(b"y" * (ERR_LOG_MAX_BYTES + 1))
    err = tmp_path / "agent.err.log"
    err.symlink_to(target)
    assert rotate_oversized_log(err) is False
    assert target.stat().st_size == ERR_LOG_MAX_BYTES + 1
    assert not (tmp_path / "agent.err.log.1").exists()


def test_rotation_failure_never_raises_and_keeps_original(tmp_path):
    # .1 como diretório: substituir falha; original fica intacto,
    # sem temporário vazado e sem exceção.
    err = tmp_path / "agent.err.log"
    err.write_bytes(b"y" * (ERR_LOG_MAX_BYTES + 1))
    (tmp_path / "agent.err.log.1").mkdir()
    assert rotate_oversized_log(err) is False
    assert err.stat().st_size == ERR_LOG_MAX_BYTES + 1
    assert [p.name for p in tmp_path.iterdir() if p.name.endswith(".tmp")] == []
    # Diretório no lugar do log e caminho impossível também não levantam.
    assert rotate_oversized_log(tmp_path) is False
    assert rotate_oversized_log(tmp_path / "sem" / "pasta" / "agent.err.log") is False


async def test_periodic_rotation_check_in_local_poll(tmp_path, monkeypatch):
    # R7-9: o poll local reverifica periodicamente (não só na subida),
    # respeitando o intervalo; na demo não mexe nos logs reais.
    from conftest import make_app

    from painelmac.server import state as state_module

    app = make_app(tmp_path, monkeypatch)
    state = app.state.painelmac
    calls = []
    monkeypatch.setattr(
        state_module, "rotate_launchd_logs", lambda: calls.append(1)
    )
    assert await state._maybe_rotate_launchd_logs(now=1000.0) is True
    assert await state._maybe_rotate_launchd_logs(now=1001.0) is False
    assert calls == [1]
    later = 1000.0 + state_module.LOG_ROTATION_CHECK_SECONDS
    assert await state._maybe_rotate_launchd_logs(now=later) is True
    assert calls == [1, 1]
    state.demo = True
    assert await state._maybe_rotate_launchd_logs(now=later + 9999.0) is False
    assert calls == [1, 1]
