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
| App do Mac | Swift (barra de menus) + agente embutido | Instalação principal: `PainelMac.dmg`, sem terminal nem Python |
| Agente do Mac | Python 3.13, FastAPI, psutil | Lê as métricas e serve API + painel web na rede local |
| Painel web | HTML/CSS/JS puro | Abrir em qualquer navegador, sem instalar nada |
| App Android | Kotlin, Jetpack Compose | Dashboard, gráficos, alertas, modo painel econômico |
| Teclado de colagem | `InputMethodService` | Cola o histórico do Mac em qualquer caixa de texto |

A especificação completa está em [`docs/PAINEL-MAC-SPEC.md`](docs/PAINEL-MAC-SPEC.md).

## Requisitos

- **Mac:** macOS 13 ou superior, Apple Silicon. Pelo caminho principal
  (app `.dmg`) **não precisa de Python** — o agente vai embutido. Só a
  instalação alternativa via `install.sh` pede Python **3.11–3.13**
  (recomendado 3.13 do Homebrew: `/opt/homebrew/bin/python3.13`; nunca
  o `/usr/bin/python3`, 3.9 do Xcode, nem o 3.14 por enquanto).
- **Android:** 8.0 (API 26) ou superior. Aparelho-alvo: Amazon Fire HD 8
  (Fire OS 7, Android 9), **sem** Google Play Services.
- **Compilar os apps:** GitHub Actions (recomendado) ou local.

## Onde baixar (canais de release)

- **[`v1.2.0`](https://github.com/smacena/painel-mac/releases/tag/v1.2.0)**
  — **release estável atual** (a que o GitHub marca como "Latest"):
  imutável, os arquivos dela nunca são substituídos. **Baixe daqui**
  no dia a dia (`PainelMac.dmg` + APK + `SHA256SUMS`).
- **`latest`** — pré-release móvel da `main`: é o build mais novo,
  republicado a cada push, com os arquivos substituídos a cada
  publicação. Serve para testar uma correção que ainda não saiu numa
  versão estável; para uso normal, prefira a estável acima.
- **`v1.0.0`** (antiga) — histórica e obsoleta: foi o canal móvel até
  a rodada 4 da auditoria, não recebe mais arquivos e o APK dela é
  anterior à chave de assinatura fixa (não atualiza por cima do
  novo). Não baixe dela.

Se as notas da release disserem "publicação em andamento ou parcial",
um dos arquivos ainda não é do commit citado: espere o CI terminar —
as notas só afirmam APK+DMG+`SHA256SUMS` juntos quando os dois jobs
passam e o finalizador confere os arquivos publicados. Para conferir
a integridade do download: baixe o `SHA256SUMS` junto e rode
`sha256sum -c SHA256SUMS` (no Mac, `shasum -a 256 -c SHA256SUMS`) na
pasta dos arquivos.

## Instalação no Mac (caminho principal: app)

1. Baixe o **`PainelMac.dmg`** da release estável
   **[`v1.2.0`](https://github.com/smacena/painel-mac/releases/tag/v1.2.0)**
   (o canal `latest` tem o build mais novo da `main`, ainda sem
   versão estável — ver "Onde baixar" acima).
2. Abra o DMG e **arraste o PainelMac para Aplicativos**. Não rode de
   dentro do DMG/Downloads: o macOS executa app baixado de caminho
   temporário (*translocation*) e o início no login e as permissões
   não grudam.
3. Primeira abertura: o Gatekeeper bloqueia (sem notarização). Libere
   em **Ajustes do Sistema → Privacidade e Segurança → Abrir Mesmo
   Assim**. Se o firewall perguntar, **Permitir** as conexões de
   entrada. Nas atualizações seguintes, com o certificado de
   assinatura estável configurado no CI (ver
   [`docs/AMBIENTE.md`](docs/AMBIENTE.md)), a identidade do app não
   muda de build para build: a liberação do firewall e o **Iniciar
   no login** continuam valendo, sem reperguntar. Sem o certificado
   (assinatura ad-hoc), cada DMG novo pode pedir a liberação de novo.
4. O ícone fica na **barra de menus**: **Mostrar código de
   pareamento…** para parear o tablet, **Abrir painel web**,
   **Histórico da área de transferência** (opt-in), **Iniciar no
   login** e **Reiniciar agente**.

Detalhes (identidade de assinatura, saída via `xattr`, agente externo) em
[`macos-app/README.md`](macos-app/README.md). Configuração e
dispositivos ficam em `~/.painel-mac/`, iguais aos da CLI — dá para
trocar entre app e `install.sh` sem parear de novo. Se um agente do
`install.sh` já estiver rodando, o app só acompanha; se ele parar, o
app assume sozinho.

## Instalação alternativa do agente (launchd, sem app)

```bash
cd painel-mac/agent
./scripts/install.sh
```

O script, nesta ordem: escolhe o Python 3.11–3.13, preferindo o 3.13
(nesta ordem:
`$PAINELMAC_PYTHON`, `/opt/homebrew/bin/python3.13`, python.org 3.13,
`python3` do PATH — recusando sempre o `/usr/bin/python3` e o 3.14), cria o
`venv` em `agent/.venv` (reaproveita um existente só se o Python dele ainda
servir; um inválido é guardado como `.venv.bak-<data>` e recriado), instala
as dependências, instala o serviço do `launchd` (sobe sozinho no login),
cria o atalho `~/.local/bin/painelmac` (sem sobrescrever arquivo ou link de
outra origem), confere que o agente responde no `/api/v1/health` local e só
então roda `painelmac pair` para mostrar o código e o QR de pareamento.
O log do agente fica em `~/Library/Logs/painel-mac/agent.log` (rotação de
5 × 1 MB).

> **Firewall do macOS:** na primeira execução o sistema pode perguntar se o
> Python pode aceitar conexões de entrada. Clique em **Permitir**. A
> alternativa por linha de comando está em [`docs/AMBIENTE.md`](docs/AMBIENTE.md).

Comandos do agente:

```bash
painelmac run              # sobe o servidor (uso manual; o launchd já roda)
painelmac run --demo       # dados fictícios, para testar sem o Mac de verdade
painelmac run --port 8766  # outra porta (fica salva na configuração)
painelmac pair             # código de pareamento (8 caracteres, 5 min, uso único) + QR
painelmac devices          # lista dispositivos pareados
painelmac devices revoke <id>   # revoga um dispositivo
painelmac devices revoke --all  # revoga todos (todos pareiam de novo)
painelmac status           # o agente responde no /health local?
painelmac diagnose         # diagnóstico sem segredos
painelmac tls status       # HTTPS opcional: on / off / status / regen
```

## Parear o tablet/celular

1. No Mac: menu do PainelMac → **Mostrar código de pareamento…** — a
   janela mostra o código `XXXX-XXXX` (vale 5 minutos, uma única vez)
   e o QR para escanear com o app. (Na instalação via `install.sh`,
   `painelmac pair` no terminal mostra os dois.)
2. No app: **Adicionar Mac** → escanear QR, escolher na rede (mDNS) ou
   digitar manualmente o endereço (o nome `.local` do seu Mac, ex.:
   `nome-do-mac.local`, ou o IP dele),
   a porta `8765` e o código.
3. No navegador: abra `http://IP-DO-MAC:8765/` e digite o código
   (`https://` se o HTTPS opcional estiver ligado).

Cada aparelho recebe o **seu próprio token**; no Mac fica só o hash dele.
Revogar um aparelho não afeta os outros. Não compartilhe fotos do terminal
enquanto o código estiver válido.

> **Atualizou de uma versão antiga?** Versões anteriores podiam gravar
> token de WebSocket em `agent.err.log`. Revogue e repareie os
> aparelhos (`painelmac devices revoke --all` e parear de novo) e
> limpe os logs antigos em `~/Library/Logs/painel-mac/` — detalhes em
> [`docs/SEGURANCA.md`](docs/SEGURANCA.md).

## Instalar o app no Fire HD 8

1. Baixe o APK da release estável
   **[`v1.2.0`](https://github.com/smacena/painel-mac/releases/tag/v1.2.0)**
   (o canal `latest` tem o build mais novo da `main`). Normalmente é o
   `app-debug.apk`, assinado com a chave debug pública versionada no
   repositório — todo build usa a mesma chave, então ele atualiza por
   cima sem desinstalar. Se a assinatura release estiver configurada
   no CI, o arquivo passa a ser o `app-release.apk` (ver
   [`docs/AMBIENTE.md`](docs/AMBIENTE.md)). Na aba **Actions** pode
   haver também o artifact `painel-mac-apk`, quando a cota de
   artifacts permite.

   > ⚠️ **Uma única vez:** se o app já estava instalado de antes da
   > chave debug versionada, a primeira instalação do APK novo exige
   > **desinstalar o app antes** (a assinatura antiga era de outra
   > chave) — e desinstalar apaga o pareamento salvo, então pareie de
   > novo depois. Daí em diante, toda atualização instala por cima,
   > mantendo dados e pareamento. O mesmo vale se um dia trocar do
   > APK debug para o release (ou o contrário): desinstalar uma vez,
   > reparear, e depois atualiza por cima.
2. No tablet: **Configurações → Segurança → Apps de fontes desconhecidas**
   e permita o navegador/gerenciador de arquivos que vai abrir o APK.
3. Abra o APK e instale. Alternativa por ADB, do Mac:
   `adb install -r app-debug.apk` (o `-r` reinstala mantendo os dados;
   na troca de chave da nota acima, desinstale antes com
   `adb uninstall br.dev.painelmac`).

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
painelmac clipboard images off  # desliga imagens (as guardadas são apagadas)
painelmac clipboard status      # configuração atual (sem contagem de itens:
                                # o histórico vive na memória do agente)
painelmac clipboard clear       # apaga o histórico em memória agora
painelmac clipboard off         # desliga e apaga o histórico em memória
```

⚠️ Com o recurso ligado, o que você copiar no Mac (inclusive senhas copiadas
à mão) fica acessível, na rede local e **sem criptografia HTTP**, para quem
tiver um token pareado. Filtros reduzem o risco: tipos confidenciais de
gerenciadores de senha são ignorados, apps ignorados são configuráveis e
textos que parecem segredos (tokens, JWT, chaves) não entram — falsos
positivos são aceitáveis. O histórico fica **só em memória** no Mac e some
ao reiniciar o agente; nada vai para disco nem para log.

⚠️ **Limite conhecido do filtro: senhas curtas (menos de 20
caracteres) copiadas à mão, sozinhas, não são detectadas** — uma
senha curta parece texto comum, e o filtro só reconhece padrões
conhecidos (prefixos de token, JWT, chave privada) e sequências
longas sem espaço. Não conte com o filtro para isso: com o histórico
ligado, evite copiar senha curta solta. (Cópias de gerenciadores de
senha que marcam o conteúdo como confidencial — `ConcealedType` —
são ignoradas, e o código de pareamento copiado pelo menu do app do
Mac também.)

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
- **IP mudou:** prefira o nome `.local` do Mac (ex.: `nome-do-mac.local`)
  ou reserve o IP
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
- **Temperatura não aparece (Apple Silicon):** esperado. A leitura usa o
  amostrador `smc` do `powermetrics`, que só existe em Macs Intel — em
  Apple Silicon (M1 em diante) o recurso fica desligado mesmo se
  `enable_temperature` estiver ligado, e **não** adianta criar regra de
  `sudoers`: não crie. Em Mac Intel, a regra restrita a esse comando
  continua sendo o caminho (ver [`docs/SEGURANCA.md`](docs/SEGURANCA.md)).

## Desinstalar

App: menu → **Sair do Painel Mac**, desligue **Iniciar no login** se
tiver ligado, e arraste `/Applications/PainelMac.app` para a Lixeira.
A configuração em `~/.painel-mac/` fica (apague à mão se quiser perder
os pareamentos).

Serviço do `install.sh`:

```bash
cd painel-mac/agent
./scripts/uninstall.sh   # remove o serviço; pergunta antes de apagar
                         # ~/.painel-mac e os logs (sem terminal, mantém tudo;
                         # com um agente ainda rodando, não apaga nada)
```

## Segurança

Leia [`docs/SEGURANCA.md`](docs/SEGURANCA.md). Resumo: HTTP sem
criptografia na rede local, token por dispositivo com hash no Mac, código
de pareamento de uso único, clipboard opt-in só em memória e nenhuma rota
que altere o Mac.

## Licença

MIT — veja [`LICENSE`](LICENSE).
