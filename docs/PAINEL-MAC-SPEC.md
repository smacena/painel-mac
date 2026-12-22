# Painel Mac — Especificação Completa do Projeto

> Localização atual: `docs/PAINEL-MAC-SPEC.md` (movida da raiz na rodada 4 da auditoria; referências antigas à raiz são históricas). Identificadores do ambiente real (nome do Mac, IP) foram trocados por genéricos na mesma rodada.

> **Revisão 2 (20/12/2026):** inclui o **histórico da área de transferência** com teclado de colagem no Android (seções 5.4, 6.10, 7.9, 8.7 e 10.10).
>
> **Revisão 3 (20/12/2026):** incorpora o **ambiente real do usuário** (seção 3.1), o **modo painel dedicado com economia máxima de energia** para o Fire HD 8 (seções 10.11 e 10.12), a **autenticação por dispositivo com pareamento por código** (seções 7.11 e 8.8), as **imagens na área de transferência** (seção 5.5), o **HTTPS opcional** (seção 9.1) e as recomendações de engenharia (seção 17). Em caso de conflito entre trechos, **valem as seções mais novas: 3.1, 5.5, 7.10, 7.11, 8.8, 9.1, 10.11, 10.12 e 17**.

> **Instruções para a IA que ler este documento**
>
> 1. Este documento é a **única fonte de verdade**. Gere o projeto inteiro (agente do Mac, painel web e aplicativo Android) seguindo-o do começo ao fim.
> 2. **Não faça perguntas ao usuário.** Quando algo não estiver especificado, tome a decisão mais simples e segura, e registre-a em `docs/DECISOES.md`.
> 3. Entregue **código completo e funcional**, sem trechos como `// ...resto do código`, sem `TODO` e sem pseudocódigo.
> 4. Siga a ordem das **Fases** (seção 14). Ao fim de cada fase, rode os testes e a checagem indicada na fase antes de seguir.
> 5. Identificadores de código (classes, funções, variáveis) em **inglês**. Textos exibidos ao usuário (interface, mensagens de erro, README) em **português do Brasil**.
> 6. Use versões **estáveis e atuais** das dependências, fixando-as (`requirements.txt` com versões; `libs.versions.toml` no Android).
> 7. **Execução contínua, sem pausas:** rode todas as fases em sequência, sem pedir confirmação, sem parar para testes manuais e sem exigir nada do usuário. Só valem testes **automatizados** (pytest, JUnit e CI). Verificações em aparelho real (Mac e Fire HD 8) são um checklist de **depois da entrega**, listado em `docs/DECISOES.md`, e **não bloqueiam** nenhuma fase.
> 8. **A compilação é no GitHub Actions.** Não dependa de Android SDK, Android Studio, emulador nem do Mac para compilar o app. A rede do usuário é doméstica e considerada segura: HTTPS continua opcional e desligado.
> 9. **O repositório precisa existir antes:** o usuário cria um repositório GitHub **vazio** com as condições da seção 17.12 e coloca este arquivo na raiz. A IA gera todo o resto dentro dele, **inclusive o workflow que compila o APK**.

---

## 1. Visão geral

**Nome do projeto:** Painel Mac

**Objetivo:** permitir que o dono de um MacBook (Apple Silicon, M1) veja, em tempo real e no celular, o uso de CPU, memória, armazenamento, rede, bateria e outros indicadores do computador.

**Componentes:**

| # | Componente | Tecnologia | Papel |
|---|------------|------------|-------|
| 1 | **Agente do Mac** | Python 3.11+, FastAPI, psutil | Lê as métricas do Mac e as expõe por HTTP e WebSocket na rede local |
| 2 | **Painel web** | HTML + CSS + JavaScript puro | Página servida pelo próprio agente, para abrir em qualquer navegador do celular sem instalar nada |
| 3 | **App Android** | Kotlin, Jetpack Compose, Material 3 | Aplicativo nativo com pareamento por QR code, gráficos, histórico e alertas |
| 3b | **Teclado de colagem (IME)** | Kotlin, `InputMethodService` | Parte do app Android: painel de teclado com o histórico da área de transferência do Mac e do celular, para colar em qualquer caixa de texto |

**Usuário-alvo:** uma única pessoa (o dono do Mac), em rede doméstica. Não há cadastro, login com e-mail nem servidor na nuvem.

**Fora de escopo (não implementar):**
- Controle remoto do Mac (encerrar processos, desligar, executar comandos). O sistema **não altera o Mac**: o agente nunca escreve na área de transferência do Mac nem executa comandos. A única coisa que ele altera é o próprio histórico em memória (seção 6.10).
- Servidor em nuvem, contas de usuário, sincronização entre dispositivos.
- Versão para iOS.
- Suporte a Windows ou Linux no agente (pode funcionar, mas não é testado nem prometido).
- Leitura de GPU e de temperatura por padrão (ver seção 6.4).
- Sincronizar arquivos ou texto formatado (RTF/HTML) da área de transferência. O padrão é **texto simples**; **imagens** só pelo sub-recurso opt-in da seção 5.5.
- Enviar a área de transferência do celular para o Mac.
- Teclado de digitação completo: o teclado do app é um **painel de colagem**; o usuário mantém o teclado habitual (Gboard etc.) para digitar.

---

## 2. Arquitetura

```
┌────────────────────────┐        Wi-Fi / Tailscale        ┌──────────────────────┐
│  MacBook (agente)      │◄───────────────────────────────►│  Celular Android     │
│                        │   REST  (snapshot, info, etc.)   │                      │
│  psutil ─► coletor     │   WebSocket (stream em tempo     │  App Compose         │
│            │           │   real, a cada 1 s)              │  (ou navegador em    │
│            ▼           │                                  │   http://IP:8765)    │
│   buffer circular      │                                  └──────────────────────┘
│   (histórico 1 h)      │
│            ▼           │
│   FastAPI + uvicorn    │
│   mDNS (Bonjour)       │
└────────────────────────┘
```

**Fluxo principal:**
1. O agente inicia, gera (na primeira vez) um token de acesso e imprime um **QR code** no terminal.
2. O app Android escaneia o QR code e guarda endereço + token.
3. O app abre um WebSocket autenticado e recebe uma amostra por segundo.
4. O agente guarda as amostras em um buffer circular para o app desenhar o histórico.

---

## 3. Decisões técnicas já tomadas

Não reavalie estas decisões.

| Tema | Decisão |
|------|---------|
| Porta padrão do agente | `8765` (configurável) |
| Endereço de escuta | `0.0.0.0` (todas as interfaces) |
| Intervalo de coleta | **1 s** só enquanto algum cliente WebSocket pedir atualizações em menos de 5 s; **5 s** nos demais casos, inclusive sem clientes (seção 7.10) |
| Formato dos dados | JSON, tempo em UTC no formato ISO 8601, tamanhos em **bytes** (a formatação é feita pelo cliente) |
| Autenticação | **Token por dispositivo** (Bearer), obtido por **pareamento com código de uso único** (seções 7.11 e 8.8); o agente guarda só o hash dos tokens; comparação em tempo constante |
| Transporte | HTTP/WS sem TLS na rede local (ver seção 9 sobre HTTP em texto claro no Android) |
| Histórico | Apenas em memória no agente (última 1 hora a 1 amostra/s = 3600 amostras). Reiniciar o agente zera o histórico |
| Persistência no app | `DataStore` (preferências) para dispositivos pareados, limites de alerta e opções |
| Arquitetura do app | MVVM + `StateFlow` + Repository, sem framework de injeção (injeção manual por `AppContainer`) |
| Gráficos no app | Desenhados com `Canvas` do Compose, sem biblioteca de gráficos |
| Gerenciador de pacotes Python | `pip` + `venv` |
| Idioma da interface | pt-BR, texto em `strings.xml` (Android) e em constantes no JS (web) |
| Tema | Claro, escuro e automático (segue o sistema) |
| Python do agente | **Python 3.13** (preferido: `/opt/homebrew/bin/python3.13`); nunca o `/usr/bin/python3` (3.9) nem o 3.14 (seção 3.1) |
| Aparelho-alvo | **Amazon Fire HD 8, Fire OS 7.3.3.1 (Android 9, API 28), sem Google Play Services**, como painel dedicado (seções 10.11 e 10.12) |
| Energia no tablet | Tela apagada ou escura sempre que possível, nenhuma rede com a tela apagada, atualização lenta com **janela agregada** (média e pico) para não perder picos (seções 7.10 e 10.11) |
| Área de transferência | Recurso **opt-in** (desligado por padrão, ligado só no Mac), somente texto, histórico em memória no agente, filtros de privacidade (seção 8.7). No Android é entregue por um **teclado de colagem** (`InputMethodService`), a única forma de colar em qualquer caixa de texto de qualquer app |

### 3.1 Ambiente real do usuário (levantado por diagnóstico em 20/12/2026)

Estes dados vieram do script `diagnostico-mac.sh`, rodado no Mac do usuário. **Não adivinhe versões nem caminhos: use o que está aqui.**

**Mac (desenvolvimento e execução do agente)**

| Item | Valor encontrado |
|------|------------------|
| Máquina | MacBook Air (`MacBookAir10,1`), Apple M1, 8 núcleos (4 de desempenho e 4 de eficiência), 16 GB de RAM |
| Sistema | macOS 27.2.1 (build 26B131), arm64 nativo, sem Rosetta |
| Shell e terminal | zsh no Terminal.app; `uid` 501 |
| Xcode e git | Xcode completo em `/Applications/Xcode.app` (com as Ferramentas de Linha de Comando); git 2.54.0 (Apple Git) |
| Homebrew | 7.0.14 em `/opt/homebrew`; pacotes relevantes: `python@3.13` (3.13.5), `python@3.14` (3.14.0_1) e `android-platform-tools` (adb 37.0.1) |
| Pythons | Homebrew 3.13.5 e 3.14.0; python.org 3.13.5 em `/Library/Frameworks/Python.framework/Versions/3.13` (é o `python3` do `PATH`, com OpenSSL 3.0.16); Xcode 3.9.6 em `/usr/bin/python3` |
| `uv`, `pipx`, `pyenv`, `conda` | Não instalados |
| `PATH` | `~/.local/bin` é o primeiro diretório (bom lugar para o atalho `painelmac`) |
| Java | JDK 17.0.7 (Oracle) em `/Library/Java/JavaVirtualMachines/jdk-17.jdk` |
| Android Studio e Android SDK | **Não instalados** (`ANDROID_HOME` indefinido; `~/Library/Android/sdk` não existe) |
| adb | `/opt/homebrew/bin/adb` (versão 37.0.1) |
| Rede | Wi-Fi em `en0`; IP local na faixa da rede doméstica (pode mudar; nunca gravar em código); o nome `.local` do Mac é o `LocalHostName` dele (ex.: `nome-do-mac.local`); porta 8765 livre |
| Firewall do macOS | **Ligado** (bloquear tudo: desligado; modo furtivo: desligado) |
| Tailscale | Não instalado |
| Energia | Na tomada: nunca dorme (`sleep 0`), a tela apaga em 10 min, `womp 1`. Na bateria: dorme em 1 min, modo de pouca energia ligado, `womp 0` |
| Bateria do Mac | 80%, na tomada e **sem carregar** no momento do diagnóstico |
| Disco | Volume de dados `/System/Volumes/Data`: 460 GiB, 385 GiB usados (89%), 48 GiB livres. O `/` é o volume de sistema, selado e somente leitura |
| Outros volumes | `/Volumes/Recovery` e volumes do simulador em `/Library/Developer/CoreSimulator/Volumes/` (todos com `nobrowse`) |

**Tablet (aparelho-alvo do painel)**

| Item | Valor |
|------|-------|
| Aparelho | Amazon Fire HD 8 (geração não informada; o layout deve ser adaptável) |
| Sistema | Fire OS 7.3.3.1, que corresponde ao Android 9 (API 28) |
| Serviços Google | Sem Google Play Services e sem Play Store |
| Instalação do app | APK instalado manualmente ("Apps de fontes desconhecidas") ou por ADB |
| Uso | Painel dedicado, com economia máxima de bateria (seção 10.11) |

**Decisões derivadas (obrigatórias)**

1. **Python 3.13.** `pyproject.toml` com `requires-python = ">=3.11,<3.14"`. O `install.sh` escolhe o interpretador pela ordem da seção 6.9, recusa o `/usr/bin/python3` (3.9) e evita o 3.14, recente demais para garantir as rodas (pacotes pré-compilados) de `pyobjc` e `psutil`; reavaliar quando o projeto for atualizado.
2. **O disco principal é `/System/Volumes/Data`.** Esse volume tem a marca `nobrowse` no Mac do usuário, então o filtro de volumes precisa abrir **exceção** para ele (seção 6.3).
3. **O app Android é compilado no GitHub Actions** (os runners do GitHub já trazem JDK e Android SDK). Não é necessário, e não deve ser instalado, Android SDK, Android Studio nem emulador no Mac. Localmente o usuário só precisa do Python do agente.
4. **JDK 17.0.7 atende ao mínimo**, mas é antigo (2023). O AGP 8.x e o 9.x exigem JDK 17 ou superior. Recomendar um JDK 17 mais recente (por exemplo, Temurin) ou o JDK que acompanha o Android Studio, e apontar o `JAVA_HOME` com `/usr/libexec/java_home -v 17`. Usar o **AGP estável mais recente**. O AGP 9.0 exige Gradle 9.1 ou superior, JDK 17 e Kotlin Gradle plugin 2.2.10 ou superior, e suporta até a API 36.1. Se alguma biblioteca for incompatível com o AGP 9, usar o AGP 8.13.x e registrar em `docs/DECISOES.md`.
5. **O firewall está ligado.** Na primeira execução o macOS pergunta se o Python pode aceitar conexões de entrada. O README deve explicar esse pedido e a alternativa por linha de comando com `socketfilterfw` (explicando `--add` e `--unblockapp`), avisando que exige `sudo` e que o **caminho real** do Python deve ser conferido antes (`python -c "import os, sys; print(os.path.realpath(sys.executable))"`).
6. **Energia do Mac:** na bateria ele dorme em 1 minuto e o agente deixa de responder. Por isso o alerta "Mac inacessível" vem desligado por padrão e o app mostra "pode estar em repouso" (seções 8.4 e 10.11). O agente **não** altera configurações de energia.
7. **Bateria do Mac:** o `psutil` não distingue "carregando" de "na tomada sem carregar", e o Mac do usuário fica nesse estado. O rótulo correto é "Na tomada" (seção 8.1).
8. **Disco em 89%:** o alerta padrão de disco (90%) vai disparar em breve. Manter o padrão e avisar no README.
9. **Privacidade da área de transferência no macOS:** ver a regra da seção 6.10. O comportamento no macOS 27.2.1 **não foi verificado**; a Fase 4B inclui um teste manual no Mac real.
10. **Atalho `painelmac`:** o `install.sh` cria `~/.local/bin/painelmac` (que já está no `PATH`), depois de conferir com `echo $PATH` e `ls` que o diretório existe.
11. **Rede:** o IP muda. Priorizar o nome `.local` do Mac (ex.: `nome-do-mac.local`) no pareamento manual e recomendar reservar o IP no roteador.

---

## 4. Estrutura de pastas do repositório

```
painel-mac/
├── README.md
├── LICENSE                      # MIT
├── CHANGELOG.md                 # Keep a Changelog + SemVer
├── .github/workflows/ci.yml     # integração contínua (seção 17)
├── contracts/                   # JSONs de exemplo compartilhados por agente e app (seção 17)
├── .gitignore
├── docs/
│   ├── DECISOES.md              # decisões tomadas pela IA fora desta spec
│   ├── API.md                   # contrato da API (gerado a partir da seção 7)
│   ├── SEGURANCA.md
│   └── AMBIENTE.md              # ambiente real do usuário e preparação (seções 3.1 e 17.11)
├── agent/                       # Agente do Mac
│   ├── requirements.txt
│   ├── requirements-dev.txt
│   ├── pyproject.toml
│   ├── painelmac/
│   │   ├── __init__.py
│   │   ├── __main__.py          # ponto de entrada: python -m painelmac
│   │   ├── config.py            # leitura/escrita da configuração e do token
│   │   ├── collector.py         # leitura das métricas (psutil)
│   │   ├── history.py           # buffer circular
│   │   ├── models.py            # modelos Pydantic das respostas
│   │   ├── security.py          # validação dos tokens dos dispositivos e limite de tentativas
│   │   ├── devices.py           # dispositivos pareados e códigos de pareamento (seção 8.8)
│   │   ├── tls.py               # HTTPS opcional (seção 9.1)
│   │   ├── demo.py              # modo --demo com dados fictícios (seção 17)
│   │   ├── server.py            # app FastAPI, rotas REST e WebSocket
│   │   ├── discovery.py         # anúncio mDNS/Bonjour
│   │   ├── pairing.py           # geração do QR code
│   │   ├── clipboard.py         # monitor e histórico da área de transferência (opt-in)
│   │   └── web/                 # painel web estático
│   │       ├── index.html
│   │       ├── app.js
│   │       └── style.css
│   ├── scripts/
│   │   ├── install.sh           # cria venv, instala dependências, instala launchd
│   │   ├── uninstall.sh
│   │   └── com.painelmac.agent.plist.template
│   └── tests/
│       ├── test_collector.py
│       ├── test_history.py
│       ├── test_security.py
│       ├── test_api.py
│       ├── test_clipboard.py
│       ├── test_devices.py
│       └── test_aggregate.py
└── android/                     # Aplicativo Android
    ├── settings.gradle.kts
    ├── build.gradle.kts
    ├── gradle/libs.versions.toml
    └── app/
        ├── build.gradle.kts
        └── src/
            ├── main/
            │   ├── AndroidManifest.xml
            │   ├── res/ (strings.xml, themes, xml/network_security_config.xml, xml/method.xml, ícones)
            │   └── java/br/dev/painelmac/
            │       ├── MainActivity.kt
            │       ├── PainelMacApp.kt          # Application + AppContainer
            │       ├── data/
            │       │   ├── model/               # DTOs (kotlinx.serialization)
            │       │   ├── remote/              # ApiClient (OkHttp), StatsSocket (WebSocket)
            │       │   ├── local/               # SettingsStore (DataStore)
            │       │   └── repository/          # MacRepository
            │       ├── domain/
            │       │   ├── AlertEngine.kt       # regras de alerta (puro, testável)
            │       │   └── Formatters.kt        # bytes, tempo, porcentagem
            │       ├── service/
            │       │   └── MonitorService.kt    # serviço em primeiro plano (opcional)
            │       ├── notification/
            │       │   └── AlertNotifier.kt
            │       ├── clipboard/           # filtros, histórico do celular (criptografado), cliente do histórico do Mac
            │       ├── ime/                 # PainelMacInputMethodService (teclado de colagem)
            │       ├── power/               # perfis de energia, modo de exibição e agendador de atualização (seção 10.11)
            │       ├── diagnostics/         # tela e coleta de diagnóstico (seção 17)
            │       └── ui/
            │           ├── navigation/
            │           ├── theme/
            │           ├── components/          # Gauge, LineChart, MetricCard, StatusChip
            │           ├── devices/             # lista, pareamento por QR, adicionar manual
            │           ├── dashboard/           # tela principal
            │           ├── detail/              # detalhe de CPU, memória, disco, rede
            │           ├── processes/           # top processos
            │           └── settings/            # configurações e alertas
            └── test/                            # testes unitários
```

---

## 5. Requisitos funcionais

### 5.1 Agente do Mac

| ID | Requisito |
|----|-----------|
| AG-01 | Coletar a cada intervalo configurado: CPU, memória, swap, disco, rede, bateria, uptime |
| AG-02 | Expor um **snapshot** atual via `GET /api/v1/stats` |
| AG-03 | Expor um **stream** em tempo real via WebSocket `/api/v1/ws/stats` |
| AG-04 | Expor informações **estáticas** do Mac via `GET /api/v1/info` (modelo do chip, núcleos, RAM total, versão do macOS, nome da máquina) |
| AG-05 | Expor o **histórico** recente via `GET /api/v1/history` |
| AG-06 | Expor os **maiores processos** por CPU e por memória via `GET /api/v1/processes` |
| AG-07 | Exigir token em todas as rotas, exceto `GET /api/v1/health` e o painel web estático |
| AG-08 | Guardar **somente o hash (SHA-256)** dos tokens dos dispositivos em `~/.painel-mac/devices.json` (permissão `600`); o token em texto claro só existe no dispositivo pareado (seção 8.8) |
| AG-09 | `painelmac pair` mostra no terminal o endereço (IP local + porta), um **código de pareamento de uso único** (8 caracteres, válido por 5 minutos) e o **QR code** com esse código |
| AG-10 | Anunciar-se na rede via mDNS (`_painelmac._tcp.local.`) para descoberta automática |
| AG-11 | Servir o painel web em `/` |
| AG-12 | Rodar como serviço em segundo plano e iniciar com o login, via `launchd` |
| AG-13 | Subcomandos de linha de comando: `run`, `pair`, `devices` (listar e revogar), `clipboard` (seção 6.10), `status`, `diagnose` e a opção `--demo` (seção 17) |
| AG-14 | Registrar logs com rotação (arquivo + terminal) |
| AG-15 | Encerrar de forma limpa (fechar WebSockets, parar coletor) ao receber `SIGINT`/`SIGTERM` |

### 5.2 Painel web

| ID | Requisito |
|----|-----------|
| WB-01 | Abrir em `http://IP:8765/` no navegador do celular |
| WB-02 | Na primeira abertura, pedir o **código de pareamento** (8 caracteres), trocá-lo por um token com `POST /api/v1/pair` e guardar o token no `localStorage`. Se qualquer resposta vier com `401`, apagar o token e voltar à tela de pareamento |
| WB-03 | Mostrar medidores de CPU, memória, disco e bateria e um gráfico de histórico de CPU e memória |
| WB-04 | Atualizar via WebSocket; reconectar sozinho com espera crescente (1 s, 2 s, 4 s, até 15 s) |
| WB-05 | Layout responsivo, pensado primeiro para tela de celular (largura a partir de 320 px) |
| WB-06 | Tema claro/escuro automático (`prefers-color-scheme`) |
| WB-07 | Mostrar estado de conexão (conectado, reconectando, token inválido) |
| WB-08 | Seção **"Área de transferência"**: lista de itens (prévia, app de origem, tempo relativo) com botões **Copiar** e **Apagar**. Como o painel roda em HTTP, `navigator.clipboard` costuma estar bloqueado; usar `navigator.clipboard.writeText` quando disponível e, senão, a alternativa com `<textarea>` + `document.execCommand('copy')`. A seção fica **oculta** se `features.clipboard != "on"` |

### 5.3 Aplicativo Android

| ID | Requisito |
|----|-----------|
| AP-01 | **Pareamento por QR code**: escanear o QR do agente (traz endereço, porta, nome e um **código de uso único**), trocar o código por um token do dispositivo e salvar nome, endereço, porta e token |
| AP-02 | **Pareamento manual**: formulário com nome, endereço (IP ou nome `.local`), porta e **código de pareamento** (8 caracteres) ou token (43 caracteres) |
| AP-03 | **Descoberta automática** na rede via mDNS (`NsdManager`), listando Macs encontrados; ao tocar, pedir só o token (ou escanear QR) |
| AP-04 | Suporte a **vários Macs** pareados, com lista, renomear, remover e definir um como padrão |
| AP-05 | **Painel principal**: medidores de CPU, memória, disco, bateria e cards de rede (envio/recebimento), uptime e swap |
| AP-06 | **Telas de detalhe**: CPU (por núcleo, load average), Memória (usada/disponível/swap), Disco (por volume), Rede (subida/descida) — cada uma com gráfico de histórico |
| AP-07 | **Gráficos de histórico** com seletor de janela: 1 min, 5 min, 15 min, 1 h |
| AP-08 | **Top processos** por CPU e por memória, com alternância e busca por nome |
| AP-09 | **Alertas** locais por notificação, com limites configuráveis (seção 8) |
| AP-10 | **Serviço em primeiro plano** opcional para manter o monitoramento e os alertas com o app fechado |
| AP-11 | **Reconexão automática** com espera crescente; indicador claro de estado (Conectado, Conectando, Sem conexão, Token inválido) |
| AP-12 | **Widget** de tela inicial (Glance) com CPU, memória e disco do Mac padrão, atualizado a cada 15 minutos. **Opcional:** o aparelho-alvo (Fire OS 7) pode não oferecer widgets; o widget não pode atrapalhar a compilação nem os testes |
| AP-13 | **Configurações**: intervalo de atualização, tema, unidades (bytes em base 1024 ou 1000), manter tela ligada no painel, limites dos alertas |
| AP-14 | Tratamento de erros com mensagens em português e botão "Tentar novamente" |
| AP-15 | Funcionar em modo retrato e paisagem |
| AP-16 | Suportar Android 8.0 (API 26) ou superior |
| AP-17 | **Modo painel dedicado** (tela cheia, paisagem fixa, painel único, abre ao ligar o tablet), seção 10.11 |
| AP-18 | **Perfis de energia** automáticos pela bateria do tablet, com brilho, intervalo de atualização e rede adaptados, seção 10.11 |
| AP-19 | Funcionar no **Fire OS 7.3.3.1** (Android 9, API 28) **sem Google Play Services**, seção 10.12 |
| AP-20 | **Tela de diagnóstico** (versões, latência, estado da conexão e log de depuração exportável sem dados sensíveis), seção 17 |

### 5.4 Histórico da área de transferência (Mac → celular)

**Objetivo:** ao tocar em qualquer caixa de texto do Android, o usuário troca para o teclado **Painel Mac**, que mostra uma aba com o histórico do que foi copiado no Mac (e no próprio celular) e cola o item escolhido com um toque.

| ID | Requisito |
|----|-----------|
| CB-01 | O agente monitora a área de transferência do Mac (**somente texto**) e mantém um histórico em memória (seção 6.10) |
| CB-02 | O recurso vem **desligado por padrão** e só é ligado no Mac, com `painelmac clipboard on`. O app não consegue ligá-lo remotamente |
| CB-03 | Rotas REST e WebSocket do histórico conforme a seção 7.9 |
| CB-04 | O app Android inclui um **teclado (IME) "Painel Mac"** com painel de colagem (seção 10.10) |
| CB-05 | O painel tem as abas **Mac**, **Celular** e **Fixados**, e campo de **busca** |
| CB-06 | Tocar em um item **insere o texto** na caixa de texto em foco |
| CB-07 | Pressionar e segurar um item abre as ações: **fixar/desafixar**, **ver completo** e **excluir** |
| CB-08 | O histórico do celular é capturado enquanto o teclado Painel Mac estiver ativo (restrição do Android 10+, seção 8.7) |
| CB-09 | Filtros de privacidade: tipos marcados como confidenciais, apps ignorados, textos que parecem segredos e itens sensíveis do Android (seção 8.7) |
| CB-10 | O teclado **não cola em campos de senha** |
| CB-11 | Barra inferior do painel com **apagar (⌫)**, **espaço**, **Enter/ação** e **trocar de teclado** |
| CB-12 | Tela guiada no app para ativar e escolher o teclado e para conferir se o histórico está ligado no Mac |
| CB-13 | O painel web exibe a lista com botão **Copiar** (WB-08) |

### 5.5 Imagens na área de transferência (sub-recurso opt-in)

Estende o histórico de texto (5.4). Fica **desligado por padrão**, mesmo com o histórico de texto ligado, e só é ativado no Mac com `painelmac clipboard images on`. Imagens (capturas de tela, por exemplo) costumam ser ainda mais sensíveis que texto: o comando deve imprimir esse aviso.

| ID | Requisito |
|----|-----------|
| IM-01 | O agente captura imagens copiadas no Mac (tipos `public.png` ou `public.tiff`), converte para PNG e guarda **em memória** |
| IM-02 | Limites padrão (`clipboard.images` na configuração): 5 MB por imagem (1 a 20 MB), 10 imagens (1 a 30) e expiração em 6 h (1 a 48 h); o mais antigo sai primeiro |
| IM-03 | Cada imagem tem uma **miniatura JPEG** de até 256 px no maior lado, qualidade 70, gerada com Pillow |
| IM-04 | Valem os mesmos filtros de privacidade do texto (tipos confidenciais, apps ignorados) e as regras de log e de memória da seção 8.7 |
| IM-05 | API: itens com `kind = "image"`, `GET /api/v1/clipboard/{id}/thumbnail` e `GET /api/v1/clipboard/{id}/image` |
| IM-06 | A aba Mac do teclado mostra miniaturas; a busca ignora imagens |
| IM-07 | Tocar numa imagem: se o campo aceita imagens (`EditorInfoCompat.getContentMimeTypes` contém `image/png` ou `image/*`), inserir com `InputConnectionCompat.commitContent`, usando um URI de `FileProvider` com permissão de leitura temporária. Caso contrário, abrir as ações **Copiar para a área de transferência do celular** (`ClipData.newUri`) e **Compartilhar** (`Intent.ACTION_SEND`) |
| IM-08 | Sem permissões de armazenamento: nada é salvo na galeria (no Android 9 isso exigiria `WRITE_EXTERNAL_STORAGE`). Arquivos temporários ficam só em `cacheDir`, e são apagados após 10 minutos e ao encerrar o teclado |
| IM-09 | O painel web mostra as miniaturas e permite **baixar** a imagem (link com `download`); copiar imagem para a área de transferência do navegador não é exigido |
| IM-10 | Imagens **não** entram nos Fixados nem no histórico local do celular: só memória |

**Regras do agente**
- Se o tipo `public.file-url` estiver presente (cópia de arquivo no Finder), **ignorar**: a imagem nesse caso é só o ícone do arquivo.
- Conversão: TIFF para PNG com `NSBitmapImageRep` (`representationUsingType:properties:` com `NSBitmapImageFileTypePNG`). Se o PNG passar de `max_image_mb`, ignorar e registrar no log só o tamanho.
- Item na listagem: os mesmos campos do texto, com `kind: "image"`, `preview: ""`, `truncated: false` e mais `image: { "width": 1170, "height": 2532, "mime": "image/png", "thumb_bytes": 8123 }`.
- `GET /api/v1/clipboard/{id}/thumbnail` devolve `image/jpeg`; `GET /api/v1/clipboard/{id}/image` devolve `image/png`, com `Content-Length` e `Cache-Control: no-store`. Item inexistente ou de texto: `404 not_found`. Sub-recurso desligado: `409 images_disabled`.
- `/info` traz `features.clipboard_images` (`"off"`, `"on"` ou `"unavailable"`).
- `painelmac clipboard images on|off` (o `off` apaga as imagens da memória).
- Pior caso de memória: 10 imagens x 5 MB = 50 MB, mais as miniaturas. Documentar no README.

**Testes e aceite**
- `test_clipboard.py` ganha casos com leitor falso: PNG e TIFF, limites, miniatura de no máximo 256 px, ícone de arquivo ignorado, rotas, `409` quando desligado.
- Android: `ImageInsertTest` (decide entre `commitContent` e as ações) e `TempFileCleanerTest`.
- [ ] Copiar uma captura no Mac (com `Cmd+Ctrl+Shift+4`) faz a miniatura aparecer no teclado em até 2 s.
- [ ] Num app do aparelho que aceite imagens no teclado, tocar na miniatura cola a imagem; num app que não aceite, **Copiar** e **Compartilhar** funcionam.

---

## 6. Agente do Mac — detalhes de implementação

### 6.1 Dependências (`requirements.txt`)

Fixar versões estáveis atuais das bibliotecas:

- `psutil`
- `fastapi`
- `uvicorn[standard]`
- `pydantic` (v2)
- `zeroconf`
- `qrcode`
- `platformdir` ou `platformdirs`
- `pyobjc-framework-Cocoa` (acesso a `NSPasteboard` e `NSWorkspace`; usado só pelo histórico da área de transferência)
- `Pillow` (miniaturas das imagens da seção 5.5)
- `cryptography` (somente para o HTTPS opcional da seção 9.1)
- `websockets` (já vem com `uvicorn[standard]`)

Dev (`requirements-dev.txt`): `pytest`, `pytest-asyncio`, `httpx`, `ruff`.

`pyproject.toml`: `requires-python = ">=3.11,<3.14"` e o ponto de entrada `[project.scripts]` com `painelmac = "painelmac.__main__:main"`, para o comando `painelmac` existir depois de `pip install -e .` dentro do venv. O `install.sh` cria o atalho `~/.local/bin/painelmac` apontando para o venv (seção 6.9).

### 6.2 Configuração e token (`config.py`)

- Pasta de configuração: `~/.painel-mac/`
- Arquivo: `~/.painel-mac/config.json`, permissão `0600` (a pasta com `0700`)
- Conteúdo:

```json
{
  "port": 8765,
  "interval_seconds": 1.0,
  "idle_interval_seconds": 5.0,
  "history_seconds": 3600,
  "machine_name": "nome do host (socket.gethostname())",
  "enable_temperature": false,
  "clipboard": {
    "enabled": false,
    "max_items": 50,
    "max_item_kb": 100,
    "expire_hours": 24,
    "poll_ms": 500,
    "ignore_secret_like": true,
    "ignored_apps": [
      "com.1password.1password",
      "com.agilebits.onepassword7",
      "com.bitwarden.desktop",
      "org.keepassxc.keepassxc",
      "com.apple.keychainaccess",
      "com.apple.Passwords"
    ]
  }
}
```

- Na primeira execução: criar a pasta (`0700`) e o `config.json` com os padrões. Os dispositivos pareados ficam em `devices.json` (seção 8.8).
- `painelmac devices revoke --all`: revoga todos os dispositivos, que precisarão parear de novo.
- Variáveis de ambiente podem sobrescrever: `PAINELMAC_PORT`, `PAINELMAC_INTERVAL`.

### 6.3 Coletor (`collector.py`)

Uma classe `Collector` com o método `sample() -> Sample`. Regras:

- **CPU:** `psutil.cpu_percent(interval=None, percpu=True)`. Na inicialização, fazer uma chamada descartável para "aquecer" a medição (a primeira devolve 0.0). O total é a média dos núcleos. `load_avg` vem de `os.getloadavg()`.
- **Frequência da CPU:** `psutil.cpu_freq()` pode falhar ou devolver `None` em Apple Silicon. Tratar com `try/except` e devolver `null`.
- **Memória:** `psutil.virtual_memory()` (`total`, `used`, `available`, `percent`). Swap com `psutil.swap_memory()`.
- **Disco:** listar volumes com `psutil.disk_partitions(all=False)`. **Atenção a uma particularidade do macOS com APFS:** `disk_usage("/")` mede o volume de sistema somente leitura e mostra um "usado" muito menor que o real. O volume que representa o uso real do usuário é **`/System/Volumes/Data`**. Portanto:
  - O disco principal exibido é **sempre** `/System/Volumes/Data` quando existir, com `/` como alternativa. **Atenção:** no Mac do usuário esse volume tem a marca `nobrowse`, então a regra de ignorar `nobrowse` abaixo precisa abrir **exceção** para ele.
  - Ignorar pontos de montagem de sistema irrelevantes (`/System/Volumes/VM`, `/System/Volumes/Preboot`, `/System/Volumes/Update`, `/System/Volumes/xarts`, `/System/Volumes/iSCPreboot`, `/System/Volumes/Hardware`, `/private/var/vm`, e qualquer outro volume com `opts` contendo `nobrowse`, como `/Volumes/Recovery` e os volumes de `/Library/Developer/CoreSimulator/Volumes/`). O volume `/` (selado e somente leitura) só é listado se `/System/Volumes/Data` não existir.
  - Incluir discos externos montados em `/Volumes/*`.
- **Rede:** `psutil.net_io_counters()` (total) e cálculo de **taxa por segundo** pela diferença entre duas amostras dividida pelo tempo decorrido real (`time.monotonic()`). Nunca devolver taxa negativa (se o contador reiniciar, devolver 0).
- **Bateria:** `psutil.sensors_battery()`. Se devolver `None` (Mac de mesa), o campo `battery` é `null`. Campos: `percent`, `plugged` (bool), `secs_left` (ou `null` quando `psutil.POWER_TIME_UNKNOWN`/`POWER_TIME_UNLIMITED`).
- **Uptime:** `time.time() - psutil.boot_time()`.
- **Processos:** `psutil.process_iter(["pid", "name", "cpu_percent", "memory_info", "username"])`, tratando `NoSuchProcess` e `AccessDenied`. A porcentagem de CPU por processo deve ser calculada sobre os processos já "aquecidos" (manter o objeto `Process` entre chamadas) e dividida pelo número de núcleos lógicos para ficar em 0–100%. Cache de 2 s para não pesar.
- **Informações estáticas (`/info`):** nome da máquina, versão do macOS (`platform.mac_ver()`), arquitetura (`platform.machine()`), nome do chip (`sysctl -n machdep.cpu.brand_string` via `subprocess`, com `timeout=2`), modelo (`sysctl -n hw.model`), núcleos físicos e lógicos, RAM total, versão do agente.

### 6.4 Temperatura e GPU (opcional, desligado por padrão)

- `psutil.sensors_temperatures()` **não existe** em macOS; não usar.
- Se `enable_temperature` for `true`, o agente pode tentar `powermetrics --samplers smc -n 1` (exige `sudo`). Para não pedir senha o tempo todo, a documentação (`README.md`) deve explicar como criar uma regra em `/etc/sudoers.d/painelmac` permitindo **somente** esse comando sem senha, **e** deve mandar o usuário conferir o caminho com `which powermetrics` antes de editar.
- Se falhar ou estiver desligado, o campo `temperature` é `null` e a interface **esconde** o card (não mostra "N/A").
- GPU: fora de escopo.

### 6.5 Buffer de histórico (`history.py`)

- Classe `History` com `collections.deque`, com **remoção por idade** (descartar amostras mais velhas que `history_seconds`) e limite rígido de 3600 amostras. Como o intervalo de coleta varia (1 s ou 5 s, seção 7.10), **não** calcular o tamanho por `maxlen`.
- Cada item guarda um conjunto **reduzido** de métricas para economizar memória: `ts`, `cpu`, `mem`, `swap`, `disk`, `net_up`, `net_down`, `battery`.
- Método `slice(seconds, max_points)`: devolve os últimos `seconds` segundos, **reamostrados por média** em, no máximo, `max_points` pontos (padrão 120), para o gráfico do celular não receber 3600 pontos à toa.
- Thread-safe (usar `threading.Lock`, pois o coletor roda em tarefa própria).

### 6.6 Servidor (`server.py`)

- FastAPI com `lifespan` que inicia o coletor (tarefa `asyncio` que chama `sample()` em `run_in_executor` a cada intervalo) e o anúncio mDNS.
- Estado compartilhado: última amostra, histórico, conjunto de WebSockets conectados.
- Ao chegar uma amostra nova, enviar a todos os WebSockets (se um envio falhar, remover aquele cliente sem derrubar os outros).
- Limite de **5 conexões WebSocket simultâneas**; a sexta recebe fechamento com código `1013`.
- Servir `web/` como arquivos estáticos em `/`.
- Cabeçalhos: `Cache-Control: no-store` nas rotas da API.

### 6.7 Descoberta (`discovery.py`)

- Registrar um serviço `_painelmac._tcp.local.` com `zeroconf`, nome `"{machine_name} (Painel Mac)"`, porta configurada.
- Propriedades TXT: `v=1`, `name=<machine_name>`, `auth=token`. **Nunca** colocar o token no anúncio.
- Se o mDNS falhar, registrar aviso no log e continuar sem ele (não é fatal).

### 6.8 Pareamento (`pairing.py`)

O QR code contém uma URL de esquema próprio:

```
painelmac://pair?host=192.168.1.50&port=8765&code=K7P4-9QXM&name=<NOME_URLENCODED>
```

- O IP local é descoberto abrindo um socket UDP para `10.255.255.255` (sem enviar dados) e lendo `getsockname()`, com alternativa `127.0.0.1`.
- Imprimir o QR no terminal em ASCII (`qrcode.QRCode.print_ascii(invert=True)`), além da URL em texto e do **código de pareamento**, com a validade. A URL com `code=` só serve uma vez e por 5 minutos; nada que valha para sempre é impresso. Com o HTTPS ligado (seção 9.1), acrescentar `&tls=1&fp=<SHA256_DO_CERTIFICADO>`.
- O app deve aceitar também o endereço `.local` do Mac (`hostname.local`) quando o usuário o digitar manualmente.

### 6.9 Serviço em segundo plano (`scripts/`)

`install.sh` deve, nesta ordem:
1. Escolher o Python, **nesta ordem**, usando o primeiro que existir e tiver versão ≥ 3.11 e < 3.14: a variável `PAINELMAC_PYTHON`; `/opt/homebrew/bin/python3.13`; `/Library/Frameworks/Python.framework/Versions/3.13/bin/python3.13`; o `python3` do `PATH`. **Recusar sempre** o `/usr/bin/python3` (3.9, do Xcode) e o Python 3.14. Mostrar o caminho e a versão escolhidos. Se nenhum servir, parar com mensagem clara e, **antes de sugerir qualquer instalação**, imprimir `which -a python3` e `brew list --versions | grep python` para o usuário conferir; só então sugerir `brew install python@3.13`. Explicar cada comando e cada opção usada.
2. Criar o `venv` em `agent/.venv` e instalar `requirements.txt`.
3. Gerar o `plist` a partir do template, preenchendo os **caminhos absolutos** (do `python` do venv e da pasta do projeto).
4. Copiar para `~/Library/LaunchAgents/com.painelmac.agent.plist`.
5. Carregar com `launchctl bootstrap gui/$(id -u) <plist>` e confirmar com `launchctl print`.
6. Criar o atalho `~/.local/bin/painelmac` (conferindo antes, com `echo $PATH` e `ls`, que o diretório existe e está no `PATH`) e rodar `painelmac pair` para imprimir o código e o QR code de pareamento.
7. Avisar sobre o firewall: a primeira conexão pode exibir o pedido de permissão para o Python (seção 3.1, item 5).

`uninstall.sh`: `launchctl bootout`, remover o `plist`. Não apagar `~/.painel-mac/` sem perguntar.

Logs do serviço em `~/Library/Logs/painel-mac/agent.log` (rotação: 5 arquivos de 1 MB).

**Aviso para o README:** na primeira execução, o macOS pode exibir "Deseja permitir que o Python aceite conexões de rede de entrada?". É preciso clicar em **Permitir**.

### 6.10 Histórico da área de transferência (`clipboard.py`)

Só funciona se `clipboard.enabled` for `true`. Com o recurso desligado, **nenhuma leitura da área de transferência é feita** e o monitor nem é iniciado.

**Leitura:**
- Usar `pyobjc` (`AppKit.NSPasteboard.generalPasteboard()`). Consultar `changeCount()` a cada `poll_ms` (padrão 500 ms) em uma **thread própria** (não bloquear o loop do `asyncio`). Só ler o conteúdo quando o `changeCount` mudar.
- Isolar o acesso ao macOS atrás de uma interface (`PasteboardReader`) com métodos `change_count()`, `types()`, `read_text()` e `frontmost_app()`. Assim os testes usam um leitor falso, sem depender do macOS.
- O app em primeiro plano vem de `NSWorkspace.sharedWorkspace().frontmostApplication()` (`localizedName()` e `bundleIdentifier()`). É uma aproximação: o app que copiou pode não ser o que está na frente. Campo `source_app` opcional (`null` se não for possível).
- **Privacidade de leitura no macOS:** a partir do macOS 15.4 existe o recurso *Pasteboard Privacy*: o sistema pode mostrar um alerta quando um programa lê a área de transferência sem ação do usuário, e o `NSPasteboard` ganhou a propriedade `accessBehavior` (`default`, `ask`, `alwaysAllow`, `alwaysDeny`). O comportamento no macOS 27.2.1 do usuário **não foi verificado**. Por isso: consultar `accessBehavior` quando a propriedade existir e expor o valor em `/info` como `clipboard_access` (`"unknown"` se a propriedade não existir); consultar só `changeCount()` e `types()` antes de ler o conteúdo; tratar `alwaysDeny` como indisponível. O README deve explicar como liberar o acesso nos Ajustes do Sistema (o próprio alerta aponta o painel). Se a leitura falhar ou vier sempre vazia, registrar **um** aviso no log (sem conteúdo) e expor `features.clipboard = "unavailable"` em `/info`.

**O que entra no histórico (todas as condições):**
1. O tipo `public.utf8-plain-text` (texto) está presente. Imagens só são tratadas se o sub-recurso da seção 5.5 estiver ligado; arquivos e outros tipos são ignorados.
2. Nenhum dos tipos de marcação de privacidade está presente: `org.nspasteboard.ConcealedType`, `org.nspasteboard.TransientType`, `org.nspasteboard.AutoGeneratedType`.
3. O texto, depois de `strip()`, não está vazio.
4. O tamanho em bytes (UTF-8) não passa de `max_item_kb`. Maior que isso: ignorar e registrar no log só o tamanho.
5. O app de origem não está em `ignored_apps`.
6. Se `ignore_secret_like` for `true`, o texto **não parece um segredo** (seção 8.7, regra 5).

**Estrutura de cada item:** `id` (inteiro crescente, nunca reaproveitado), `ts` (UTC), `kind` (`text`, `url` ou `email`), `text` (completo, só em memória), `size` (bytes UTF-8), `source_app`.
- `kind`: `url` se casar com `^https?://\S+$`; `email` se casar com um padrão simples de e-mail e não tiver espaços; senão `text`.
- `preview` (nas listagens): os primeiros 200 caracteres, com quebras de linha trocadas por espaço; `truncated = true` quando o texto tiver mais de 200 caracteres.

**Regras do histórico:**
- Duplicata (mesmo texto): **remover o item antigo e inserir novo** no topo, com novo `id` e novo `ts`.
- Ao passar de `max_items`, descartar o mais antigo primeiro (FIFO).
- A cada 60 s, remover itens mais velhos que `expire_hours`.
- **Somente memória:** nada é gravado em disco. Reiniciar o agente limpa tudo.
- **Nunca** registrar o conteúdo em log. Registrar apenas contagens e tamanhos.
- Thread-safe, com notificação para os WebSockets do histórico a cada inclusão, remoção ou limpeza.

**Linha de comando:**
- `painelmac clipboard on`: grava `enabled = true` na configuração e imprime um **aviso claro** de que o conteúdo copiado (inclusive senhas copiadas à mão) passará a ficar acessível, na rede local, para quem tiver o token. Mostrar como reiniciar o serviço (`launchctl kickstart -k gui/$(id -u)/com.painelmac.agent`) e explicar cada parte desse comando.
- `painelmac clipboard off`: desliga e **apaga** o histórico em memória (reiniciando o serviço).
- `painelmac clipboard status`: mostra ligado/desligado, quantidade de itens e as configurações.
- `painelmac clipboard clear`: apaga o histórico em memória do agente em execução (via `DELETE /api/v1/clipboard`).

---

## 7. Contrato da API (v1)

Base: `http://<host>:8765`. Autenticação: cabeçalho `Authorization: Bearer <token>`. No WebSocket, o token vai na query string `?token=<token>` (porque navegadores não permitem cabeçalhos customizados em WebSocket). O `<token>` é o **token do dispositivo**, obtido em `POST /api/v1/pair` (seção 7.11). `GET /api/v1/health` e `POST /api/v1/pair` são as únicas rotas sem token.

### 7.1 `GET /api/v1/health` (público)

```json
{ "status": "ok", "version": "1.0.0", "name": "MacBook-do-Sandro" }
```

### 7.2 `GET /api/v1/info`

```json
{
  "machine_name": "MacBook-Air",
  "os": "macOS 14.5",
  "arch": "arm64",
  "chip": "Apple M1",
  "model": "MacBookAir10,1",
  "cores_physical": 8,
  "cores_logical": 8,
  "memory_total": 8589934592,
  "agent_version": "1.0.0",
  "api_version": 1,
  "interval_seconds": 1.0,
  "features": { "temperature": false, "battery": true, "clipboard": "off", "clipboard_images": "off" },
  "clipboard_access": "unknown"
}
```

### 7.3 `GET /api/v1/stats`

```json
{
  "timestamp": "2026-12-20T15:04:05.123Z",
  "cpu": {
    "percent": 23.4,
    "per_core": [30.1, 12.0, 45.5, 8.0, 20.0, 18.2, 25.0, 28.9],
    "load_avg": [2.1, 1.8, 1.5],
    "freq_mhz": null
  },
  "memory": {
    "total": 8589934592,
    "used": 5368709120,
    "available": 3221225472,
    "percent": 62.5,
    "swap_total": 2147483648,
    "swap_used": 536870912,
    "swap_percent": 25.0
  },
  "disks": [
    {
      "mount": "/System/Volumes/Data",
      "label": "Macintosh HD",
      "total": 250685575168,
      "used": 180000000000,
      "free": 70685575168,
      "percent": 71.8,
      "primary": true
    }
  ],
  "network": {
    "bytes_sent": 123456789,
    "bytes_recv": 987654321,
    "upload_bps": 12345.0,
    "download_bps": 543210.0
  },
  "battery": { "percent": 87, "plugged": false, "secs_left": 14400 },
  "temperature": null,
  "uptime_seconds": 345600
}
```

Campos que podem ser `null`: `cpu.freq_mhz`, `battery` (inteiro), `battery.secs_left`, `temperature`. A resposta pode trazer também `aggregate` (seção 7.10), e `/info` traz `api_version`.

### 7.4 `GET /api/v1/history?seconds=300&max_points=120`

- `seconds`: 10 a 3600 (padrão 300). `max_points`: 10 a 600 (padrão 120). Fora da faixa → `422`.

```json
{
  "interval_seconds": 2.5,
  "points": [
    { "ts": "2026-12-20T15:00:00Z", "cpu": 20.1, "mem": 61.0, "swap": 25.0,
      "disk": 71.8, "net_up": 1200.0, "net_down": 50000.0, "battery": 87 }
  ]
}
```

### 7.5 `GET /api/v1/processes?sort=cpu&limit=15`

- `sort`: `cpu` ou `memory` (padrão `cpu`). `limit`: 1 a 50 (padrão 15).

```json
{
  "timestamp": "2026-12-20T15:04:05Z",
  "processes": [
    { "pid": 412, "name": "Google Chrome Helper", "cpu_percent": 14.2,
      "memory_bytes": 612368384, "memory_percent": 7.1, "user": "sandro" }
  ]
}
```

### 7.6 `WS /api/v1/ws/stats?token=<token>`

- Ao conectar, o servidor envia imediatamente a última amostra e depois uma mensagem a cada intervalo.
- Mensagem: `{ "type": "stats", "data": { ...mesmo objeto de /stats... } }`.
- A cada 20 s o servidor envia `{ "type": "ping" }`; o cliente pode ignorar. Se não houver envio com sucesso em 60 s, o servidor encerra a conexão.
- Token inválido: o servidor aceita o handshake e fecha com código `4401` e motivo `invalid_token` (assim o cliente consegue distinguir de uma falha de rede). Excesso de conexões: `1013`.

### 7.7 Erros (formato único)

```json
{ "error": { "code": "unauthorized", "message": "Token inválido ou ausente." } }
```

Códigos: `unauthorized` (401), `validation_error` (422), `rate_limited` (429), `internal_error` (500).

### 7.8 Limite de tentativas

Após **10 tokens inválidos em 1 minuto** vindos do mesmo IP, responder `429` a esse IP por 5 minutos. Contador em memória.

### 7.9 Histórico da área de transferência

`features.clipboard` em `/info` assume `"off"` (desligado), `"on"` (ligado) ou `"unavailable"` (ligado, mas o macOS impediu a leitura).

Com o recurso desligado, todas as rotas abaixo respondem `409` com o erro `clipboard_disabled` ("Histórico da área de transferência desativado no Mac."). Itens inexistentes respondem `404` com o erro `not_found`. Acrescentar esses dois códigos à lista da seção 7.7.

**`GET /api/v1/clipboard?limit=50&since_id=0`**
- `limit`: 1 a 200 (padrão 50). `since_id`: devolve só itens com `id` maior que o valor (padrão 0). Mais recentes primeiro.

```json
{
  "enabled": true,
  "items": [
    {
      "id": 128,
      "ts": "2026-12-20T15:04:05Z",
      "kind": "url",
      "preview": "https://exemplo.com/artigo",
      "size": 26,
      "truncated": false,
      "source_app": "Safari"
    }
  ]
}
```

**`GET /api/v1/clipboard/{id}`** devolve o item completo:

```json
{ "id": 128, "ts": "2026-12-20T15:04:05Z", "kind": "url",
  "text": "https://exemplo.com/artigo", "size": 26, "source_app": "Safari" }
```

**`DELETE /api/v1/clipboard/{id}`** remove um item (`204`). **`DELETE /api/v1/clipboard`** limpa todo o histórico (`204`). As duas rotas só afetam o histórico em memória do agente, **nunca** a área de transferência do Mac.

**`WS /api/v1/ws/clipboard?token=<token>`** envia, nesta ordem de ocorrência:
- `{ "type": "clipboard_item", "data": { ...item no formato da listagem... } }` a cada novo item;
- `{ "type": "clipboard_removed", "data": { "id": 128 } }`;
- `{ "type": "clipboard_cleared" }`;
- `{ "type": "ping" }` a cada 20 s.

Códigos de fechamento: os mesmos da seção 7.6, mais `4409` com motivo `clipboard_disabled`. As conexões deste WebSocket entram na **mesma contagem de 5 conexões simultâneas** do `/ws/stats`.

### 7.10 Ritmo por cliente, janela agregada e coleta adaptativa

**Coleta adaptativa (agente).** O intervalo efetivo de coleta é **1 s** enquanto houver algum cliente WebSocket com `interval_ms` abaixo de 5000, e **5 s** (`idle_interval_seconds`) nos demais casos, inclusive sem nenhum cliente. O histórico (seção 6.5) guarda o que foi coletado, com densidade variável.

**Ritmo por cliente.** `WS /api/v1/ws/stats?token=...&interval_ms=N`, com N de 1000 a 60000 (padrão 1000). O agente envia a esse cliente no máximo uma mensagem a cada N ms. Valor fora da faixa: fechar com o código `4400` e o motivo `invalid_interval`.

**Janela agregada.** Toda resposta de `GET /api/v1/stats` e toda mensagem `stats` do WebSocket pode trazer `aggregate`. No WebSocket, cobre as amostras coletadas desde o envio anterior a esse cliente. No HTTP, cobre os últimos `aggregate_seconds` segundos (`GET /api/v1/stats?aggregate_seconds=30`, de 5 a 300):

```json
"aggregate": {
  "seconds": 30,
  "samples": 6,
  "cpu_avg": 18.2,
  "cpu_max": 71.5,
  "mem_max": 63.1,
  "net_up_avg_bps": 8123.0,
  "net_down_avg_bps": 420551.0,
  "net_up_max_bps": 91234.0,
  "net_down_max_bps": 3405512.0
}
```

Os campos `cpu` e `network` do objeto principal continuam sendo o valor da **última amostra**. O app mostra a média (`cpu_avg`) no medidor e um marcador de pico (`cpu_max`), para que uma atualização lenta não esconda picos. `aggregate` é `null` quando houver menos de 2 amostras na janela.

**Transporte recomendado ao app:** intervalo **abaixo de 10 s**, WebSocket com `interval_ms`; **10 s ou mais**, requisições HTTP separadas `GET /stats?aggregate_seconds=<intervalo>`, sem socket aberto (um WebSocket mantém pings a cada 20 s e custaria mais energia que o próprio dado). No transporte HTTP, `CONNECTED` significa que a última requisição deu certo dentro do limite da seção 8.3; uma falha vira `DISCONNECTED`, com a mesma espera crescente (teto de 60 s).

**Versionamento da API.** `/info` traz `api_version` (inteiro; 1 neste documento). Mudanças compatíveis (campos novos) não mudam o número; quebras o incrementam. O app compara: se o `api_version` do agente for maior que o conhecido, mostra "Atualize o app"; se for menor que o mínimo exigido, mostra "Atualize o agente". `agent_version` e a versão do app seguem SemVer.

### 7.11 Pareamento e dispositivos

**`POST /api/v1/pair`** (sem token):

```json
{ "code": "K7P4-9QXM", "device_name": "Fire HD 8" }
```

Resposta `200`:

```json
{ "token": "<43 caracteres>", "device_id": "d_3f9a1c", "machine_name": "MacBook Air", "api_version": 1 }
```

Erros: `401 invalid_code` (código errado, expirado ou já usado) e `429 rate_limited`.

- O **código** tem 8 caracteres do alfabeto `ABCDEFGHJKLMNPQRSTUVWXYZ23456789` (sem `0`, `O`, `1` e `I`), exibido como `XXXX-XXXX`. A entrada aceita minúsculas e com ou sem hífen.
- Vale por **5 minutos** e **uma única vez**. Só existe um código ativo por vez: um novo `painelmac pair` invalida o anterior. **5 tentativas erradas** (somadas, de qualquer IP) invalidam o código ativo.
- `device_name`: de 1 a 40 caracteres, sanitizado.
- O token é gerado com `secrets.token_urlsafe(32)` e devolvido **uma única vez**.

**`GET /api/v1/devices`** (com token) devolve `[{ "device_id", "name", "created_at", "last_seen", "is_current" }]`.

**`DELETE /api/v1/devices/{device_id}`** revoga o dispositivo (`204`). Um dispositivo pode revogar a si mesmo ("esquecer este Mac" no app). Revogar fecha os WebSockets daquele dispositivo com `4401`.

---

## 8. Regras de negócio

### 8.1 Cálculos e arredondamentos

- Porcentagens: 1 casa decimal no JSON; o cliente exibe sem casas decimais nos medidores e com 1 casa nos detalhes.
- Taxa de rede: calculada pelo agente em bytes/s; o cliente formata (B/s, KB/s, MB/s).
- Bytes → texto: base 1024 (KiB, MiB, GiB) por padrão, base 1000 se a opção estiver ativada. Exibir `GB`/`MB` no padrão brasileiro com **vírgula decimal** (`1,5 GB`).
- Duração (uptime): `3 d 4 h`, `4 h 12 min`, `12 min` (mostrar no máximo duas unidades).
- Tempo de bateria: `3 h 20 min restantes`; se `plugged`, mostrar "Na tomada" (ou "Carregada" se ≥ 99%; o `psutil` não distingue "carregando" de "na tomada sem carregar", e o Mac do usuário fica nesse estado com frequência); se `secs_left` for `null`, mostrar "Calculando…".

### 8.2 Cores dos medidores

| Faixa | Cor |
|-------|-----|
| 0 até 69,9% | Verde |
| 70% até 89,9% | Amarelo |
| 90% ou mais | Vermelho |

**Exceção da bateria:** a lógica é invertida (≤ 10% vermelho, 11–25% amarelo, > 25% verde); se estiver carregando, sempre verde.

### 8.3 Estados de conexão (app e web)

| Estado | Condição |
|--------|----------|
| `CONNECTING` | Tentando abrir o WebSocket |
| `CONNECTED` | Mensagem recebida há menos de `max(5 s, 2,5 × intervalo de atualização atual)` |
| `STALE` | Conectado, mas sem mensagem há `max(5 s, 2,5 × intervalo atual)` ou mais (com atualização lenta no modo painel o limite cresce junto com o intervalo) (exibir "Dados desatualizados") |
| `DISCONNECTED` | Socket fechado ou erro de rede; reconectando |
| `UNAUTHORIZED` | Fechamento com código `4401`; **não** tentar reconectar sozinho; pedir novo pareamento |

Espera entre tentativas: 1 s, 2 s, 4 s, 8 s, 15 s (teto), com variação aleatória de ±20%. Zerar a espera após uma conexão bem-sucedida.

### 8.4 Alertas

Avaliados **no app**, a cada amostra recebida. Padrões (todos configuráveis e desativáveis):

| Alerta | Condição padrão | Duração mínima |
|--------|-----------------|----------------|
| CPU alta | CPU ≥ 90% | 60 s contínuos |
| Memória alta | Memória ≥ 90% | 60 s contínuos |
| Swap alta | Swap ≥ 80% | 120 s contínuos |
| Disco quase cheio | Disco principal ≥ 90% | 1 amostra (verificar a cada 60 s) |
| Bateria baixa | Bateria ≤ 20% **e** `plugged == false` | 1 amostra |
| Mac inacessível (pode estar em repouso) | Sem dados (STALE/DISCONNECTED) | 5 min contínuos; **desligado por padrão**, porque na bateria o Mac do usuário dorme em 1 min e o agente deixa de responder |
| Mac voltou | Conectou após alerta de offline | Imediato |

Regras:
1. **Histerese:** um alerta só "rearma" depois que a métrica voltar abaixo do limite menos 5 pontos (por exemplo, CPU volta a < 85%). Evita notificações em sequência por oscilação.
2. **Cooldown:** no máximo uma notificação por tipo de alerta a cada **10 minutos**, mesmo sem rearmar.
3. **Duração mínima:** o contador zera se a métrica sair da condição.
4. **Alerta de offline** só vale para Macs que já se conectaram com sucesso ao menos uma vez nesta sessão do app.
5. **Notificação:** título com o nome do Mac; texto com valor atual (`CPU em 94% há 1 min`). Tocar abre o painel daquele Mac. Canais separados por tipo (CPU/Memória, Disco, Bateria, Conexão), para o usuário silenciar individualmente.
6. **Sem serviço em primeiro plano**, os alertas só funcionam com o app aberto. Com o serviço ligado, funcionam com o app fechado (seção 10.8).
7. **Horário silencioso (opcional):** intervalo (padrão desligado) em que nenhuma notificação é exibida, exceto "bateria baixa" abaixo de 10%.
8. O `AlertEngine` trabalha com **timestamps** e, quando existir, com a janela agregada (`aggregate.cpu_avg` e `aggregate.cpu_max`, seção 7.10). **Nunca** assume uma amostra por segundo; a duração mínima é medida em tempo real decorrido.
9. No modo painel com a tela apagada (seção 10.11) **não há alertas**, pois não há rede com a tela apagada. Alertas em segundo plano exigem o serviço da seção 10.8, que consome bateria.

### 8.5 Pareamento e segurança

- O segredo é o **token do dispositivo**. Quem tem um token válido e acesso à rede lê as métricas (e, se estiver ligado, o histórico da área de transferência). Cada dispositivo tem o seu e pode ser revogado sozinho (seção 8.8).
- O app guarda o token em `EncryptedSharedPreferences`/`DataStore` criptografado com `Keystore` (usar `androidx.security:security-crypto` ou criptografia manual com `Keystore`; escolher a opção mais simples que funcione e registrar em `DECISOES.md`).
- O QR code contém só um **código de uso único** que expira em 5 minutos: uma foto do terminal tirada depois disso não dá acesso. Mesmo assim, o README deve avisar para não compartilhar fotos do terminal enquanto o código estiver válido.
- Vários dispositivos funcionam ao mesmo tempo, cada um com o seu token (limite total de 5 conexões WebSocket).

### 8.6 Vários Macs no app

- Máximo de **10** Macs pareados.
- Dois pareamentos com o mesmo `host:port` são tratados como o mesmo Mac: atualizar nome e token em vez de duplicar.
- O Mac padrão abre direto ao iniciar o app. Se houver só um, ele é o padrão.
- Remover um Mac também apaga limites de alerta específicos dele.
- Apenas **um** Mac recebe stream em tempo real por vez (o que está na tela). O restante só aparece como "online/offline" na lista, verificado por `GET /health` a cada 30 s com a tela da lista aberta.

### 8.7 Área de transferência

1. **Opt-in:** tudo vem desligado. A ativação é feita **somente no Mac**. O app mostra o estado e as instruções, mas não liga o recurso.
2. **Texto simples por padrão.** Arquivos e texto formatado são ignorados; imagens só entram se o sub-recurso da seção 5.5 estiver ligado.
3. **Limites padrão** (configuráveis no Mac): 100 KB por item (1 a 1024 KB), 50 itens (10 a 200) e expiração em 24 h (1 a 168 h). Ao exceder, sai o mais antigo.
4. **Duplicatas:** o mesmo texto sobe para o topo, sem repetir.
5. **O que parece segredo é ignorado** (quando `ignore_secret_like = true`). Um texto é considerado segredo se casar com **qualquer** um destes padrões:
   - uma linha só, sem espaços, com 20 caracteres ou mais, contendo letras e dígitos e ao menos um símbolo ou maiúscula misturada (aparência de token ou senha gerada);
   - prefixos conhecidos: `sk-`, `ghp_`, `gho_`, `github_pat_`, `xox` seguido de letra (Slack), `AKIA` seguido de 16 caracteres maiúsculos/dígitos (chave AWS), `eyJ` com dois pontos separando três blocos (JWT), `-----BEGIN` seguido de `PRIVATE KEY`.
   - Falsos positivos são aceitáveis: é melhor perder um item do que expor um segredo. Documentar isso no README.
6. **Conteúdo nunca vai para log** e nunca é gravado em disco no Mac.
7. **Quem lê:** qualquer cliente com o token do agente. Por isso a seção 9 pede Tailscale fora de casa e o README deve avisar com destaque que o histórico trafega em HTTP sem criptografia na rede local.
8. **Teclado (Android) só cola quando o usuário toca no item.** Nunca cola sozinho.
9. **Campos de senha:** se o campo em foco for de senha (variações de senha de texto, de texto visível, de senha web e de senha numérica), o painel mostra "Colagem desativada em campos de senha" e **bloqueia** a inserção.
10. **Privacidade do teclado:** o teclado **nunca** lê o que o usuário digita nem o conteúdo dos campos (não usar `getTextBeforeCursor`, `getExtractedText` etc.) e **não faz nenhuma requisição de rede** além das do Mac pareado.
11. **Captura no celular (limitação do Android 10+):** apps só conseguem ler a área de transferência quando estão em primeiro plano ou quando são o **teclado ativo**. Por isso:
    - o histórico do celular só é gravado **enquanto o Painel Mac for o teclado em uso**; copiar enquanto se usa outro teclado não é registrado;
    - o botão **"Importar da área de transferência atual"** do painel lê o conteúdo atual quando o usuário toca (permitido, pois é o teclado ativo);
    - ignorar clipes marcados como sensíveis pelo sistema (`ClipDescription.EXTRA_IS_SENSITIVE`, Android 13+; usar a chave literal `android.content.extra.IS_SENSITIVE` se a constante não existir no `compileSdk`);
    - aplicar ao celular os mesmos filtros 1 a 5 do Mac (texto, vazio, tamanho, duplicata, aparência de segredo).
12. **Armazenamento no celular:** histórico do celular com no máximo **100 itens** e expiração de 24 h, em arquivo privado do app **criptografado** com chave do `Keystore` (AES-GCM). **Fixados**: no máximo 20, persistem até serem removidos, com a mesma criptografia (inclusive os que vieram do Mac, que viram cópia local ao fixar). Os itens do Mac que não foram fixados ficam **só em memória** no celular.
13. **Conexão do painel:** o teclado abre o WebSocket do histórico quando o painel aparece (`onStartInputView`) e o fecha **10 s depois** de ele sumir (`onFinishInputView`). Ao abrir, buscar `GET /clipboard` para preencher a lista.
14. **Texto truncado:** itens do Mac chegam com `preview`. Ao tocar em um item com `truncated = true`, buscar o texto completo em `GET /clipboard/{id}` (mostrar indicador de carregamento). Se falhar, mostrar "Não foi possível obter o texto completo" e **não colar a prévia**.
15. **Offline:** se o Mac estiver inacessível, mostrar os itens da sessão em memória com a faixa "Mac offline". Se o recurso estiver desligado no Mac (`409`), mostrar "Histórico desativado no Mac. No Mac, rode `painelmac clipboard on`".
16. **Exibição:** itens mais recentes primeiro; até 3 linhas por item; ícone do tipo (texto, link, e-mail); app de origem; tempo relativo ("agora", "2 min", "1 h", "ontem").
17. **Busca:** sem diferenciar maiúsculas de minúsculas, com atraso de 200 ms depois da digitação; procura na prévia (itens do Mac) e no texto completo (itens do celular e fixados).
18. **Ações do item** (pressionar e segurar): fixar/desafixar, ver completo e excluir. Excluir um item do Mac chama `DELETE /clipboard/{id}`. Antes de **"Limpar tudo"**, pedir confirmação.

### 8.8 Autenticação por dispositivo (substitui o token único)

Onde esta especificação diz "token", leia **token do dispositivo**. Não existe token global.

1. **Fluxo de pareamento:** (a) o usuário roda `painelmac pair` no Mac; (b) o agente gera o código, imprime o código e o QR; (c) o app escaneia o QR ou o usuário digita o código; (d) o app chama `POST /api/v1/pair`; (e) o app guarda o token (criptografado, seção 8.5); (f) o app confirma com `GET /api/v1/info` autenticado.
2. **Armazenamento no agente:** `~/.painel-mac/devices.json` (permissão `600`) com `device_id`, `name`, `token_hash` (SHA-256 em hexadecimal), `created_at` e `last_seen` (atualizado no máximo 1 vez por minuto). O arquivo **nunca** contém o token em texto claro.
3. **Revogação:** `painelmac devices` lista; `painelmac devices revoke <device_id>` revoga um; `painelmac devices revoke --all` revoga todos. Token revogado passa a dar `401` e seus WebSockets fecham com `4401`.
4. **Painel web:** também pareia por código (WB-02). O token fica no `localStorage` do navegador daquele aparelho.
5. **No app:** em "Dispositivos pareados" (configurações de cada Mac), listar os dispositivos (`GET /devices`) e permitir revogar; "Esquecer este Mac" revoga o próprio dispositivo e apaga os dados locais.
6. **Limite:** no máximo 10 dispositivos pareados; o 11º pareamento é recusado com orientação para revogar algum.

---

## 9. Rede e segurança

- Todo tráfego é HTTP/WS **sem criptografia**, adequado para rede doméstica confiável. O README deve dizer isso com clareza e recomendar **Tailscale** (rede privada com criptografia) para acesso fora de casa, explicando que basta instalar o Tailscale no Mac e no celular e usar o endereço `100.x.y.z` do Mac no app.
- **Android bloqueia HTTP em texto claro por padrão** (API 28+). Criar `res/xml/network_security_config.xml` permitindo `cleartextTrafficPermitted="true"` e referenciá-lo no `AndroidManifest.xml` (`android:networkSecurityConfig`). Restringir a escopo mais estreito se viável, e registrar em `DECISOES.md`.
- Comparar o hash do token recebido com os hashes guardados usando `secrets.compare_digest`.
- Nunca registrar token, código de pareamento nem conteúdo copiado em log (mascarar: `abc…xyz`).
- O agente **não** aceita nenhuma rota que altere o Mac. As únicas rotas que escrevem são os `DELETE` de `/api/v1/clipboard`, que apagam apenas o histórico em memória do próprio agente.
- O histórico da área de transferência é a informação **mais sensível** do sistema. Por isso é opt-in, só texto, só em memória, com expiração e filtros (seção 8.7). `docs/SEGURANCA.md` deve tratar disso em uma seção própria.
- `docs/SEGURANCA.md` deve listar ameaças consideradas e riscos aceitos.

### 9.1 HTTPS opcional com fixação do certificado (Fase 13, opcional)

Desligado por padrão (`tls.enabled = false`). Serve para quem quiser criptografar o tráfego na rede local sem depender do Tailscale. **Não bloqueia as demais fases.**

- O agente gera um certificado **autoassinado** (EC P-256, validade de 825 dias) em `~/.painel-mac/tls/` (pasta `0700`, chave `0600`), com o `LocalHostName.local` e `localhost` nos nomes alternativos. Comandos: `painelmac tls on|off|status|regen`.
- Com o TLS ligado o agente **não** atende HTTP simples: uma única porta, HTTPS e `wss`. TLS 1.2 como mínimo (o Android 9 não tem TLS 1.3 de forma geral).
- O QR de pareamento traz `tls=1&fp=<SHA-256 do certificado>`. O app aceita **somente** o certificado com esse fingerprint (`X509TrustManager` próprio, só para esse host), sem desligar a validação para o resto do app. No pareamento manual por código, o app mostra o fingerprint e o terminal (`painelmac pair`) imprime o mesmo valor para o usuário comparar.
- O painel web exibirá o aviso de certificado autoassinado do navegador; o usuário precisa aceitá-lo uma vez. Documentar no README.
- Testes: o app recusa um certificado diferente, aceita o certo e o WebSocket funciona por `wss`.

---

## 10. Aplicativo Android — detalhes

### 10.1 Configuração

- `applicationId`: `br.dev.painelmac`
- `minSdk` 26 (o aparelho-alvo, Fire OS 7, é a API 28); `compileSdk` e `targetSdk` na versão estável mais recente instalada no SDK (o AGP 9.0 suporta até a API 36.1). `abiFilters` com `armeabi-v7a` e `arm64-v8a` (vários Fire têm sistema de 32 bits), sem `x86`
- Kotlin com Jetpack Compose e Material 3
- Dependências principais: Compose BOM, `androidx.navigation:navigation-compose`, `androidx.lifecycle:lifecycle-viewmodel-compose`, `androidx.datastore:datastore-preferences`, OkHttp (HTTP + WebSocket), `kotlinx-serialization-json`, `kotlinx-coroutines-android`, CameraX + ML Kit `barcode-scanning` **na variante embutida** (`com.google.mlkit:barcode-scanning`; **nunca** `play-services-mlkit-barcode-scanning`, que exige o Google Play Services, ausente no Fire OS) para o QR, Glance (widget), WorkManager (widget)
- Permissões: `INTERNET`, `ACCESS_NETWORK_STATE`, `CAMERA`, `POST_NOTIFICATIONS` (API 33+), `FOREGROUND_SERVICE` e o tipo de serviço exigido pela versão-alvo (`FOREGROUND_SERVICE_DATA_SYNC`), `CHANGE_WIFI_MULTICAST_STATE` (mDNS)
- Ícone adaptativo simples (gráfico de linha sobre fundo escuro) e nome do app **Painel Mac**

### 10.2 Camada de dados

- **DTOs** espelham a seção 7 com `@Serializable`, `ignoreUnknownKeys = true` e campos anuláveis onde o contrato permite `null`.
- **`ApiClient`**: `health()`, `info()`, `stats()`, `history(seconds, maxPoints)`, `processes(sort, limit)`. Timeout de conexão 4 s e de leitura 8 s. Erros mapeados para um tipo selado `ApiResult` (`Success`, `Unauthorized`, `NetworkError`, `ServerError`).
- **`StatsSocket`**: expõe `Flow<SocketEvent>` (`Connected`, `Stats(data)`, `Closed(code, reason)`, `Failure(throwable)`). Implementa a política de reconexão da seção 8.3 e a detecção de `STALE`.
- **`SettingsStore` (DataStore)**: lista de Macs pareados (JSON), id do Mac padrão, tema, unidade de bytes, tela ligada, configuração de alertas, serviço ligado/desligado, horário silencioso.
- **`MacRepository`**: une API, socket e configurações; mantém `StateFlow<DashboardState>` do Mac ativo, incluindo um buffer local das últimas 300 amostras para gráficos em tempo real sem depender de requisição.

### 10.3 Telas e navegação

```
Lista de Macs ─► Painel (dashboard) ─► Detalhe (CPU | Memória | Disco | Rede)
      │                   │
      │                   └─► Processos
      ├─► Adicionar Mac (QR | Descoberta | Manual)
      └─► Configurações ─► Alertas
```

**Lista de Macs (tela inicial se houver mais de um ou nenhum Mac):**
- Cartões com nome, endereço, ícone de estado (online/offline) e botão de menu (renomear, definir padrão, remover).
- Botão flutuante "Adicionar Mac". Estado vazio com ilustração simples e texto "Nenhum Mac pareado ainda".

**Adicionar Mac:**
- Abas: **Escanear QR**, **Na rede** (descoberta mDNS) e **Manual**.
- QR: pedir permissão da câmera (explicar o motivo antes); ao ler `painelmac://pair?...`, validar todos os parâmetros, trocar o `code` por um token com `POST /api/v1/pair` (enviando o nome do aparelho), confirmar com `GET /info` autenticado e só então salvar. Mostrar erro específico para: QR inválido, Mac inacessível, código inválido ou expirado.
- Manual: validar IP/host (não vazio, sem espaços), porta (1–65535) e o **código de pareamento** (8 caracteres, aceita minúsculas e hífen) **ou** o token (43 caracteres); o app distingue pelo tamanho. Botão "Testar conexão" antes de salvar.

**Painel (dashboard):**
- Barra superior: nome do Mac, chip de estado de conexão, botão de menu.
- Grade de medidores circulares (CPU, Memória, Disco, Bateria se existir), cada um tocável para o detalhe.
- Cartões: Rede (↑ e ↓ com sparkline), Swap, Uptime, Load average.
- Gráfico de CPU e memória das últimas 5 minutos.
- Botão "Processos".
- Puxar para atualizar (reconecta o socket).
- Com a opção ligada, manter a tela acesa enquanto o painel estiver visível (`FLAG_KEEP_SCREEN_ON`).

**Detalhes:**
- **CPU:** gráfico de histórico; barras por núcleo; load average (1, 5, 15 min); frequência se existir.
- **Memória:** gráfico; usada, disponível, total; swap com barra própria.
- **Disco:** um cartão por volume (barra, usado/livre/total); o principal em destaque.
- **Rede:** gráfico duplo (↑ e ↓); totais desde o boot do Mac.
- Seletor de janela (1 min, 5 min, 15 min, 1 h): até 5 min usa o buffer local; acima disso chama `/history`.

**Processos:**
- Alternar entre "CPU" e "Memória" (segmented button); busca por nome; atualização a cada 3 s enquanto a tela estiver aberta; mostrar PID, nome, % CPU e memória formatada. Somente leitura.

**Configurações:**
- Tema (claro, escuro, sistema), unidade (1024/1000), manter tela ligada, intervalo de atualização do widget (se houver), serviço de monitoramento, **Modo painel e energia** (seção 10.11), **Dispositivos pareados** (seção 8.8), **Diagnóstico** (seção 17), **Alertas** (liga/desliga e limites por tipo, horário silencioso), "Sobre" (versão, licença).

### 10.4 Componentes de interface reutilizáveis

- `GaugeView(percent, label, subtitle, color)`: arco de 270° desenhado em `Canvas`, com animação suave do valor (`animateFloatAsState`).
- `LineChart(series, yMax, window)`: linhas com área preenchida suave, eixo Y 0–100% (ou automático para rede), grade leve, sem biblioteca externa. Deve suportar várias séries com cores.
- `MetricCard(title, value, subtitle, onClick)`.
- `ConnectionChip(state)`.
- `EmptyState(icon, title, message, action)`.
- Todos com `contentDescription`/semântica para **TalkBack** (por exemplo, "CPU em 23 por cento").

### 10.5 Tema

Material 3 com cores dinâmicas (Material You) quando disponíveis (API 31+), e esquema fixo (azul-petróleo) nas versões anteriores. Respeitar o tema escolhido nas configurações.

### 10.6 Tratamento de ciclo de vida

- O socket abre em `onStart` da tela do painel e fecha em `onStop` (a menos que o serviço de monitoramento esteja ligado).
- Trocar de rede (Wi-Fi → dados móveis) deve acionar reconexão; se o Mac não for alcançável, mostrar "Você precisa estar na mesma rede do Mac (ou usar Tailscale)".
- Salvar o estado de tela com `rememberSaveable`; sobreviver à rotação sem reconectar o socket (o ViewModel mantém a conexão).

### 10.7 Widget (Glance)

- Tamanho 2×1 e 4×2. Mostra nome do Mac, CPU, memória e disco com cores da seção 8.2.
- Atualização por `WorkManager` periódico a cada 15 min, consultando `GET /stats` do Mac padrão. Se falhar, mostra "Sem conexão" e a hora da última atualização bem-sucedida.
- Tocar abre o painel do Mac.

### 10.8 Serviço de monitoramento (primeiro plano)

- Ligado por opção nas configurações. Mantém o WebSocket do Mac padrão e executa o `AlertEngine`.
- Notificação persistente discreta (canal de baixa importância): "Monitorando <nome do Mac> · CPU 23% · RAM 62%", atualizada no máximo a cada 15 s. Ação "Parar".
- Reiniciar depois do boot do celular é **opcional**; não implementar `RECEIVE_BOOT_COMPLETED`.
- Explicar na tela de configurações que o serviço consome bateria e que alguns fabricantes exigem desativar a otimização de bateria para o app.

### 10.9 Descoberta mDNS no Android

- Usar `NsdManager.discoverServices("_painelmac._tcp", ...)`. Resolver cada serviço encontrado e listar nome, IP e porta.
- Adquirir um `WifiManager.MulticastLock` durante a busca e liberar ao sair da tela.
- Encerrar a descoberta ao sair da aba (evitar vazamentos).
- Se nada for encontrado em 10 s, sugerir o QR code ou o modo manual.

### 10.10 Teclado de colagem (IME)

**Por que um teclado:** no Android, só um método de entrada (teclado) consegue inserir texto na caixa de texto de **qualquer** app. É o mesmo mecanismo do histórico de área de transferência do Gboard. Por isso o recurso é um teclado.

**Decisão:** o Painel Mac é um **teclado somente de colagem** (sem teclas de letras). O usuário digita com o teclado habitual e troca para o Painel Mac quando quiser colar. Registrar em `docs/DECISOES.md`.

**Configuração técnica:**
- Classe `PainelMacInputMethodService : InputMethodService()` em `ime/`.
- `AndroidManifest.xml`: declarar o `<service>` com `android:exported="true"`, `android:permission="android.permission.BIND_INPUT_METHOD"`, `<intent-filter>` com a ação `android.view.InputMethod` e `<meta-data android:name="android.view.im" android:resource="@xml/method" />`.
- `res/xml/method.xml`: elemento `<input-method>` com `android:settingsActivity` apontando para a tela de configurações do recurso e um subtipo pt-BR simples.
- `onEvaluateFullscreenMode()` devolve `false` (nunca tela cheia, nem em paisagem). Altura do painel: cerca de 40% da tela, no mínimo 280 dp e no máximo 420 dp.
- **Compose dentro do IME:** o `ComposeView` precisa de `LifecycleOwner`, `ViewModelStoreOwner` e `SavedStateRegistryOwner` definidos na raiz da janela (`ViewTreeLifecycleOwner.set`, `ViewTreeViewModelStoreOwner.set`, `ViewTreeSavedStateRegistryOwner.set`) antes de o `ComposeView` ser anexado, e o serviço precisa implementar essas interfaces. Sem isso o app fecha com erro ao abrir o teclado. Se a IA preferir, pode construir o painel com Views tradicionais (`RecyclerView`); registrar a escolha.
- O serviço usa o `AppContainer` da `Application` (mesmos `ApiClient` e `SettingsStore`) e o Mac padrão.

**Layout do painel:**
```
┌──────────────────────────────────────────────┐
│ 🔍 Buscar…                        ● Conectado │
│ [ Mac ]  [ Celular ]  [ Fixados ]            │
│ ┌──────────────────────────────────────────┐ │
│ │ 🔗 https://exemplo.com/artigo       Safari│ │
│ │ 2 min                                     │ │
│ ├──────────────────────────────────────────┤ │
│ │ 📝 Reunião amanhã às 14h, sala 3…  Notas │ │
│ │ 1 h                                       │ │
│ └──────────────────────────────────────────┘ │
│ [⌫] [espaço] [Enter] [📥 Importar] [🌐 Trocar]│
└──────────────────────────────────────────────┘
```

**Comportamento:**
- **Tocar no item:** `currentInputConnection.commitText(texto, 1)`, com vibração curta. Textos com mais de 8 000 caracteres são inseridos em blocos de 8 000 (limite prático da comunicação com o app). Se não houver `currentInputConnection` ou o campo for de senha, não inserir e avisar.
- **Apagar (⌫):** `deleteSurroundingText(1, 0)`; segurar repete. **Espaço:** `commitText(" ", 1)`. **Enter:** `performEditorAction` conforme `imeOptions` do campo (enviar, buscar, ir) e, se for `IME_ACTION_NONE`, enviar a tecla Enter.
- **Trocar de teclado (🌐):** `switchToPreviousInputMethod()` (API 28+); em API 26 e 27, `InputMethodManager.switchToLastInputMethod(token)`; se falhar, abrir o seletor com `showInputMethodPicker()`.
- **Importar (📥):** lê a área de transferência atual do celular (regra 11 da seção 8.7) e adiciona à aba Celular.
- **Captura contínua no celular:** registrar `ClipboardManager.addPrimaryClipChangedListener` em `onCreate` e remover em `onDestroy`; só ler o clipe dentro do listener, enquanto o teclado estiver ativo.
- **Estados da aba Mac:** carregando, lista, vazio ("Nada copiado no Mac ainda"), offline, recurso desativado (409), token inválido (mostrar atalho para o app).
- **Acessibilidade:** `contentDescription` em todos os botões e leitura do item ("Link, copiado no Safari há 2 minutos") no TalkBack.

**Tela de ativação no app (Configurações → Área de transferência):**
1. **Ativar o teclado:** botão que abre `Settings.ACTION_INPUT_METHOD_SETTINGS`. Estado ✓ quando `InputMethodManager.enabledInputMethodList` contiver este app.
2. **Usar como teclado atual:** botão que chama `showInputMethodPicker()` (só funciona em resposta a um toque, com o app em primeiro plano). Estado ✓ quando `Settings.Secure.DEFAULT_INPUT_METHOD` começar com o pacote do app.
3. **Ligar no Mac:** mostra o comando `painelmac clipboard on` com botão **Copiar** e o estado ao vivo, lido de `features.clipboard` em `/info` (Desligado, Ligado, Indisponível).
4. Um campo de texto de **teste** na própria tela, para experimentar a colagem.
5. Texto de transparência: o teclado **não tem teclas de digitação**, **não lê o que você digita** e **só se comunica com o Mac pareado**. Avisar que o Android mostra um alerta genérico ao ativar qualquer teclado.

**Opções (DataStore):** liga/desliga o painel; capturar a área de transferência do celular (padrão ligado); altura do painel; "Apagar histórico do celular"; gerenciar fixados.

### 10.11 Modo painel dedicado e economia máxima de energia

**Princípios, em ordem de impacto na bateria.** Num tablet com tela LCD (caso dos Fire HD), o que mais gasta é a **luz de fundo**; tema escuro e preto **não** economizam em LCD. Depois vêm o tempo de tela acesa, o rádio Wi-Fi e a CPU. Portanto: (1) tela apagada quando ninguém olha; (2) brilho baixo; (3) nenhuma rede com a tela apagada; (4) atualização lenta com janela agregada (seção 7.10); (5) sem animações contínuas; (6) sem *wake locks* nem trava de Wi-Fi.

**Ativação:** Configurações → "Modo painel dedicado". Na primeira abertura, em tela de 7 polegadas ou mais, sugerir a ativação uma única vez.

**Comportamento do modo painel**
- Tela cheia imersiva (`WindowInsetsControllerCompat.hide(systemBars())`, com as barras reaparecendo por gesto) e **paisagem fixa** (`SCREEN_ORIENTATION_SENSOR_LANDSCAPE`).
- **Painel único**, com tudo visível sem navegar: CPU (média e marcador de pico), memória, swap, disco, rede, bateria do Mac, uptime, os 5 maiores processos, a hora local no canto e "Atualizado há X". Fonte grande, legível a 2 m.
- **Início automático** ao ligar o tablet (`RECEIVE_BOOT_COMPLETED` e `startActivity`, permitido na API 28). O Android só entrega esse evento depois que o app foi aberto ao menos uma vez.
- `setShowWhenLocked(true)` e `setTurnScreenOn(true)` na activity: ao acender a tela pelo botão de energia, o painel aparece direto sobre a tela de bloqueio. Opção para desligar.
- "Fixar tela" opcional (`startLockTask()`, com a confirmação do sistema) para não sair do painel sem querer.

**Modos de exibição**

| Modo | Tela | Rede |
|------|------|------|
| **Sempre visível** | Acesa (`FLAG_KEEP_SCREEN_ON`) no brilho ocioso; sobe ao brilho ativo por 30 s depois de um toque | Atualiza no ritmo do perfil |
| **Sob demanda** | O app segura a tela por `screen_on_seconds` (padrão 60 s; de 15 s a 5 min) depois de cada toque ou de cada vez que a tela acende, e então a libera para o sistema apagar | **Nenhuma** com a tela apagada; ao acender (`onStart`), busca na hora |

**Brilho.** Só o brilho da própria janela (`WindowManager.LayoutParams.screenBrightness`, de 0,01 a 1,0, sem permissão especial). Há um brilho "ativo" (toque nos últimos 30 s) e um "ocioso". Horário noturno opcional (padrão desligado): brilho mínimo e perfil "Máxima economia".

**Perfis de energia**

| Perfil | Intervalo ativo | Intervalo ocioso | Brilho ativo / ocioso | Animações |
|--------|-----------------|------------------|-----------------------|-----------|
| Tempo real | 2 s | 5 s | 40% / 15% | só nos valores que mudam |
| Economia | 10 s | 30 s | 30% / 10% | só nos valores que mudam |
| **Máxima economia** | 15 s | 120 s | 25% / 3% | desligadas; gráficos estáticos |

"Ativo" vale por 30 s depois de um toque; fora disso, "ocioso". Com intervalo de 10 s ou mais, o app usa HTTP, sem socket (seção 7.10). Todos os valores são constantes configuráveis. A tela mostra "Atualizado há X" para deixar claro que o dado não é instantâneo.

**Perfil automático (padrão)**, pela bateria do tablet (lida do `Intent` fixo de `ACTION_BATTERY_CHANGED`, sem polling, com margem de 3 pontos para não alternar):

| Situação | Perfil | Modo de exibição |
|----------|--------|------------------|
| Na tomada | Máxima economia | Sempre visível |
| Bateria acima de 50% | Máxima economia | Sempre visível |
| De 21% a 50% | Máxima economia | **Sob demanda** (forçado) |
| 20% ou menos | Máxima economia | Sob demanda, com `screen_on_seconds` = 15 |
| 8% ou menos | **Proteção** | Para de atualizar, mostra "Bateria baixa: ligue na tomada" por 10 s e libera a tela |

O usuário pode fixar manualmente um perfil e um modo (isso desliga o automático).

**Mac inacessível por mais de 5 minutos**
- **Tablet na tomada:** brilho mínimo e a mensagem "Mac inacessível (pode estar em repouso)", com tentativas de reconexão de espera crescente até 60 s.
- **Tablet na bateria:** libera a tela para apagar, sem rede. Ao tocar ou acender a tela, reconecta na hora.
- **Não existe "acordar quando o Mac voltar":** com a tela apagada, o Android 9 restringe a rede em segundo plano (modo Doze), e isso seria pouco confiável.

**Tela apagada = sem rede.** Em `onStop` (e ao receber `ACTION_SCREEN_OFF`), cancelar o agendador, fechar o WebSocket e liberar recursos.

**Renderização.** Nada de animação infinita (nada de `rememberInfiniteTransition`). Os medidores animam por 200 ms só quando o valor muda, e só nos perfis que permitem. Os gráficos são redesenhados apenas quando chega dado novo.

**Proibido neste modo:** `WakeLock`, `WifiLock`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` e serviço em primeiro plano (a menos que o usuário ligue o serviço de alertas da seção 10.8; nesse caso mostrar o aviso de consumo).

**Bateria física do tablet.** O Fire OS não tem limite de carga. O README deve avisar que deixar um tablet velho na tomada o tempo todo castiga a bateria (sugerir uma tomada com temporizador e observar sinais de inchaço) e explicar o que fazer se o sistema ignorar a tela sempre acesa (a opção "Permanecer ativo", se existir nas Opções do desenvolvedor).

**Testes:** `PowerProfileSelectorTest` (faixas, margem de 3 pontos, proteção), `DisplayModeTest`, `PollingSchedulerTest` (WebSocket x HTTP, ativo x ocioso) e `StaleThresholdTest`. No aparelho real, conferir pelo log do agente que **não há requisições** com a tela apagada.

**Critérios de aceite do modo painel**
- [ ] Abre em tela cheia e em paisagem no Fire HD 8, e volta a abrir sozinho depois de reiniciar o tablet (com o app já aberto uma vez).
- [ ] No perfil "Máxima economia", o agente recebe uma requisição a cada 120 s no ocioso e a cada 15 s no ativo.
- [ ] Os perfis automáticos mudam nas faixas da tabela, com margem de 3 pontos.
- [ ] Com atualização a cada 120 s, o estado **não** vira `STALE` indevidamente.
- [ ] Um pico de CPU de poucos segundos aparece como `cpu_max` na janela seguinte.

### 10.12 Requisitos específicos do Fire OS 7 (sem Google)

- **Sem Google Play Services:** nenhuma dependência `play-services-*`; o ML Kit é o embutido. Verificar listando as dependências do módulo com `./gradlew :app:dependencies` e procurando `play-services`. O resultado deve ser vazio.
- **Instalação:** pelo próprio tablet ("Apps de fontes desconhecidas") ou por ADB (`adb install -r app-debug.apk`; o `-r` reinstala mantendo os dados). O README explica as duas formas.
- **Câmera:** as câmeras dos tablets Fire costumam ser básicas. O pareamento por **código de 8 caracteres** (seção 7.11) deve ser tão fácil quanto o QR, que é opcional.
- **Teclado:** o Fire OS aceita teclados de terceiros. Se `Settings.ACTION_INPUT_METHOD_SETTINGS` não abrir (`ActivityNotFoundException`), a tela de ativação mostra o caminho manual pelos ajustes de idioma e teclado.
- **Descoberta mDNS:** pode ser instável no aparelho. A aba **Manual** (nome `.local` ou IP) sempre fica disponível.
- **Widgets:** ver AP-12 (opcional).
- **Layout:** testar 1280×800 e 1920×1200, em paisagem e em retrato, com `WindowSizeClass` ou equivalente. Tamanhos em `dp`/`sp`, nunca em pixels.
- **Sem emulador:** os testes de tela, bateria e rede são feitos no aparelho real.

---

## 11. Painel web — detalhes

- Arquivos estáticos sem build, sem frameworks e sem dependências externas (nada de CDN: deve funcionar offline na rede local).
- `index.html` com: cabeçalho (nome do Mac e estado), medidores em SVG, dois gráficos em `<canvas>` (CPU e memória), lista de volumes, bloco de rede, bateria e uptime.
- `app.js`: módulos simples (`api`, `socket`, `charts`, `format`). Reconexão conforme seção 8.3. Mesmas cores e formatação em português da seção 8.
- `style.css`: variáveis CSS, grade responsiva, tema automático.
- Se não houver token guardado: mostrar um cartão "Digite o token do Painel Mac" com instruções ("rode `painelmac qr` no Mac").

---

## 12. Documentação a gerar

**`README.md` (raiz)**, em português, com:
1. O que é o projeto e uma imagem/diagrama simples da arquitetura.
2. Requisitos (macOS, Python 3.11+, Android 8+, Android Studio para compilar).
3. **Instalação do agente passo a passo**, com os comandos e a explicação de cada opção/flag usada.
4. Como parear (QR, manual, navegador).
5. **Como compilar e instalar o app Android** (Android Studio, depuração USB ou geração do APK `assembleDebug` e `assembleRelease`), incluindo como habilitar a instalação de apps de fontes desconhecidas.
6. Como acessar de fora de casa com Tailscale.
7. Solução de problemas: celular não conecta (firewall do macOS, redes diferentes, "isolamento de clientes" no roteador), IP mudou (sugerir reserva de IP no roteador ou usar `nome.local`), token inválido, mDNS não acha o Mac.
8. Como desinstalar.
9. Aviso de segurança (HTTP sem criptografia na rede local).
10. **Histórico da área de transferência:** como ligar no Mac (`painelmac clipboard on`, explicando cada subcomando e cada opção usada), como ativar e escolher o teclado Painel Mac no Android, as limitações do Android 10+ (seção 8.7, regra 11), os filtros de privacidade e o aviso de que o histórico trafega sem criptografia na rede local.
11. **Preparação do ambiente** (conforme `docs/AMBIENTE.md`): qual Python usar, como instalar o Android SDK e um JDK 17 atualizado, sempre conferindo caminhos e versões com `which`, `ls` e `brew info` antes de instalar.
12. **Firewall do macOS** (ligado no Mac do usuário): o pedido de permissão na primeira execução e, como alternativa, os comandos do `socketfilterfw` (explicando `--add` e `--unblockapp`), avisando que exigem `sudo` e que o caminho real do Python deve ser conferido antes.
13. **Fire HD 8 (Fire OS 7):** instalação do APK, ativação do teclado Painel Mac, modo painel, tempo de tela, tomada 24 h e bateria, e o que fazer se o sistema ignorar a tela sempre acesa.
14. **Mac em repouso:** na bateria ele dorme em 1 minuto e na tomada não dorme; por isso o alerta "Mac inacessível" vem desligado.
15. **Imagens na área de transferência:** como ligar (`painelmac clipboard images on`), o aviso de privacidade e o limite de memória.
16. **Pareamento:** `painelmac pair`, validade do código, `painelmac devices` e como revogar.

**`docs/API.md`:** contrato da seção 7 com exemplos `curl` e de WebSocket.

**`docs/SEGURANCA.md`**, **`docs/DECISOES.md`** (preenchido pela IA durante a geração).

---

## 13. Testes e critérios de aceite

### 13.1 Testes automatizados — agente (`pytest`)

- `test_collector.py`: `sample()` devolve todos os campos com tipos corretos; porcentagens entre 0 e 100; taxa de rede nunca negativa (simular contador que diminui); disco principal usa `/System/Volumes/Data` quando existir (mock), **mesmo com a marca `nobrowse`**, e `Recovery` e `CoreSimulator` ficam fora da lista; campos `null` tratados quando `sensors_battery()` devolve `None`.
- `test_history.py`: respeita `maxlen`; `slice` reamostra para no máximo `max_points`; thread-safety básica.
- `test_security.py` e `test_devices.py`: token correto/errado, comparação em tempo constante, limite de 10 tentativas/min → `429`; código de pareamento de uso único (o segundo uso falha), expiração em 5 min, invalidação após 5 erros, revogação de um dispositivo (o token dele passa a dar `401` e o WebSocket fecha com `4401`), e `devices.json` nunca contendo o token em texto claro.
- `test_api.py` (com `httpx.AsyncClient`/`TestClient`): `/health` público; demais rotas dão `401` sem token; `/stats`, `/info`, `/history`, `/processes` com formato correto; validação de parâmetros (`422`); WebSocket com token válido recebe mensagem inicial; com token inválido fecha em `4401`.
- `test_clipboard.py` (usando um `PasteboardReader` falso): item novo entra no histórico; duplicata sobe para o topo com novo `id`; respeita `max_items` (FIFO) e `max_item_kb`; expiração (com relógio simulado); tipos `ConcealedType`, `TransientType` e `AutoGeneratedType` são ignorados; app em `ignored_apps` é ignorado; detecção de segredo com exemplos positivos (JWT, `ghp_`, `AKIA`, chave privada, token aleatório) e **negativos** (frase comum, URL, e-mail); `preview` e `truncated`; rotas respondem `409` quando desligado e `404` para `id` inexistente; `since_id`; `DELETE` de item e de tudo; WebSocket recebe `clipboard_item`, `clipboard_removed` e `clipboard_cleared`; o conteúdo copiado **não aparece** nos logs (capturar o log e verificar).
- `test_aggregate.py`: janela agregada (média e pico corretos, `aggregate` nulo com menos de 2 amostras), coleta adaptativa (1 s com cliente rápido, 5 s nos demais casos), `interval_ms` fora da faixa fechando com `4400`, e `aggregate_seconds` fora da faixa dando `422`.

### 13.2 Testes automatizados — Android (JUnit)

- `AlertEngineTest`: duração mínima, histerese, cooldown, bateria só alerta se não estiver carregando, offline só após conexão prévia, horário silencioso.
- `FormattersTest`: bytes em base 1024 e 1000 com vírgula decimal; durações; texto de bateria.
- `PairingParserTest`: URL `painelmac://pair?...` válida e inválidas (faltando parâmetros, porta fora da faixa, host vazio).
- `ReconnectPolicyTest`: sequência de esperas e teto.
- `DashboardViewModelTest`: transições de estado de conexão (`CONNECTING → CONNECTED → STALE → DISCONNECTED`, e `UNAUTHORIZED` sem retentativa).
- `ClipboardFilterTest`: texto vazio, tamanho máximo, aparência de segredo (positivos e negativos), clipe marcado como sensível.
- `PhoneHistoryStoreTest`: duplicata sobe para o topo, limite de 100 itens, expiração de 24 h, limite de 20 fixados, ida e volta da criptografia (com cifra falsa nos testes).
- `PasswordFieldDetectorTest`: todas as variações de `inputType` de senha bloqueiam; campos comuns não.
- `ClipboardPanelViewModelTest`: abas, busca com atraso, estados offline/desativado/token inválido, busca do texto completo quando `truncated` e **nenhuma colagem da prévia** se a busca falhar.
- `PowerProfileSelectorTest`, `DisplayModeTest`, `PollingSchedulerTest` e `StaleThresholdTest` (seção 10.11).
- `PairingCodeTest`: aceita minúsculas e hífen e rejeita tamanho errado. O `PairingParserTest` agora trata `code=` no lugar de `token=`.

### 13.3 Critérios de aceite (checklist final)

**Agente**
- [ ] `python -m painelmac run` sobe o servidor e imprime IP, porta e QR code.
- [ ] `curl -H "Authorization: Bearer <token>" http://localhost:8765/api/v1/stats` devolve JSON válido.
- [ ] Sem token, `/api/v1/stats` devolve `401` com o formato de erro da seção 7.7.
- [ ] O disco principal reporta uso coerente com o Finder (volume `/System/Volumes/Data`).
- [ ] O consumo do agente fica baixo em repouso (meta: abaixo de 2% de CPU com intervalo de 1 s).
- [ ] `install.sh` instala o serviço; após reiniciar sessão, o agente sobe sozinho.
- [ ] Todos os testes do `pytest` passam e `ruff check` não acusa erros.
- [ ] Com `clipboard.enabled = false`, o agente não lê a área de transferência e as rotas respondem `409`.
- [ ] Com o recurso ligado, copiar um texto no Mac faz o item aparecer em `GET /api/v1/clipboard` em até 1 s.
- [ ] Texto copiado de um gerenciador de senhas, ou que pareça um segredo, **não** entra no histórico.
- [ ] Reiniciar o agente zera o histórico, e nada é gravado em disco nem em log.
- [ ] O disco principal é o `/System/Volumes/Data` (460 GiB no Mac do usuário), sem `Recovery`, `CoreSimulator` nem volumes de sistema.
- [ ] `painelmac pair` imprime o código e o QR; o código vale uma vez e por 5 minutos; `painelmac devices revoke` derruba o dispositivo.
- [ ] `install.sh` escolhe o Python 3.13, recusa o `/usr/bin/python3` e cria o atalho `~/.local/bin/painelmac`.

**Painel web**
- [ ] Abre no navegador do celular, pede o token e passa a atualizar em tempo real.
- [ ] Reconecta sozinho ao desligar e religar o agente.

**App Android**
- [ ] Compila com `./gradlew assembleDebug` sem erros nem avisos de API removida.
- [ ] Pareia por QR code, por descoberta e manualmente.
- [ ] Mostra medidores e gráficos atualizando a cada segundo.
- [ ] Mostra corretamente os estados `CONNECTED`, `STALE`, `DISCONNECTED` e `UNAUTHORIZED`.
- [ ] Dispara notificações de alerta respeitando duração mínima, histerese e cooldown.
- [ ] Serviço em primeiro plano mantém alertas com o app fechado.
- [ ] (Opcional; pode não se aplicar ao Fire OS 7) Widget exibe dados e a mensagem "Sem conexão" quando o Mac está offline.
- [ ] Funciona em retrato e paisagem, em tema claro e escuro, sem travar na rotação.
- [ ] Todos os testes unitários passam com `./gradlew test`.
- [ ] O teclado **Painel Mac** aparece na lista de teclados do Android e pode ser ativado e selecionado pela tela guiada.
- [ ] Em um app de notas, tocar na caixa de texto, trocar para o Painel Mac e tocar em um item do Mac **insere o texto**.
- [ ] Em campos de senha, a colagem fica **bloqueada** com aviso.
- [ ] O botão 🌐 volta ao teclado anterior; ⌫, espaço e Enter funcionam.
- [ ] Mac offline, recurso desligado no Mac e token inválido mostram mensagens corretas na aba Mac.
- [ ] O histórico do celular só registra itens enquanto o Painel Mac é o teclado ativo, e os arquivos locais estão criptografados.
- [ ] O teclado não faz requisições de rede para nada além do Mac pareado e nunca lê o que o usuário digita.
- [ ] No Fire HD 8 (Fire OS 7.3.3.1): instala por APK, pareia por código sem Google Play Services e abre em tela cheia e em paisagem.
- [ ] `./gradlew :app:dependencies` não lista nenhuma dependência `play-services-*`.
- [ ] No modo "Sob demanda", com a tela apagada, o agente não recebe nenhuma requisição.
- [ ] Os critérios de aceite do modo painel (seção 10.11) e das imagens (seção 5.5) passam.

---

## 14. Fases de execução (ordem obrigatória)

| Fase | Entrega | Verificação antes de avançar |
|------|---------|------------------------------|
| **0** | Confirmar o Python 3.13 para o agente (`install.sh`, seção 6.9). **Nada de Android SDK local** | Fase sem interrupção: segue direto para a Fase 1 |
| **1** | Esqueleto do repositório, `.gitignore`, `LICENSE`, `README` inicial, `CHANGELOG.md`, `contracts/` com JSONs de exemplo e CI (`.github/workflows/ci.yml`) | Estrutura da seção 4 criada; CI roda vazio sem erro |
| **2** | Agente: `config.py`, `models.py`, `collector.py`, `history.py` + testes | `pytest` verde nesses módulos |
| **3** | Agente: `security.py`, `devices.py` (pareamento e tokens por dispositivo, seções 7.11 e 8.8), `server.py` (REST + WebSocket, com ritmo por cliente e janela agregada da seção 7.10), `pairing.py`, `__main__.py` | `test_api.py` verde; `curl` manual funcionando |
| **4** | Agente: `discovery.py` (mDNS), logs com rotação, encerramento limpo | Serviço anunciado; `Ctrl+C` encerra sem erro |
| **4B** | Agente: `clipboard.py`, rotas e WebSocket da seção 7.9, comandos `painelmac clipboard on/off/status/clear`, `test_clipboard.py` | `pytest` verde; copiar texto no Mac aparece em `GET /api/v1/clipboard`; o tratamento de `accessBehavior` é coberto por teste automatizado com leitor falso (o comportamento do macOS 27.2.1 é conferido depois da entrega) |
| **4C** | Agente: imagens na área de transferência (seção 5.5) | `pytest` verde; copiar uma captura no Mac gera um item `image` com miniatura |
| **5** | Painel web completo (incluindo WB-08 e, se a fase 4C estiver pronta, IM-09) | Abre e atualiza no navegador |
| **6** | Scripts `install.sh`, `uninstall.sh`, `plist` | Roteiro de instalação coerente e com caminhos absolutos |
| **7** | Android: projeto base, tema, navegação, `SettingsStore`, DTOs, `ApiClient`, `StatsSocket` + testes | `./gradlew test` verde |
| **8** | Android: Lista de Macs, pareamento (QR, descoberta, manual) | Fluxos tratam todos os erros previstos |
| **9** | Android: Painel, detalhes, gráficos, processos | Telas completas e acessíveis |
| **10** | Android: `AlertEngine`, notificações, serviço em primeiro plano, configurações | `AlertEngineTest` verde |
| **10B** | Android: teclado de colagem (seção 10.10), tela de ativação, histórico do celular criptografado e testes | Testes de área de transferência verdes; o teclado seleciona e cola em um app de notas |
| **10C** | Android: modo painel dedicado e perfis de energia (seção 10.11) e requisitos do Fire OS (seção 10.12) | `PowerProfileSelectorTest` e demais testes verdes; o painel abre em tela cheia e em paisagem no tablet |
| **10D** | Android: imagens no teclado (seção 5.5) | Testes de imagem verdes; a imagem do Mac aparece como miniatura e cola ou compartilha |
| **11** | Android: widget Glance (**opcional**; pode ser pulada, pois o aparelho-alvo pode não exibir widgets) | Compila e atualiza |
| **12** | Documentação final (`README`, `API`, `SEGURANCA`, `AMBIENTE`, `DECISOES`) e revisão do checklist da seção 13.3 | Todos os itens marcados ou justificados em `DECISOES.md` |
| **13** (opcional) | HTTPS com fixação do certificado (seção 9.1) | O app recusa certificado diferente e o WebSocket funciona por `wss` |

---

## 15. Padrões de qualidade do código

- **Python:** tipagem estática em todas as funções públicas; `ruff` para estilo; sem variáveis globais mutáveis fora do estado do servidor; funções pequenas e com uma responsabilidade.
- **Kotlin:** sem `!!`; estado imutável (`data class`); `StateFlow` exposto como somente leitura; corrotinas com escopo correto (`viewModelScope`, `lifecycleScope`) e cancelamento tratado; sem strings fixas na interface (usar `strings.xml`).
- Comentários curtos e úteis em português explicando o **porquê** de decisões não óbvias (por exemplo, a escolha de `/System/Volumes/Data`).
- Commits sugeridos por fase, com mensagens em português no imperativo.

---

## 16. Lista de verificação para a IA antes de entregar

1. Todos os arquivos da estrutura (seção 4) existem e têm conteúdo completo.
2. Nenhum `TODO`, `...` ou código omitido.
3. Contrato da API idêntico entre agente, painel web e app (nomes de campos, tipos, `null`).
4. Todas as regras de negócio da seção 8 estão implementadas **e** cobertas por teste quando indicado.
5. Instruções de instalação do README foram seguidas mentalmente do zero, sem passos faltando.
6. `docs/DECISOES.md` lista tudo o que foi decidido fora desta especificação.
7. A área de transferência obedece a **todas** as regras de privacidade da seção 8.7 (opt-in, só texto por padrão, só memória, filtros, campos de senha, sem log de conteúdo).
8. As decisões do ambiente real (seção 3.1) foram aplicadas: Python 3.13, disco `/System/Volumes/Data` com exceção para `nobrowse`, nenhuma dependência `play-services-*`, `abiFilters` com `armeabi-v7a` e `arm64-v8a`.
9. Os valores de energia (seção 10.11) são constantes configuráveis, com testes.
10. Nenhum trecho ainda fala em "token fixo" ou "token global": a autenticação é por dispositivo (seção 8.8).

---

## 17. Engenharia, versionamento e entrega

### 17.1 Padrões de arquitetura
- **Agente (Python):** *ports & adapters* (arquitetura hexagonal): o código específico do macOS fica atrás de interfaces (`PasteboardReader` e uma interface equivalente para o `Collector`), e os testes rodam sem o macOS. O coletor **publica** cada amostra e os WebSockets **assinam** (publish/subscribe). Injeção de dependências com o `Depends` do FastAPI. Os **modelos Pydantic são a única definição do contrato**; exportar o OpenAPI para `docs/openapi.json`.
- **Android (Kotlin):** MVVM com fluxo de dados unidirecional (`UiState` imutável, eventos que sobem, ViewModel como única fonte do estado da tela), *Repository* como fonte única da verdade, classes seladas para resultados e estados, regras de negócio **puras** em `domain/` (sem dependência de Android) e injeção manual por `AppContainer`.

### 17.2 Contratos compartilhados
Pasta `contracts/` com um JSON de exemplo para cada resposta e mensagem (`stats.json`, `info.json`, `history.json`, `processes.json`, `clipboard_list.json`, `clipboard_item.json`, `pair_response.json`, `ws_stats_message.json`, `error.json`). Os testes do `pytest` validam esses JSONs com os modelos Pydantic, e os testes do Android os desserializam. Mudou o contrato, muda o JSON, e o teste dos dois lados quebra.

### 17.3 Versionamento
SemVer para o agente e para o app; `api_version` (seção 7.10); `CHANGELOG.md` no formato *Keep a Changelog*; mensagens de commit em *Conventional Commits*.

### 17.4 Modo demonstração
`painelmac run --demo` (a opção `--demo` faz o agente gerar números fictícios em vez de ler o Mac; `--demo-seed N` torna a sequência repetível). Serve para desenvolver o app sem depender do Mac, testar o tablet e gerar capturas de tela para o README.

### 17.5 Diagnóstico
- **Agente:** `painelmac diagnose` imprime versões, configuração **sem segredos**, permissões dos arquivos, estado do firewall, porta e acesso à área de transferência.
- **App:** tela de diagnóstico (AP-20) com versões do app, do agente e da API, latência, estado da conexão, perfil de energia ativo e um log de depuração que pode ser exportado, **sem** tokens, códigos nem conteúdo copiado.

### 17.6 Integração contínua e qualidade
- `.github/workflows/ci.yml` com dois jobs: `agent` (Ubuntu: `ruff` e `pytest`, usando o leitor falso) e `android` (Ubuntu: JDK 17, `./gradlew test assembleDebug` e publicação do APK como *artifact* do workflow, para baixar na página do Actions; `assembleRelease` só se existirem os *secrets* `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD`).
- `.github/dependabot.yml` para `pip` e `gradle`, e `pip-audit` no job do agente.
- `ktlint` ou `detekt` no Android.
- O README ganha o selo do CI e capturas de tela geradas no modo demonstração.

### 17.7 Entrega do Android
- **Backup:** `android:allowBackup="false"`, com `dataExtractionRules` e `fullBackupContent` excluindo tudo. Os arquivos criptografados com a chave do `Keystore` não abrem em outro aparelho, e restaurar um backup faria o app falhar.
- **Assinatura:** `signingConfigs.release` lê `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD` de variáveis de ambiente (ou do `~/.gradle/gradle.properties`). A keystore fica **fora do Git** (`.gitignore` com `*.jks`, `*.keystore` e `local.properties`). O `docs/AMBIENTE.md` explica como gerar a keystore com `keytool -genkeypair` (explicando cada opção usada).
- **Compilações:** `assembleDebug` para o uso diário e `assembleRelease` assinado, com R8 ligado e regras para `kotlinx-serialization`.

### 17.8 Entrega do agente
Ponto de entrada em `pyproject.toml`, atalho `~/.local/bin/painelmac` criado pelo `install.sh`, logs com rotação e o serviço do `launchd` (seção 6.9).

### 17.9 Segurança complementar
Dependências com versões fixas, `pip-audit` e Dependabot (seção 17.6), e a seção própria sobre a área de transferência em `docs/SEGURANCA.md`.

### 17.10 Documentação mínima
`README.md`, `docs/API.md`, `docs/SEGURANCA.md`, `docs/DECISOES.md`, `docs/AMBIENTE.md` e `CHANGELOG.md`.

### 17.11 `docs/AMBIENTE.md` (conteúdo obrigatório)
1. A tabela da seção 3.1 (Mac e tablet).
2. **Preparação do Android (OPCIONAL, só se o usuário quiser compilar localmente; a compilação oficial é no GitHub Actions), por um de dois caminhos:**
   - **A (recomendado, com IDE e depurador):** Android Studio, instalado com `brew install --cask android-studio`, depois de conferir com `brew info --cask android-studio` e `ls /Applications`. Abrir uma vez para baixar o SDK e definir `ANDROID_HOME=$HOME/Library/Android/sdk` no `~/.zshrc`.
   - **B (leve, sem IDE):** ferramentas de linha de comando do SDK (`brew install --cask android-commandlinetools`), depois `sdkmanager --licenses` e `sdkmanager "platform-tools" "platforms;android-<N>" "build-tools;<V>"`, descobrindo os nomes exatos com `sdkmanager --list`. Conferir o caminho de instalação com `brew --prefix` e `ls` antes de definir `ANDROID_HOME`.
   - O `adb` já existe pelo Homebrew (`/opt/homebrew/bin/adb`); se o `platform-tools` do SDK também for instalado, escolher qual fica primeiro no `PATH` e registrar em `DECISOES.md`.
3. **JDK 17 atualizado:** procurar com `brew search temurin` e instalar a versão 17 mais recente; apontar o `JAVA_HOME` com `/usr/libexec/java_home -v 17`.
4. **Regra de segurança da instalação:** antes de **qualquer** instalação, listar o que será instalado e verificar caminhos e versões com `which`, `ls` e `brew info`; nunca rodar nada com `sudo` sem avisar e explicar.
5. Como conectar o Fire HD 8 por ADB (Opções do dispositivo: tocar 7 vezes em "Número de série", ativar a Depuração ADB e aceitar a janela no tablet), e como gerar a keystore de assinatura.

### 17.12 Repositório no GitHub (pré-requisitos, feitos pelo usuário uma única vez)

1. Criar um repositório (sugestão: `smacena/painel-mac`), com a branch padrão `main`, **vazio** (sem README, `.gitignore` nem licença) e com este arquivo na raiz. Privado ou público: ambos servem.
2. **GitHub Actions habilitado** (Settings → Actions → General → permitir ações) e, em *Workflow permissions*, **Read and write** (para publicar artefatos e *releases*).
3. Os jobs rodam em **`ubuntu-latest`**: os runners já trazem JDK, Android SDK e Gradle. Não usar runner macOS (consome muito mais minutos).
4. **Secrets opcionais**, só para o APK de *release* assinado: `KEYSTORE_BASE64` (a keystore em base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS` e `KEY_PASSWORD`. Sem eles, o CI publica o APK de *debug*, que já instala no Fire.
5. **Gradle wrapper:** a IA não consegue gerar o `gradle-wrapper.jar` (é binário). O workflow deve criar o wrapper (`gradle wrapper --gradle-version <versão exigida pelo AGP>`) quando `android/gradlew` ou o `.jar` não existirem, e usar o `./gradlew` depois.
6. O workflow `ci.yml` roda em cada *push* e *pull request* e publica o APK como *artifact* (retenção de 30 dias). Um *push* de tag `v*` cria uma *release* com o APK anexado.
7. O APK é baixado pela aba **Actions** (ou **Releases**) do repositório e instalado no Fire HD 8.
8. Entregar também `.github/dependabot.yml` e um `.gitignore` que cubra Python, Gradle, `*.jks`, `*.keystore` e `local.properties`.
