# Painel Mac

Veja, em tempo real e no celular ou tablet, o uso de CPU, memória,
armazenamento, rede e bateria do seu MacBook — e, se você ligar o recurso,
cole no Android o que copiou no Mac, com um teclado de colagem próprio.

```
┌────────────────────────┐        Wi-Fi / Tailscale        ┌──────────────────────┐
│  MacBook (agente)      │◄───────────────────────────────►│  Fire HD 8 / Android │
│  Python + FastAPI      │   REST + WebSocket (porta 8765)  │  App ou navegador    │
│  métricas + clipboard  │   pareamento por código único    │  painel dedicado     │
└────────────────────────┘                                  └──────────────────────┘
```

## Componentes

| Componente | Tecnologia | Papel |
|---|---|---|
| Agente do Mac | Python 3.13, FastAPI, psutil | Lê as métricas e serve API + painel web na rede local |
| Painel web | HTML/CSS/JS puro | Abrir em qualquer navegador, sem instalar nada |
| App Android | Kotlin, Jetpack Compose | Dashboard, gráficos, alertas, modo painel econômico |
| Teclado de colagem | `InputMethodService` | Cola o histórico do Mac em qualquer caixa de texto |

A especificação completa está em [`PAINEL-MAC-SPEC.md`](PAINEL-MAC-SPEC.md).

## Requisitos

- **Mac:** macOS, Python **3.13** (Homebrew: `/opt/homebrew/bin/python3.13`).
  Não use o `/usr/bin/python3` (3.9, do Xcode) nem o 3.14 por enquanto.
- **Android:** 8.0 (API 26) ou superior. Aparelho-alvo: Amazon Fire HD 8
  (Fire OS 7, Android 9), **sem** Google Play Services.
- **Compilar o app:** GitHub Actions (recomendado) ou Android Studio local.

## Instalação do agente (Mac)

```bash
cd painel-mac/agent
./scripts/install.sh
```

O script, nesta ordem: escolhe o Python 3.13 (nesta ordem:
`$PAINELMAC_PYTHON`, `/opt/homebrew/bin/python3.13`, python.org 3.13,
`python3` do PATH — recusando sempre o `/usr/bin/python3` e o 3.14), cria o
`venv` em `agent/.venv`, instala as dependências, instala o serviço do
`launchd` (sobe sozinho no login), cria o atalho `~/.local/bin/painelmac` e
roda `painelmac pair` para mostrar o código e o QR de pareamento.

> **Firewall do macOS:** na primeira execução o sistema pode perguntar se o
> Python pode aceitar conexões de entrada. Clique em **Permitir**. A
> alternativa por linha de comando está em [`docs/AMBIENTE.md`](docs/AMBIENTE.md).

Comandos do agente:

```bash
painelmac run              # sobe o servidor (uso manual; o launchd já roda)
painelmac run --demo       # dados fictícios, para testar sem o Mac de verdade
painelmac pair             # código de pareamento (8 caracteres, 5 min, uso único) + QR
painelmac devices          # lista dispositivos pareados
painelmac devices revoke <id>   # revoga um dispositivo
painelmac status           # estado do agente
painelmac diagnose         # diagnóstico sem segredos
```

## Parear o tablet/celular

1. No Mac: `painelmac pair` — anote o código `XXXX-XXXX` (vale 5 minutos,
   uma única vez) ou escaneie o QR com o app.
2. No app: **Adicionar Mac** → escanear QR, escolher na rede (mDNS) ou
   digitar manualmente o endereço (`MacBook-Air-de-Sandro.local` ou o IP),
   a porta `8765` e o código.
3. No navegador: abra `http://IP-DO-MAC:8765/` e digite o código.

Cada aparelho recebe o **seu próprio token**; no Mac fica só o hash dele.
Revogar um aparelho não afeta os outros. Não compartilhe fotos do terminal
enquanto o código estiver válido.

## Instalar o app no Fire HD 8

1. Baixe o APK na aba **Actions** do repositório (artifact `painel-mac-apk`,
   retenção de 30 dias) ou numa **Release**.
2. No tablet: **Configurações → Segurança → Apps de fontes desconhecidas**
   e permita o navegador/gerenciador de arquivos que vai abrir o APK.
3. Abra o APK e instale. Alternativa por ADB, do Mac:
   `adb install -r app-debug.apk` (o `-r` reinstala mantendo os dados).

O app não usa Google Play Services: funciona no Fire OS como está.

## Modo painel dedicado (Fire HD 8)

Em **Configurações → Modo painel dedicado**: tela cheia em paisagem, painel
único legível a 2 m, início automático ao ligar o tablet e perfis de
energia. No perfil **Máxima economia** o tablet busca dados a cada 15 s
(ativo) ou 120 s (ocioso), com brilho baixo e **nenhuma rede com a tela
apagada**. A janela agregada (média e pico) garante que picos de CPU não
passem despercebidos entre uma atualização e outra.

> Deixar um tablet velho na tomada o tempo todo castiga a bateria (o Fire OS
> não tem limite de carga). Considere uma tomada com temporizador e observe
> sinais de inchaço.

## Histórico da área de transferência (opt-in)

Vem **desligado**. Só liga no Mac:

```bash
painelmac clipboard on          # liga o histórico de texto
painelmac clipboard images on   # liga também imagens (capturas de tela)
painelmac clipboard status
painelmac clipboard off         # desliga e apaga o histórico em memória
```

⚠️ Com o recurso ligado, o que você copiar no Mac (inclusive senhas copiadas
à mão) fica acessível, na rede local e **sem criptografia HTTP**, para quem
tiver um token pareado. Filtros reduzem o risco: tipos confidenciais de
gerenciadores de senha são ignorados, apps ignorados são configuráveis e
textos que parecem segredos (tokens, JWT, chaves) não entram — falsos
positivos são aceitáveis. O histórico fica **só em memória** no Mac e some
ao reiniciar o agente; nada vai para disco nem para log.

No Android, ative o teclado **Painel Mac** em Configurações → Área de
transferência (o app guia os passos). Ele não tem teclas de digitação: você
digita com seu teclado habitual e troca para o Painel Mac para colar. Ele
**não lê o que você digita**, não cola em campos de senha e só fala com o
Mac pareado. Limitação do Android 10+: o histórico do próprio celular só é
registrado enquanto o Painel Mac é o teclado ativo.

Imagens: até 10 imagens de 5 MB em memória (pior caso ≈ 50 MB), com
miniatura no teclado; tocar cola onde o campo aceita imagem, senão oferece
copiar/compartilhar.

## Acesso fora de casa (Tailscale)

O tráfego é HTTP sem criptografia, pensado para rede doméstica confiável.
Fora de casa, instale o [Tailscale](https://tailscale.com) no Mac e no
tablet e use o endereço `100.x.y.z` do Mac no app — a rede privada do
Tailscale criptografa o caminho. Há também HTTPS opcional no próprio
agente (`painelmac tls on`), com certificado autoassinado fixado pelo QR.

## Solução de problemas

- **Não conecta:** confira se estão na mesma rede Wi-Fi; veja o firewall do
  macOS (Permitir o Python); alguns roteadores têm "isolamento de clientes"
  que bloqueia aparelhos de se enxergarem — desligue essa opção.
- **IP mudou:** prefira o nome `MacBook-Air-de-Sandro.local` ou reserve o IP
  do Mac no roteador.
- **Token inválido:** o dispositivo foi revogado ou o agente foi
  reinstalado; rode `painelmac pair` e pareie de novo.
- **mDNS não acha:** use QR ou modo manual (no Fire OS a descoberta pode
  falhar).
- **Mac inacessível:** na bateria o Mac dorme em 1 minuto e o agente para de
  responder; na tomada ele não dorme. Por isso o alerta de "Mac
  inacessível" vem desligado.
- **Disco em 89%:** o alerta padrão de disco (90%) vai disparar em breve;
  ajuste o limite nas configurações do app se quiser.

## Desinstalar

```bash
cd painel-mac/agent
./scripts/uninstall.sh   # remove o serviço; pergunta antes de apagar ~/.painel-mac
```

## Segurança

Leia [`docs/SEGURANCA.md`](docs/SEGURANCA.md). Resumo: HTTP sem
criptografia na rede local, token por dispositivo com hash no Mac, código
de pareamento de uso único, clipboard opt-in só em memória e nenhuma rota
que altere o Mac.

## Licença

MIT — veja [`LICENSE`](LICENSE).
