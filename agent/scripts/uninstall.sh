#!/bin/bash
# Desinstalador do agente do Painel Mac: para o serviço e remove o plist.
# A pasta ~/.painel-mac (configuração e dispositivos) e os logs só são
# apagados se você confirmar explicitamente. Sem terminal interativo
# (stdin fechado/EOF), as respostas são "não" e nada extra é apagado.
# Compatível com o bash 3.2 do macOS.
set -euo pipefail

AGENT_DIR="$(cd "$(dirname "$0")/.." && pwd -P)"
PLIST="$HOME/Library/LaunchAgents/com.painelmac.agent.plist"
LOG_DIR="$HOME/Library/Logs/painel-mac"
DOMAIN="gui/$(id -u)"
LABEL="com.painelmac.agent"

# Pasta de configuração: $PAINELMAC_HOME (se definido na instalação) ou
# ~/.painel-mac. Nunca apagar caminho perigoso por engano de variável.
CONFIG_DIR="${PAINELMAC_HOME:-$HOME/.painel-mac}"
case "$CONFIG_DIR" in
    "~") CONFIG_DIR="$HOME" ;;
    "~/"*) CONFIG_DIR="$HOME/${CONFIG_DIR#~/}" ;;
esac

# Resolve caminho/destino de symlink (inclusive relativo) para absoluto
# canônico, para reconhecer o nosso atalho em qualquer forma.
canonical() {
    local path="$1" dir
    dir="$(cd "$(dirname "$path")" 2>/dev/null && pwd -P)" || {
        echo "$path"
        return
    }
    echo "$dir/$(basename "$path")"
}

# O agente ainda está vivo? (serviço carregado, processo do app/launchd
# ou porta respondendo no health). Com agente vivo, apagar a config
# deixaria o processo rodando sobre arquivos sumidos — e ele recriaria
# parte deles ao sair. Nesse caso a config e os logs ficam.
# O app da barra de menus está aberto? Mesmo só "acompanhando" um
# agente externo, se ele estiver aberto ele assume com o embutido
# quando o externo some — apagar a config com ele aberto é apagar
# por baixo de quem vai recriar/usar esses arquivos.
menu_bar_app_running() {
    pgrep -f "PainelMac.app/Contents/MacOS/PainelMac" >/dev/null 2>&1
}

agent_alive() {
    if menu_bar_app_running; then
        return 0
    fi
    if launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1; then
        return 0
    fi
    # Processo do app (painelmac-agent run) ou da CLI (python -m painelmac run).
    if pgrep -f "painelmac-agent run" >/dev/null 2>&1; then
        return 0
    fi
    if pgrep -f "painelmac run" >/dev/null 2>&1; then
        return 0
    fi
    # Porta: PAINELMAC_PORT, config.json ou padrão 8765. Health sem token.
    local port="${PAINELMAC_PORT:-8765}"
    if [ -z "${PAINELMAC_PORT:-}" ] && [ -f "$CONFIG_DIR/config.json" ]; then
        local config_port
        config_port="$(/usr/bin/python3 -c '
import json, sys
try:
    data = json.load(open(sys.argv[1], encoding="utf-8"))
    port = data.get("port")
    if isinstance(port, int) and not isinstance(port, bool) and 1 <= port <= 65535:
        print(port)
except Exception:
    pass
' "$CONFIG_DIR/config.json" 2>/dev/null || true)"
        [ -n "$config_port" ] && port="$config_port"
    fi
    case "$port" in
        *[!0-9]*|"") port=8765 ;;
    esac
    if curl -fsS --max-time 2 "http://127.0.0.1:$port/api/v1/health" >/dev/null 2>&1; then
        return 0
    fi
    if curl -fkfsS --max-time 2 "https://127.0.0.1:$port/api/v1/health" >/dev/null 2>&1; then
        return 0
    fi
    return 1
}

ask_yes() {
    # $1 = pergunta. Devolve 0 só com "s"/"sim" digitado; EOF vira "não"
    # sem abortar o script (o read falharia sob set -e).
    local answer=""
    printf "%s [s/N] " "$1"
    read -r answer || answer=""
    case "$answer" in
        s|S|sim|SIM) return 0 ;;
        *) return 1 ;;
    esac
}

# bootout descarrega o serviço do domínio do usuário (gui/<uid>).
if launchctl bootout "$DOMAIN/$LABEL" 2>/dev/null; then
    echo "Serviço parado."
    attempt=0
    while launchctl print "$DOMAIN/$LABEL" >/dev/null 2>&1 && [ "$attempt" -lt 25 ]; do
        sleep 0.2
        attempt=$((attempt + 1))
    done
else
    echo "Serviço não estava carregado."
fi

if [ -f "$PLIST" ]; then
    rm "$PLIST"
    echo "Arquivo do serviço removido: $PLIST"
fi

# Atalho: só remove se for link para este agente. Link ou arquivo de outra
# origem fica intacto, com aviso.
SHORTCUT="$HOME/.local/bin/painelmac"
if [ -L "$SHORTCUT" ]; then
    link_target="$(readlink "$SHORTCUT")"
    case "$link_target" in
        /*) resolved="$(canonical "$link_target")" ;;
        *) resolved="$(canonical "$(dirname "$SHORTCUT")/$link_target")" ;;
    esac
    # Comparação de prefixo como texto literal (sem glob): um caminho com
    # *, ? ou [ não vira padrão e não casa com o que não deve.
    if [ "${resolved#"$AGENT_DIR"/}" != "$resolved" ]; then
        rm "$SHORTCUT"
        echo "Atalho ~/.local/bin/painelmac removido."
    else
        echo "Aviso: $SHORTCUT aponta para outro lugar e foi mantido:"
        echo "  -> $link_target"
    fi
elif [ -e "$SHORTCUT" ]; then
    echo "Aviso: $SHORTCUT é um arquivo comum (não o atalho) e foi mantido."
fi

if agent_alive; then
    if menu_bar_app_running; then
        echo "Aviso: o aplicativo PainelMac (barra de menus) está aberto."
        echo "Mesmo acompanhando um agente externo, ele assume sozinho se o"
        echo "externo parar — por isso a configuração em $CONFIG_DIR e os"
        echo "logs NÃO foram apagados com ele aberto."
        echo "Saia do app (menu do Painel Mac → Sair do Painel Mac) e rode"
        echo "este desinstalador de novo."
    else
        echo "Aviso: um agente do Painel Mac ainda está rodando (outro"
        echo "serviço ou processo). A configuração em $CONFIG_DIR e os"
        echo "logs NÃO foram apagados. Pare esse agente e rode este"
        echo "desinstalador de novo."
    fi
else
    if [ -d "$CONFIG_DIR" ]; then
        # Guarda forte antes de qualquer rm -rf: caminho absoluto, fora
        # de pastas do sistema e da home "pelada", e com um marcador
        # esperado dentro (config/devices/pairing). Pasta sem marcador
        # não é config do Painel Mac — não apaga, mesmo confirmando.
        CONFIG_OK=1
        case "$CONFIG_DIR" in
            /*) ;;
            *) CONFIG_OK=0 ;;
        esac
        case "$CONFIG_DIR" in
            ""|"/"|"$HOME"|/System|/System/*|/usr|/usr/*|/etc|/etc/*|\
            /bin|/bin/*|/sbin|/sbin/*|/Library|/Library/*|\
            /Applications|/Applications/*|/var|/var/*|/private|/private/*|\
            /opt|/opt/*|/Volumes|/Volumes/*)
                CONFIG_OK=0
                ;;
        esac
        if [ ! -f "$CONFIG_DIR/config.json" ] \
                && [ ! -f "$CONFIG_DIR/devices.json" ] \
                && [ ! -f "$CONFIG_DIR/pairing.json" ]; then
            CONFIG_OK=0
            echo "Aviso: $CONFIG_DIR não contém config.json, devices.json nem"
            echo "pairing.json — não parece a pasta de configuração do Painel"
            echo "Mac, então nada foi apagado nela."
        elif [ "$CONFIG_OK" != 1 ]; then
            echo "Aviso: pasta de configuração suspeita ($CONFIG_DIR); nada apagado."
        elif ask_yes "Apagar também a configuração e os dispositivos em $CONFIG_DIR?"; then
            rm -rf -- "$CONFIG_DIR"
            echo "$CONFIG_DIR apagada. Aparelhos pareados perderam o acesso."
        else
            echo "$CONFIG_DIR mantida (configuração e dispositivos preservados)."
        fi
    fi

    if [ -d "$LOG_DIR" ]; then
        if ask_yes "Apagar também os logs em ~/Library/Logs/painel-mac?"; then
            rm -rf -- "$LOG_DIR"
            echo "Logs apagados."
        else
            echo "Logs mantidos em $LOG_DIR."
        fi
    fi
fi

echo "Desinstalação concluída. O que continua na máquina (apague à mão"
echo "se não for usar mais):"
if [ -d "$AGENT_DIR/.venv" ]; then
    echo "  - o venv em $AGENT_DIR/.venv"
fi
for backup in "$AGENT_DIR"/.venv.bak-*; do
    [ -e "$backup" ] && echo "  - backup de venv antigo: $backup"
done
if [ -e "$SHORTCUT" ] || [ -L "$SHORTCUT" ]; then
    echo "  - o atalho $SHORTCUT (mantido; ver avisos acima)"
fi
echo "  - a pasta do projeto em $(dirname "$AGENT_DIR") (inclui o app,"
echo "    se você o arrastou para Aplicativos: apague /Applications/PainelMac.app)"
