#!/usr/bin/env python3
"""Prazo da exceção do CVE-2026-137940 (Pillow) no pip-audit (R7-8).

O ``--ignore-vuln CVE-2026-137940`` do CI vale enquanto não houver
Pillow corrigido: hoje o pin é 13.0.0, a versão mais nova publicada.
Este passo consulta o PyPI e FALHA (exit 1) quando existir Pillow
estável maior que 13.0.0, obrigando a atualizar o pin e remover a
exceção — em vez de a exceção valer para sempre em silêncio.

Falha de rede/PyPI NÃO quebra o CI (exit 0 com aviso): infraestrutura
fora do ar não pode reprovar um push; a próxima execução reverifica.
Só biblioteca padrão, para rodar em qualquer job com Python.
"""

from __future__ import annotations

import json
import re
import sys
import urllib.error
import urllib.request
from typing import Any

PYPI_URL = "https://pypi.org/pypi/Pillow/json"
PINNED_VERSION = (13, 0, 0)
CVE = "CVE-2026-137940"
TIMEOUT_SECONDS = 15

_STABLE_VERSION_RE = re.compile(r"^(\d+)\.(\d+)(?:\.(\d+))?$")


def parse_stable_version(raw: str) -> tuple[int, int, int] | None:
    """``(maior, menor, correção)`` de versão estável; None p/ pré-release."""
    match = _STABLE_VERSION_RE.match(raw.strip())
    if match is None:
        return None
    return (
        int(match.group(1)),
        int(match.group(2)),
        int(match.group(3) or 0),
    )


def latest_stable_version(payload: dict[str, Any]) -> tuple[int, int, int] | None:
    """Maior versão estável não retirada (yanked) no JSON do PyPI."""
    releases = payload.get("releases")
    candidates: list[tuple[int, int, int]] = []
    if isinstance(releases, dict):
        for raw, files in releases.items():
            version = parse_stable_version(str(raw))
            if version is None:
                continue
            # Versão só com arquivos yanked não é instalável: ignora.
            if isinstance(files, list) and files and all(
                isinstance(item, dict) and item.get("yanked") for item in files
            ):
                continue
            candidates.append(version)
    if candidates:
        return max(candidates)
    info = payload.get("info")
    if isinstance(info, dict) and isinstance(info.get("version"), str):
        return parse_stable_version(info["version"])
    return None


def fetch_pypi_payload(url: str = PYPI_URL) -> dict[str, Any]:
    request = urllib.request.Request(
        url, headers={"User-Agent": "painel-mac-ci/check-pillow-cve"}
    )
    with urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS) as response:
        payload = json.loads(response.read().decode("utf-8"))
    if not isinstance(payload, dict):
        raise ValueError("resposta do PyPI não é um objeto JSON")
    return payload


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    url = args[0] if args else PYPI_URL
    pinned = ".".join(str(part) for part in PINNED_VERSION)
    try:
        payload = fetch_pypi_payload(url)
        latest = latest_stable_version(payload)
    except (OSError, ValueError, urllib.error.URLError) as exc:
        # Rede/PyPI fora do ar: avisa e passa (não quebra por infra).
        print(
            f"Aviso: não foi possível consultar o PyPI ({exc}); "
            f"verificação do {CVE} adiada para a próxima execução."
        )
        return 0
    if latest is None:
        print(
            "Aviso: PyPI não informou versão estável do Pillow; "
            f"verificação do {CVE} adiada para a próxima execução."
        )
        return 0
    latest_label = ".".join(str(part) for part in latest)
    if latest > PINNED_VERSION:
        print(
            f"Pillow {latest_label} já existe no PyPI (pin atual: {pinned}).",
            file=sys.stderr,
        )
        print(
            f"Atualize o pin do Pillow e REMOVA '--ignore-vuln {CVE}' "
            "dos dois pip-audit em .github/workflows/ci.yml "
            "(jobs agent e macos), conferindo se a versão nova "
            "corrige o CVE.",
            file=sys.stderr,
        )
        return 1
    print(
        f"Pillow {latest_label} é a versão estável mais nova no PyPI; "
        f"exceção do {CVE} segue necessária."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
