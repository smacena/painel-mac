#!/usr/bin/env bash
# Roda com cwd=android/. O wrapper versionado é o caminho normal; gerar aqui é só rede de segurança.
# GitHub roda run: com bash -e; preserva a mesma semântica de falha.
set -e
if [ ! -f gradlew ] || [ ! -f gradle/wrapper/gradle-wrapper.jar ]; then
  gradle wrapper --gradle-version 8.13 --distribution-type bin
fi
chmod +x gradlew
