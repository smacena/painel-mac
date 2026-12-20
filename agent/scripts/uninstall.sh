#!/bin/bash
# Desinstalador do agente do Painel Mac: para o serviço e remove o plist.
# A pasta ~/.painel-mac (configuração e dispositivos) só é apagada se você
# confirmar explicitamente.
set -euo pipefail

PLIST="$HOME/Library/LaunchAgents/com.painelmac.agent.plist"

# bootout descarrega o serviço do domínio do usuário (gui/<uid>).
if launchctl bootout "gui/$(id -u)/com.painelmac.agent" 2>/dev/null; then
    echo "Serviço parado."
else
    echo "Serviço não estava carregado."
fi

if [ -f "$PLIST" ]; then
    rm "$PLIST"
    echo "Arquivo do serviço removido: $PLIST"
fi

if [ -L "$HOME/.local/bin/painelmac" ]; then
    rm "$HOME/.local/bin/painelmac"
    echo "Atalho ~/.local/bin/painelmac removido."
fi

if [ -d "$HOME/.painel-mac" ]; then
    printf "Apagar também a configuração e os dispositivos em ~/.painel-mac? [s/N] "
    read -r answer
    case "$answer" in
        s|S|sim|SIM)
            rm -rf "$HOME/.painel-mac"
            echo "~/.painel-mac apagada. Aparelhos pareados perderam o acesso."
            ;;
        *)
            echo "~/.painel-mac mantida (configuração e dispositivos preservados)."
            ;;
    esac
fi

echo "Desinstalação concluída. O venv em agent/.venv não foi apagado;"
echo "remova a pasta do projeto manualmente se não for usar mais."
