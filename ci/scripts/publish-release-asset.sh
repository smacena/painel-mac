#!/usr/bin/env bash
# Publica UM asset na release do canal (latest móvel na main, v* imutável; v1.0.0 intocada). Env: GH_TOKEN, TAG, ASSET_PATH, ASSET_NAME, ASSET_DESC, OTHER_NAME, OTHER_JOB. Notas afirmam só este asset; quem afirma APK+DMG é o finalizador release-notes. Marcador de commit nas notas identifica a execução dona da release.
set -euo pipefail
if [ "$TAG" = "latest" ]; then
  TITLE="Painel Mac latest — main (pré-release móvel)"
  CHANNEL="Canal latest: pré-release móvel da main, recriada a cada publicação. Para versão estável, use uma release vX.Y.Z."
else
  TITLE="Painel Mac $TAG"
  CHANNEL="Release estável $TAG (imutável: arquivos nunca são substituídos)."
fi
NOTES="Painel Mac — $ASSET_NAME $ASSET_DESC publicado em $(date -u '+%Y-%m-%d %H:%M UTC') a partir do commit $GITHUB_SHA. Publicação em andamento ou parcial: o $OTHER_NAME ainda não foi confirmado neste commit até o job $OTHER_JOB e o finalizador terminarem. $CHANNEL
<!-- painel-mac-commit: $GITHUB_SHA -->"
if RELEASE_JSON="$(gh release view "$TAG" --repo "$GITHUB_REPOSITORY" --json body,assets 2>/dev/null)"; then
  MARKER="$(printf '%s' "$RELEASE_JSON" | jq -r '.body // ""' \
    | sed -n 's/.*painel-mac-commit: \([0-9a-f]\{40\}\).*/\1/p' | head -1)"
  ASSETS="$(printf '%s' "$RELEASE_JSON" | jq -r '.assets[].name')"
  if [ "$MARKER" = "$GITHUB_SHA" ]; then
    # Release criada nesta execução pelo outro job: só
    # acrescenta o arquivo que falta, nunca substitui.
    if printf '%s\n' "$ASSETS" | grep -qx "$ASSET_NAME"; then
      echo "$ASSET_NAME já está na release $TAG deste commit; não substituo." >&2
      echo "Em rerun, rode só os jobs que falharam." >&2
      exit 1
    fi
    gh release upload "$TAG" "$ASSET_PATH" --repo "$GITHUB_REPOSITORY"
    gh release edit "$TAG" --repo "$GITHUB_REPOSITORY" \
      --title "$TITLE" --notes "$NOTES"
    exit 0
  fi
  if [ "$TAG" != "latest" ]; then
    echo "A release $TAG já existe (commit ${MARKER:-desconhecido}) e é imutável." >&2
    echo "Nunca substituo arquivos de uma vX.Y.Z; crie uma tag nova." >&2
    exit 1
  fi
  # latest de outro commit: se ele é mais novo que este,
  # esta execução está velha e não sobrescreve.
  if [ -n "$MARKER" ]; then
    STATUS="$(gh api "repos/$GITHUB_REPOSITORY/compare/$GITHUB_SHA...$MARKER" \
      --jq .status 2>/dev/null || echo unknown)"
    if [ "$STATUS" = "ahead" ]; then
      echo "::warning::latest já está num commit mais novo ($MARKER); publicação velha ignorada."
      exit 0
    fi
  fi
  # Recriar do zero: nenhum arquivo do commit anterior
  # sobrevive misturado com os deste commit.
  gh release delete latest --repo "$GITHUB_REPOSITORY" --cleanup-tag --yes
elif [ "$TAG" = "latest" ]; then
  # Tag latest órfã (sem release) apontando para outro
  # commit atrapalharia o create --target: remove antes.
  # gh imprime o JSON de erro no stdout mesmo com --jq: só aceita
  # SHA de 40 hex, senão trata como tag inexistente.
  TAG_SHA="$(gh api "repos/$GITHUB_REPOSITORY/git/ref/tags/latest" \
    --jq .object.sha 2>/dev/null || true)"
  case "$TAG_SHA" in *[!0-9a-f]*|'') TAG_SHA="" ;; esac
  [ "${#TAG_SHA}" -eq 40 ] || TAG_SHA=""
  if [ -n "$TAG_SHA" ] && [ "$TAG_SHA" != "$GITHUB_SHA" ]; then
    gh api -X DELETE "repos/$GITHUB_REPOSITORY/git/refs/tags/latest" >/dev/null
  fi
fi
if [ "$TAG" = "latest" ]; then
  # --target com SHA completo já devolveu 422 "Reference does not
  # exist" no CI; nesse caso cria a tag via API apontando para o
  # commit e só então a release sobre a tag existente. Os jobs
  # android e macos-app publicam em paralelo, então uma falha de
  # create também pode ser corrida: o outro job criou a release
  # deste commit entre o view inicial e o create. Nesse caso só
  # acrescenta o asset que falta, sem substituir nada.
  CREATED=0
  for _ in 1 2 3; do
    if gh release create latest "$ASSET_PATH" --repo "$GITHUB_REPOSITORY" \
        --target "$GITHUB_SHA" --prerelease \
        --title "$TITLE" --notes "$NOTES"; then
      CREATED=1
      break
    fi
    if RELEASE_JSON="$(gh release view latest --repo "$GITHUB_REPOSITORY" \
        --json body,assets 2>/dev/null)"; then
      MARKER="$(printf '%s' "$RELEASE_JSON" | jq -r '.body // ""' \
        | sed -n 's/.*painel-mac-commit: \([0-9a-f]\{40\}\).*/\1/p' | head -1)"
      if [ "$MARKER" = "$GITHUB_SHA" ]; then
        if printf '%s' "$RELEASE_JSON" | jq -r '.assets[].name' \
            | grep -qx "$ASSET_NAME"; then
          echo "$ASSET_NAME já está na release latest deste commit; não substituo." >&2
          echo "Em rerun, rode só os jobs que falharam." >&2
          exit 1
        fi
        gh release upload latest "$ASSET_PATH" --repo "$GITHUB_REPOSITORY"
        CREATED=1
        break
      fi
      echo "Release latest existe para outro commit (${MARKER:-desconhecido}); não sobrescrevo." >&2
      exit 1
    fi
    # Sem release ainda: garante a tag e tenta criar sobre ela.
    gh api -X POST "repos/$GITHUB_REPOSITORY/git/refs" \
      -f ref="refs/tags/latest" -f sha="$GITHUB_SHA" || echo "criação da tag latest falhou (acima)" >&2
    if gh release create latest "$ASSET_PATH" --repo "$GITHUB_REPOSITORY" \
        --prerelease --title "$TITLE" --notes "$NOTES"; then
      CREATED=1
      break
    fi
    sleep 5
  done
  if [ "$CREATED" != "1" ]; then
    echo "Não consegui criar a release latest após 3 tentativas." >&2
    exit 1
  fi
else
  gh release create "$TAG" "$ASSET_PATH" --repo "$GITHUB_REPOSITORY" \
    --verify-tag --title "$TITLE" --notes "$NOTES"
fi
