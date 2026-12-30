#!/usr/bin/env bash
# Roda com cwd=android/. play-services em qualquer classpath quebra o Fire OS.
# GitHub roda run: com bash -e; preserva a mesma semântica de falha.
set -e
for config in debugRuntimeClasspath releaseRuntimeClasspath; do
  ./gradlew :app:dependencies --configuration "$config" > "/tmp/deps-$config.txt"
  if grep -i "play-services" "/tmp/deps-$config.txt"; then
    echo "Dependência play-services encontrada em $config (proibido no Fire OS)"
    exit 1
  fi
done
