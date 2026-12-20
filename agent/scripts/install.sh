#!/bin/bash
# Instalador do agente do Painel Mac (seção 6.9 da especificação).
# Cria o venv, instala as dependências, registra o serviço no launchd,
# cria o atalho ~/.local/bin/painelmac e mostra o código de pareamento.
set -euo pipefail

AGENT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
echo "Pasta do agente: $AGENT_DIR"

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
# 2. Criar o venv em agent/.venv e instalar as dependências fixadas.
#    -m venv cria o ambiente isolado; pip install -r lê a lista de pacotes.
# ---------------------------------------------------------------------------
if [ ! -x "$AGENT_DIR/.venv/bin/python" ]; then
    echo "Criando o ambiente virtual em $AGENT_DIR/.venv ..."
    "$PYTHON" -m venv "$AGENT_DIR/.venv"
fi
echo "Instalando dependências (requirements.txt) ..."
"$AGENT_DIR/.venv/bin/python" -m pip install --upgrade pip
"$AGENT_DIR/.venv/bin/python" -m pip install -r "$AGENT_DIR/requirements.txt"
# Instala o próprio pacote para o comando 'painelmac' existir no venv.
"$AGENT_DIR/.venv/bin/python" -m pip install -e "$AGENT_DIR"

# ---------------------------------------------------------------------------
# 3. Gerar o plist a partir do template com caminhos absolutos e copiar
#    para ~/Library/LaunchAgents (serviço que sobe com o login).
# ---------------------------------------------------------------------------
LOG_DIR="$HOME/Library/Logs/painel-mac"
mkdir -p "$LOG_DIR" "$HOME/Library/LaunchAgents"
PLIST="$HOME/Library/LaunchAgents/com.painelmac.agent.plist"
sed -e "s|__PYTHON__|$AGENT_DIR/.venv/bin/python|g" \
    -e "s|__AGENT_DIR__|$AGENT_DIR|g" \
    -e "s|__LOG_DIR__|$LOG_DIR|g" \
    "$AGENT_DIR/scripts/com.painelmac.agent.plist.template" > "$PLIST"
echo "Serviço registrado em: $PLIST"

# ---------------------------------------------------------------------------
# 4. Carregar no launchd: bootstrap registra no domínio do usuário
#    (gui/<uid>); print confirma que o serviço existe.
# ---------------------------------------------------------------------------
launchctl bootout "gui/$(id -u)/com.painelmac.agent" 2>/dev/null || true
launchctl bootstrap "gui/$(id -u)" "$PLIST"
launchctl print "gui/$(id -u)/com.painelmac.agent" >/dev/null
echo "Serviço carregado (sobe sozinho a cada login)."

# ---------------------------------------------------------------------------
# 5. Atalho ~/.local/bin/painelmac, conferindo que o diretório existe e
#    está no PATH (echo $PATH mostra os diretórios procurados).
# ---------------------------------------------------------------------------
echo "Seu PATH atual: $PATH"
mkdir -p "$HOME/.local/bin"
ln -sf "$AGENT_DIR/.venv/bin/painelmac" "$HOME/.local/bin/painelmac"
case ":$PATH:" in
    *":$HOME/.local/bin:"*)
        echo "Atalho criado: ~/.local/bin/painelmac (já está no PATH)."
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
# 7. Código de pareamento + QR code para o primeiro aparelho.
# ---------------------------------------------------------------------------
echo "Pareie o primeiro aparelho com o código abaixo (vale 5 minutos):"
"$HOME/.local/bin/painelmac" pair

echo ""
echo "Comandos úteis:"
echo "  painelmac pair            novo código de pareamento + QR"
echo "  painelmac status          o agente está no ar?"
echo "  painelmac devices         dispositivos pareados"
echo "  painelmac devices revoke <id>   revoga um dispositivo"
echo "  painelmac clipboard on    liga o histórico da área de transferência"
echo "  painelmac diagnose        diagnóstico sem segredos"
echo "Painel web: abra http://<IP-do-Mac>:8765/ no navegador do celular."
