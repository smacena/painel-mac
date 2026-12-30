#!/bin/bash
# Instalador do agente do Painel Mac (seção 6.9 da especificação).
# Cria o venv, instala as dependências, registra o serviço no launchd,
# cria o atalho ~/.local/bin/painelmac e mostra o código de pareamento.
# Compatível com o bash 3.2 do macOS (nada de arrays associativos etc.).
set -euo pipefail

AGENT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
echo "Pasta do agente: $AGENT_DIR"

# ---------------------------------------------------------------------------
# 0a. Arquitetura e app da barra de menus. O Painel Mac é para Apple
#     Silicon (o DMG é arm64); num Mac Intel este instalador até
#     tentaria, mas as rodas/dependências não são o caminho testado —
#     aborta com mensagem clara (override consciente no ambiente).
#     E se o PainelMac.app estiver aberto, ele pode estar servindo o
#     agente embutido ou acompanhando o externo: instalar por baixo
#     dele faria o health-check responder pelo app mesmo com o serviço
#     do launchd em crash-loop, declarando sucesso falso. Aborta e
#     pede para sair do app antes (override consciente idem).
# ---------------------------------------------------------------------------
if [ "$(uname -m)" != "arm64" ] && [ "${PAINELMAC_ALLOW_NON_ARM64:-}" != 1 ]; then
    echo "Este instalador é para Mac com Apple Silicon (arm64); esta máquina é $(uname -m)." >&2
    echo "Se for de propósito, rode com PAINELMAC_ALLOW_NON_ARM64=1." >&2
    exit 1
fi
if pgrep -f "PainelMac.app/Contents/MacOS/PainelMac" >/dev/null 2>&1 \
        && [ "${PAINELMAC_INSTALL_WITH_APP:-}" != 1 ]; then
    echo "O aplicativo PainelMac (barra de menus) está aberto." >&2
    echo "Saia dele antes de instalar (menu do Painel Mac → Sair do Painel Mac):" >&2
    echo "com o app aberto, quem responde ao health-check pode ser o agente" >&2
    echo "embutido dele, e este instalador declararia sucesso mesmo se o" >&2
    echo "serviço do launchd estivesse caindo em loop." >&2
    echo "Depois de instalar, reabra o app: ele acompanha o agente externo." >&2
    echo "Se for de propósito, rode com PAINELMAC_INSTALL_WITH_APP=1." >&2
    exit 1
fi

# ---------------------------------------------------------------------------
# 0. PAINELMAC_HOME / PAINELMAC_PORT, se definidos, valem para o serviço
#    inteiro: são gravados no plist (senão o launchd subiria o agente com
#    outra pasta/porta e o health-check conferiria o lugar errado).
#    Porta inválida é erro claro aqui, não um serviço que não sobe.
# ---------------------------------------------------------------------------
if [ -n "${PAINELMAC_PORT:-}" ]; then
    case "$PAINELMAC_PORT" in
        *[!0-9]*)
            echo "PAINELMAC_PORT inválida: '$PAINELMAC_PORT' (use um número de 1 a 65535)." >&2
            exit 1
            ;;
    esac
    if [ "$PAINELMAC_PORT" -lt 1 ] || [ "$PAINELMAC_PORT" -gt 65535 ]; then
        echo "PAINELMAC_PORT fora da faixa: $PAINELMAC_PORT (use de 1 a 65535)." >&2
        exit 1
    fi
    echo "Porta definida por PAINELMAC_PORT: $PAINELMAC_PORT (vai para o plist)."
fi
if [ -n "${PAINELMAC_HOME:-}" ]; then
    case "$PAINELMAC_HOME" in
        "~") PAINELMAC_HOME="$HOME" ;;
        "~/"*) PAINELMAC_HOME="$HOME/${PAINELMAC_HOME#~/}" ;;
    esac
    echo "Pasta de configuração definida por PAINELMAC_HOME: $PAINELMAC_HOME (vai para o plist)."
    export PAINELMAC_HOME
fi

# ---------------------------------------------------------------------------
# 1. Escolher o Python, nesta ordem: $PAINELMAC_PYTHON, Homebrew 3.13,
#    python.org 3.13, o python3 do PATH. Recusa sempre /usr/bin/python3
#    (3.9, do Xcode) e o Python 3.14 (recente demais para as rodas de
#    pyobjc/psutil). Aceita somente versões >= 3.11 e < 3.14.
# ---------------------------------------------------------------------------
python_ok() {
    # $1 = caminho do interpretador; devolve 0 se a versão servir.
    local candidate="$1"
    [ -n "$candidate" ] && [ -x "$candidate" ] || return 1
    [ "$candidate" = "/usr/bin/python3" ] && return 1
    "$candidate" -c 'import sys; raise SystemExit(0 if (3, 11) <= sys.version_info < (3, 14) else 1)' 2>/dev/null
}

PYTHON=""
for candidate in \
    "${PAINELMAC_PYTHON:-}" \
    "/opt/homebrew/bin/python3.13" \
    "/Library/Frameworks/Python.framework/Versions/3.13/bin/python3.13" \
    "$(command -v python3 || true)"; do
    if python_ok "$candidate"; then
        PYTHON="$candidate"
        break
    fi
done

if [ -z "$PYTHON" ]; then
    echo "Nenhum Python entre 3.11 e 3.13 foi encontrado." >&2
    echo "Confira o que existe na máquina antes de instalar qualquer coisa:" >&2
    echo "  which -a python3" >&2
    which -a python3 || true
    echo "  brew list --versions | grep python" >&2
    brew list --versions 2>/dev/null | grep python || true
    echo "Se realmente não houver, instale com: brew install python@3.13" >&2
    echo "(nunca use o /usr/bin/python3, que é o 3.9 do Xcode, nem o 3.14)." >&2
    exit 1
fi
echo "Python escolhido: $PYTHON ($("$PYTHON" --version 2>&1))"

# ---------------------------------------------------------------------------
# 2. Venv em agent/.venv: reaproveita só se o Python dele ainda servir
#    (versão na faixa e pip funcionando). Venv quebrado ou de versão fora
#    da faixa é guardado como .venv.bak-<data> e recriado — nunca apagado
#    sem deixar rastro.
# ---------------------------------------------------------------------------
VENV="$AGENT_DIR/.venv"
if [ -e "$VENV" ]; then
    if python_ok "$VENV/bin/python" && "$VENV/bin/python" -m pip --version >/dev/null 2>&1; then
        echo "Venv existente válido ($("$VENV/bin/python" --version 2>&1)); reaproveitando."
    else
        BACKUP="$VENV.bak-$(date +%Y%m%d-%H%M%S)"
        echo "Venv existente inválido ou de versão fora da faixa; guardando em:"
        echo "  $BACKUP"
        mv "$VENV" "$BACKUP"
    fi
fi
if [ ! -x "$VENV/bin/python" ]; then
    echo "Criando o ambiente virtual em $VENV ..."
    "$PYTHON" -m venv "$VENV"
fi
echo "Instalando dependências (requirements.txt) ..."
# pip com versão fixa (N6): "--upgrade pip" sem versão instala o que
# houver no dia. 26.3.1 é a estável de 2026-12-10 (Python 3.10-3.15,
# cobre a faixa 3.11-3.13 daqui). Ao subir, confira a nova no PyPI e
# atualize aqui e no macos-app/build-app.sh (PIP_VERSION).
PIP_VERSION="26.3.1"
"$VENV/bin/python" -m pip install --upgrade "pip==$PIP_VERSION"
"$VENV/bin/python" -m pip install -r "$AGENT_DIR/requirements.txt"
# Instala o próprio pacote para o comando 'painelmac' existir no venv.
# Sem -e (editável) e com --no-deps: as dependências já vieram fixadas
# do requirements.txt, e o pacote instalado é uma cópia reproduzível —
# não um link para a pasta de trabalho. Para atualizar o agente, rode
# este instalador de novo (o serviço roda com WorkingDirectory na pasta
# do agente, então o código local continua sendo o que executa).
"$VENV/bin/python" -m pip install --no-deps "$AGENT_DIR"

# ---------------------------------------------------------------------------
# 3. Gerar o plist com plistlib (sem sed: caminho com &, | ou acento não
#    quebra o XML) e copiar para ~/Library/LaunchAgents.
#    PAINELMAC_NO_CONSOLE_LOG=1: o agente já grava o log rotativo em
#    agent.log; sem isso o launchd duplicaria tudo em agent.out.log.
#    ThrottleInterval: se o agente cair em loop, o launchd espera 10 s
#    entre reinícios em vez de martelar a máquina.
# ---------------------------------------------------------------------------
LOG_DIR="$HOME/Library/Logs/painel-mac"
mkdir -p "$LOG_DIR" "$HOME/Library/LaunchAgents"
PLIST="$HOME/Library/LaunchAgents/com.painelmac.agent.plist"
AGENT_DIR="$AGENT_DIR" LOG_DIR="$LOG_DIR" PLIST="$PLIST" \
    PAINELMAC_HOME="${PAINELMAC_HOME:-}" PAINELMAC_PORT="${PAINELMAC_PORT:-}" \
    "$PYTHON" - <<'PYEOF'
import os
import plistlib

agent_dir = os.environ["AGENT_DIR"]
log_dir = os.environ["LOG_DIR"]
environment = {"PAINELMAC_NO_CONSOLE_LOG": "1"}
# HOME/PORT definidos na instalação precisam valer também no launchd,
# senão o serviço sobe com outra pasta/porta que a conferida aqui.
if os.environ.get("PAINELMAC_HOME"):
    environment["PAINELMAC_HOME"] = os.environ["PAINELMAC_HOME"]
if os.environ.get("PAINELMAC_PORT"):
    environment["PAINELMAC_PORT"] = os.environ["PAINELMAC_PORT"]
plist = {
    "Label": "com.painelmac.agent",
    "ProgramArguments": [
        os.path.join(agent_dir, ".venv", "bin", "python"),
        "-m",
        "painelmac",
        "run",
    ],
    "WorkingDirectory": agent_dir,
    "RunAtLoad": True,
    "KeepAlive": True,
    "ThrottleInterval": 10,
    "EnvironmentVariables": environment,
    "StandardOutPath": os.path.join(log_dir, "agent.out.log"),
    "StandardErrorPath": os.path.join(log_dir, "agent.err.log"),
}
with open(os.environ["PLIST"], "wb") as handle:
    plistlib.dump(plist, handle)
PYEOF
echo "Serviço registrado em: $PLIST"
echo "Logs: $LOG_DIR/agent.log (principal, com rotação);"
echo "      agent.out.log/agent.err.log só para erros antes do log abrir."

# ---------------------------------------------------------------------------
# 4. Carregar no launchd: bootout descarrega a versão anterior, esperamos
#    ela sumir de verdade e o bootstrap registra de novo (com novas
#    tentativas: logo após o bootout ele pode responder "Input/output
#    error" enquanto o serviço antigo ainda está saindo).
# ---------------------------------------------------------------------------
DOMAIN="gui/$(id -u)"
LABEL="com.painelmac.agent"
launchctl bootout "$DOMAIN/$LABEL" 2>/dev/null || true
attempt=0
while launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1 && [ "$attempt" -lt 25 ]; do
    sleep 0.2
    attempt=$((attempt + 1))
done
# Se o serviço foi desativado um dia (launchctl disable), o bootstrap
# registra mas ele não sobe: enable limpa esse estado antes.
launchctl enable "$DOMAIN/$LABEL" 2>/dev/null || true
attempt=0
until launchctl bootstrap "$DOMAIN" "$PLIST" 2>/dev/null; do
    attempt=$((attempt + 1))
    if [ "$attempt" -ge 10 ]; then
        echo "Não foi possível carregar o serviço no launchd." >&2
        echo "Tente manualmente: launchctl bootstrap $DOMAIN \"$PLIST\"" >&2
        exit 1
    fi
    sleep 1
done
launchctl print "$DOMAIN/$LABEL" >/dev/null
echo "Serviço carregado (sobe sozinho a cada login)."

# ---------------------------------------------------------------------------
# 5. Atalho ~/.local/bin/painelmac. Só sobrescreve se já for o nosso
#    atalho; arquivo ou link de outra origem é preservado com aviso.
# ---------------------------------------------------------------------------
echo "Seu PATH atual: $PATH"
mkdir -p "$HOME/.local/bin"
SHORTCUT="$HOME/.local/bin/painelmac"
TARGET="$VENV/bin/painelmac"
# Resolve um caminho (ou o destino de um symlink, inclusive relativo)
# para a forma absoluta canônica da pasta + nome, para reconhecer o
# nosso atalho mesmo se ele foi criado com caminho relativo.
canonical() {
    local path="$1" dir
    dir="$(cd "$(dirname "$path")" 2>/dev/null && pwd -P)" || {
        echo "$path"
        return
    }
    echo "$dir/$(basename "$path")"
}
shortcut_target() {
    local link_target
    link_target="$(readlink "$SHORTCUT")"
    case "$link_target" in
        /*) canonical "$link_target" ;;
        *) canonical "$(dirname "$SHORTCUT")/$link_target" ;;
    esac
}
if [ -L "$SHORTCUT" ] && [ "$(shortcut_target)" = "$(canonical "$TARGET")" ]; then
    echo "Atalho já existia e aponta para cá: $SHORTCUT"
elif [ -e "$SHORTCUT" ] || [ -L "$SHORTCUT" ]; then
    echo "Aviso: $SHORTCUT já existe e NÃO aponta para este agente."
    echo "Ele foi mantido como está. Para usar o atalho, remova-o e rode"
    echo "este instalador de novo; por enquanto use: $TARGET"
else
    ln -s "$TARGET" "$SHORTCUT"
    echo "Atalho criado: $SHORTCUT"
fi
case ":$PATH:" in
    *":$HOME/.local/bin:"*)
        echo "~/.local/bin já está no PATH."
        ;;
    *)
        echo "Aviso: ~/.local/bin não está no seu PATH."
        echo "Adicione esta linha ao ~/.zshrc e abra um terminal novo:"
        echo "  export PATH=\"\$HOME/.local/bin:\$PATH\""
        ;;
esac

# ---------------------------------------------------------------------------
# 6. Firewall: na primeira conexão o macOS pode perguntar se o Python pode
#    aceitar conexões de entrada. Clique em Permitir.
# ---------------------------------------------------------------------------
echo ""
echo "Aviso do firewall: na primeira conexão, o macOS pode perguntar se o"
echo "Python pode aceitar conexões de rede de entrada. Clique em Permitir."
echo "Sem isso, o celular não consegue falar com o agente."
echo ""

# ---------------------------------------------------------------------------
# 7. Health-check local antes de parear: só mostra o código (que vale
#    5 minutos) quando o agente já responde em /api/v1/health. A porta e
#    o HTTPS vêm da configuração (~/.painel-mac/config.json), se existir.
# ---------------------------------------------------------------------------
echo "Conferindo se o agente responde (health-check local) ..."
if ! "$VENV/bin/python" - <<'PYEOF'
import json
import os
import ssl
import sys
import time
import urllib.request
from pathlib import Path

home = Path(os.environ.get("PAINELMAC_HOME") or Path.home() / ".painel-mac")
port = 8765
scheme = "http"
try:
    config = json.loads((home / "config.json").read_text(encoding="utf-8"))
    # Mesmo parse do agente: só int de verdade (sem bool) na faixa vale.
    raw_port = config.get("port")
    if isinstance(raw_port, int) and not isinstance(raw_port, bool) \
            and 1 <= raw_port <= 65535:
        port = raw_port
    tls = config.get("tls")
    if isinstance(tls, dict) and tls.get("enabled") is True:
        scheme = "https"
except Exception:
    pass
if os.environ.get("PAINELMAC_PORT"):
    port = int(os.environ["PAINELMAC_PORT"])  # já validada no shell
url = f"{scheme}://127.0.0.1:{port}/api/v1/health"
context = ssl._create_unverified_context() if scheme == "https" else None
deadline = time.time() + 20
while time.time() < deadline:
    try:
        with urllib.request.urlopen(url, timeout=2, context=context) as response:
            if response.status == 200:
                print(f"Agente respondendo em {url}")
                sys.exit(0)
    except Exception:
        time.sleep(0.5)
print(f"O agente não respondeu em {url} em 20 segundos.", file=sys.stderr)
sys.exit(1)
PYEOF
then
    echo "O serviço foi instalado, mas o agente não subiu. Veja os logs:" >&2
    echo "  $LOG_DIR/agent.log" >&2
    echo "  $LOG_DIR/agent.err.log" >&2
    echo "E o estado do serviço: launchctl print $DOMAIN/$LABEL" >&2
    echo "Resolvido isso, rode 'painelmac pair' para parear." >&2
    exit 1
fi

# Quem respondeu ao health foi mesmo o serviço do launchd? Confere o
# PID registrado no launchd e a estabilidade dele: PID ausente ou
# trocando em segundos é crash-loop (e quem respondeu foi outro
# processo, ex.: o app da barra de menus) — não é sucesso.
launchd_pid() {
    launchctl print "$DOMAIN/$LABEL" 2>/dev/null \
        | awk -F'= ' '/^[[:space:]]*pid = / {print $2; exit}'
}
SERVICE_PID="$(launchd_pid)"
sleep 2
SERVICE_PID_AGAIN="$(launchd_pid)"
if [ -z "$SERVICE_PID" ] || [ "$SERVICE_PID" != "$SERVICE_PID_AGAIN" ] \
        || ! kill -0 "$SERVICE_PID" 2>/dev/null; then
    echo "O health respondeu, mas o serviço do launchd não está estável" >&2
    echo "(PID '${SERVICE_PID:-nenhum}' → '${SERVICE_PID_AGAIN:-nenhum}')." >&2
    echo "Quem respondeu pode ser outro agente (ex.: o app da barra de" >&2
    echo "menus), e o serviço instalado pode estar caindo em loop." >&2
    echo "Veja os logs: $LOG_DIR/agent.log e $LOG_DIR/agent.err.log" >&2
    echo "E o estado: launchctl print $DOMAIN/$LABEL" >&2
    exit 1
fi
echo "Serviço do launchd estável (PID $SERVICE_PID)."

# ---------------------------------------------------------------------------
# 8. Código de pareamento + QR code para o primeiro aparelho.
# ---------------------------------------------------------------------------
echo "Pareie o primeiro aparelho com o código abaixo (vale 5 minutos):"
"$TARGET" pair

echo ""
echo "Comandos úteis:"
echo "  painelmac pair            novo código de pareamento + QR"
echo "  painelmac status          o agente está no ar?"
echo "  painelmac devices         dispositivos pareados"
echo "  painelmac devices revoke <id>   revoga um dispositivo"
echo "  painelmac clipboard on    liga o histórico da área de transferência"
echo "  painelmac diagnose        diagnóstico sem segredos"
echo "Painel web: abra http://<IP-do-Mac>:${PAINELMAC_PORT:-8765}/ no navegador do celular"
echo "(https:// se o HTTPS opcional estiver ligado: painelmac tls status)."
