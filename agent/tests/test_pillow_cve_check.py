"""R7-8: ci/scripts/check-pillow-cve.py (prazo da exceção do CVE).

Sem rede nos testes: o fetch é substituído. O script falha quando
existir Pillow estável > 13.0.0 e passa (com aviso) se o PyPI cair.
"""

import importlib.util
import urllib.error
from pathlib import Path

import pytest

SCRIPT = (
    Path(__file__).resolve().parents[2] / "ci" / "scripts" / "check-pillow-cve.py"
)


@pytest.fixture(scope="module")
def check():
    spec = importlib.util.spec_from_file_location("check_pillow_cve", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def payload(*versions, yanked=()):
    return {
        "info": {"version": versions[-1] if versions else "13.0.0"},
        "releases": {
            version: [{"yanked": version in yanked}] for version in versions
        },
    }


def test_parse_stable_version(check):
    assert check.parse_stable_version("13.0.0") == (13, 0, 0)
    assert check.parse_stable_version("13.1") == (13, 1, 0)
    assert check.parse_stable_version("13.1.0rc1") is None
    assert check.parse_stable_version("13.0.1.dev0") is None
    assert check.parse_stable_version("abc") is None


def test_latest_ignores_prerelease_and_yanked(check):
    data = payload("12.9.0", "13.0.0", "13.1.0rc1", "13.0.1", yanked={"13.0.1"})
    assert check.latest_stable_version(data) == (13, 0, 0)


def test_main_passes_when_pinned_is_latest(check, monkeypatch, capsys):
    monkeypatch.setattr(
        check, "fetch_pypi_payload", lambda url: payload("12.9.0", "13.0.0")
    )
    assert check.main([]) == 0
    assert "segue necessária" in capsys.readouterr().out


def test_main_fails_when_fixed_version_exists(check, monkeypatch, capsys):
    monkeypatch.setattr(
        check, "fetch_pypi_payload", lambda url: payload("13.0.0", "13.0.1")
    )
    assert check.main([]) == 1
    err = capsys.readouterr().err
    assert "13.0.1" in err
    assert "--ignore-vuln CVE-2026-137940" in err


def test_main_network_failure_does_not_break_ci(check, monkeypatch, capsys):
    def boom(url):
        raise urllib.error.URLError("sem rede")

    monkeypatch.setattr(check, "fetch_pypi_payload", boom)
    assert check.main([]) == 0
    assert "Aviso" in capsys.readouterr().out


def test_main_unparseable_payload_does_not_break_ci(check, monkeypatch):
    monkeypatch.setattr(check, "fetch_pypi_payload", lambda url: {})
    assert check.main([]) == 0
