#!/usr/bin/env bash
# N5: toda action externa nos workflows fixada pelo SHA completo
# (40 hex) do commit, com a versão em comentário, ex.:
#   uses: actions/checkout@11d5960a326750d5838078e36cf38b85af677262 # v4
# Tag móvel (@v4) pode ser reapontada para outro commit sem mudar
# nada neste repositório; SHA, não. Quem propõe a atualização do
# SHA é o Dependabot (package-ecosystem: github-actions em
# .github/dependabot.yml), que mantém o comentário da versão.
# uses: local (./... ou ../...) não tem o que fixar e é ignorado.
#
# Sem argumento confere .github/workflows/ deste repositório,
# resolvido a partir da localização do script (roda de qualquer
# cwd: o job agent chama de agent/, com ../ci/scripts/...).
# Com um argumento, confere os *.yml/*.yaml daquele diretório
# (usado no teste manual com um workflow de exemplo em /tmp).
set -euo pipefail

if [ "$#" -gt 1 ]; then
  echo "Uso: $0 [diretório-de-workflows]" >&2
  exit 2
fi

if [ "$#" -eq 1 ]; then
  WORKFLOWS_DIR="$1"
else
  SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  WORKFLOWS_DIR="$SCRIPT_DIR/../../.github/workflows"
fi

if [ ! -d "$WORKFLOWS_DIR" ]; then
  echo "Diretório de workflows não encontrado: $WORKFLOWS_DIR" >&2
  exit 1
fi

shopt -s nullglob
FILES=("$WORKFLOWS_DIR"/*.yml "$WORKFLOWS_DIR"/*.yaml)
if [ "${#FILES[@]}" -eq 0 ]; then
  echo "Nenhum workflow *.yml/*.yaml em $WORKFLOWS_DIR; nada conferido." >&2
  exit 1
fi

checked=0
failures=0
for file in "${FILES[@]}"; do
  # Só linhas de uses: de verdade (início da linha, com ou sem o
  # "- " do passo); menção em comentário não conta.
  while IFS= read -r match; do
    line_no="${match%%:*}"
    content="${match#*:}"
    if [[ "$content" =~ ^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]*([^[:space:]#]+) ]]; then
      value="${BASH_REMATCH[2]}"
      # Aspas em volta do valor, se houver.
      value="${value#[\"\']}"
      value="${value%[\"\']}"
    else
      continue
    fi
    case "$value" in
      ./*|../*) continue ;; # action/workflow local: nada a fixar
    esac
    checked=$((checked + 1))
    if [[ ! "$value" =~ ^[^@[:space:]]+@[0-9a-f]{40}$ ]]; then
      echo "$file:$line_no: uses: não fixado por SHA de 40 hex: $value" >&2
      failures=$((failures + 1))
    fi
  done < <(grep -nE '^[[:space:]]*(-[[:space:]]+)?uses:[[:space:]]*[^[:space:]#]' "$file" || true)
done

if [ "$failures" -ne 0 ]; then
  echo "Fixe cada uses: externo pelo SHA completo do commit da tag," >&2
  echo "com a versão em comentário (ex.: uses: actions/checkout@<sha> # v4)." >&2
  exit 1
fi

echo "OK: $checked uses: externo(s) fixado(s) por SHA de 40 hex em ${#FILES[@]} workflow(s)."
