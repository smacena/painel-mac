"""Rotação dos logs do launchd na inicialização (N6).

O StandardErrorPath/StandardOutPath do launchd não têm rotação
própria: sem teto, um crash-loop faria agent.err.log e agent.out.log
crescerem sem limite. Acima de 1 MB, a inicialização (setup_logging)
renomeia cada um para .1, mantendo um único backup com permissão 0600.
"""

import logging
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

    assert rotate_oversized_log(err) is True

    assert not err.exists()  # o launchd recria na próxima subida
    assert backup.read_bytes() == b"y" * (ERR_LOG_MAX_BYTES + 1)
    assert stat.S_IMODE(backup.stat().st_mode) == 0o600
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
        assert not err.exists()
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
        assert not out.exists()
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
