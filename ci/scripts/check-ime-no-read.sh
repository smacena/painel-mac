#!/usr/bin/env bash
# Roda com cwd=android/. O teclado só cola: nenhuma leitura do InputConnection no IME, nem em comentário.
# GitHub roda run: com bash -e; preserva a mesma semântica de falha.
set -e
if grep -RInE --include='*.kt' --include='*.java' \
    'getTextBeforeCursor|getTextAfterCursor|getExtractedText|getSelectedText' \
    app/src/main/java/br/dev/painelmac/ime; then
  echo "Leitura de texto do campo encontrada no IME (proibido: o teclado só cola)." >&2
  exit 1
fi
