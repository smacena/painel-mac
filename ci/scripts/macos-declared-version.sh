#!/usr/bin/env bash
# Roda na raiz. Versão do build vem do pyproject (conferida no job agent), nunca do padrão do build-app.sh.
# GitHub roda run: com bash -e; preserva a mesma semântica de falha.
set -e
VERSION="$(grep -E '^version = ' agent/pyproject.toml | head -1 | grep -oE '[0-9]+\.[0-9]+\.[0-9]+')"
test -n "$VERSION"
echo "PAINELMAC_VERSION=$VERSION" >> "$GITHUB_ENV"
echo "Versão do build: $VERSION"
