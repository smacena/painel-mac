#!/usr/bin/env python3
"""Confere que agent/requirements.txt == dependências do pyproject.toml.

As duas listas existem porque o install.sh/build do app instalam pelo
requirements.txt e o pacote declara as mesmas dependências no
pyproject.toml. Sem esta checagem elas divergem em silêncio (rodada 3
da auditoria). Só biblioteca padrão; exige Python 3.11+ (tomllib).

Uso: python3 agent/scripts/check-deps-drift.py [pasta-do-agente]
Saída 0 se iguais; 1 listando o que só existe de um lado.
"""

import re
import sys
import tomllib
from pathlib import Path


def normalize(requirement: str) -> str:
    """Forma canônica comparável: sem espaços, nome/extras em minúsculas
    com -/_/. equivalentes (PEP 503), marcador de ambiente normalizado."""
    requirement = requirement.strip()
    main, _, marker = requirement.partition(";")
    main = re.sub(r"\s+", "", main)
    match = re.match(r"^([A-Za-z0-9._-]+)(\[[^\]]*\])?(.*)$", main)
    if match:
        name = re.sub(r"[-_.]+", "-", match.group(1)).lower()
        extras = (match.group(2) or "").lower()
        main = name + extras + match.group(3)
    marker = re.sub(r"\s+", "", marker).replace('"', "'")
    return main + (";" + marker if marker else "")


def from_requirements(path: Path) -> set[str]:
    deps = set()
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.split("#", 1)[0].strip()
        if line and not line.startswith("-"):
            deps.add(normalize(line))
    return deps


def from_pyproject(path: Path) -> set[str]:
    data = tomllib.loads(path.read_text(encoding="utf-8"))
    return {normalize(dep) for dep in data["project"]["dependencies"]}


def main() -> int:
    agent_dir = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parent.parent
    requirements = from_requirements(agent_dir / "requirements.txt")
    pyproject = from_pyproject(agent_dir / "pyproject.toml")
    only_req = sorted(requirements - pyproject)
    only_proj = sorted(pyproject - requirements)
    if not only_req and not only_proj:
        print(f"Dependências consistentes: {len(requirements)} itens iguais "
              "em requirements.txt e pyproject.toml.")
        return 0
    print("Divergência de dependências entre requirements.txt e pyproject.toml:",
          file=sys.stderr)
    for dep in only_req:
        print(f"  só no requirements.txt: {dep}", file=sys.stderr)
    for dep in only_proj:
        print(f"  só no pyproject.toml:   {dep}", file=sys.stderr)
    print("Atualize os dois arquivos juntos (mesma versão e marcador).",
          file=sys.stderr)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
