#!/usr/bin/env bash
# Roda com cwd=agent/. Versões declaradas têm que concordar entre si — e com a tag v*, quando houver.
set -euo pipefail
PYPROJECT_VERSION="$(grep -E '^version = ' pyproject.toml | head -1 | grep -oE '[0-9]+\.[0-9]+\.[0-9]+')"
INIT_VERSION="$(grep -E '^__version__' painelmac/__init__.py | grep -oE '[0-9]+\.[0-9]+\.[0-9]+')"
ANDROID_VERSION="$(grep -E 'versionName' ../android/app/build.gradle.kts | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1)"
echo "pyproject=$PYPROJECT_VERSION __version__=$INIT_VERSION android=$ANDROID_VERSION"
if [ "$PYPROJECT_VERSION" != "$INIT_VERSION" ] || [ "$PYPROJECT_VERSION" != "$ANDROID_VERSION" ]; then
  echo "Versões divergentes: atualize pyproject.toml, painelmac/__init__.py e android/app/build.gradle.kts juntos." >&2
  exit 1
fi
if [ "${GITHUB_REF_TYPE:-}" = "tag" ]; then
  TAG_VERSION="${GITHUB_REF_NAME#v}"
  if [ "$TAG_VERSION" != "$PYPROJECT_VERSION" ]; then
    echo "Tag $GITHUB_REF_NAME não bate com a versão declarada $PYPROJECT_VERSION." >&2
    echo "Atualize as versões declaradas antes de criar a tag." >&2
    exit 1
  fi
fi
