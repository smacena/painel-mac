#!/bin/bash
# Varre todos os Mach-O de um bundle/pasta e falha se algum exigir
# macOS mais novo que o mínimo declarado (padrão 13.0). O Info.plist
# promete LSMinimumSystemVersion 13.0, mas um binário embutido
# (PyInstaller, .dylib de dependência) compilado para macOS 14+
# quebraria no macOS 13 sem aviso — isto prova no CI (rodada 3).
#
# Uso: ./macos-app/check-minos.sh <caminho> [versão-máxima, ex.: 13.0]
# Requer otool (Xcode). Compatível com o bash 3.2 do macOS.
set -euo pipefail

TARGET="${1:?Uso: check-minos.sh <caminho> [versão-máxima]}"
MAX_VERSION="${2:-13.0}"

command -v otool >/dev/null 2>&1 || {
  echo "otool não encontrado (instale o Xcode); checagem de minos impossível." >&2
  exit 1
}
[ -e "$TARGET" ] || { echo "Caminho não existe: $TARGET" >&2; exit 1; }

# Compara versões "13.0" <= "13.0" por componentes numéricos.
version_le() {
  # $1 <= $2 ?
  local a_major a_minor b_major b_minor
  a_major="${1%%.*}"; a_minor="${1#*.}"; [ "$a_minor" = "$1" ] && a_minor=0
  b_major="${2%%.*}"; b_minor="${2#*.}"; [ "$b_minor" = "$2" ] && b_minor=0
  a_minor="${a_minor%%.*}"; b_minor="${b_minor%%.*}"
  if [ "$a_major" -ne "$b_major" ]; then [ "$a_major" -lt "$b_major" ]; return; fi
  [ "$a_minor" -le "$b_minor" ]
}

checked=0
failed=0
while IFS= read -r -d '' file; do
  file -b "$file" | grep -q "Mach-O" || continue
  checked=$((checked + 1))
  # LC_BUILD_VERSION traz "minos 13.0"; binários antigos trazem
  # LC_VERSION_MIN_MACOSX com "version 10.9". Fat binary repete por
  # arquitetura: confere todas as ocorrências.
  versions="$(otool -l "$file" 2>/dev/null \
    | awk '/LC_BUILD_VERSION|LC_VERSION_MIN_MACOSX/ {flag=1; next}
           flag && ($1 == "minos" || $1 == "version") {print $2; flag=0}')"
  if [ -z "$versions" ]; then
    echo "AVISO: sem minos legível em $file" >&2
    continue
  fi
  for version in $versions; do
    if ! version_le "$version" "$MAX_VERSION"; then
      echo "ERRO: $file exige macOS $version (> $MAX_VERSION)" >&2
      failed=1
    fi
  done
done < <(find "$TARGET" -type f -print0)

echo "Mach-O conferidos: $checked (mínimo permitido: macOS $MAX_VERSION)"
if [ "$checked" -eq 0 ]; then
  echo "Nenhum Mach-O encontrado em $TARGET; algo está errado." >&2
  exit 1
fi
[ "$failed" -eq 0 ] || exit 1
echo "Todos os binários rodam em macOS $MAX_VERSION+."
