#!/usr/bin/env bash
# Roda com cwd=agent/. Sintaxe do painel web, dos scripts shell e dos contratos JSON.
# GitHub roda run: com bash -e; preserva a mesma semântica de falha.
set -e
node --check painelmac/web/app.js
for script in scripts/*.sh ../macos-app/*.sh ../ci/scripts/*.sh; do
  bash -n "$script"
done
python -c "import glob, json; [json.load(open(f)) for f in glob.glob('../contracts/*.json')]"
