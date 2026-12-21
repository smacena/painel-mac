# PainelMac.app — agente como aplicativo macOS

Casca de barra de menus em Swift com o agente Python embutido
(PyInstaller, onedir). O usuário não precisa de terminal nem do Python
instalado: baixa o `PainelMac.dmg` da release, arrasta para Aplicativos
e abre. Este é o caminho principal de instalação no Mac; o
`agent/scripts/install.sh` (launchd) é a alternativa para quem prefere
serviço sem app.

## Instalar (usuário)

1. Baixe o `PainelMac.dmg` da release `v1.0.0` do repositório.
2. Abra o DMG e **arraste o PainelMac para a pasta Aplicativos**.
   Não rode o app de dentro do DMG nem da pasta Downloads: o macOS
   executa apps baixados de um caminho temporário aleatório
   (*translocation*), e nesse estado o item de início no login e as
   permissões (rede local/firewall) não grudam — cada abertura parece
   um app novo. Mover para Aplicativos resolve.
3. Na primeira abertura o Gatekeeper bloqueia (app sem notarização,
   ver abaixo): **Ajustes do Sistema → Privacidade e Segurança →
   Abrir Mesmo Assim**. Depois disso abre normal.
4. O ícone aparece na barra de menus. Em **Mostrar código de
   pareamento…** pegue o código e digite no tablet/celular.
5. Opcional: **Iniciar no login** no menu. Se o macOS pedir aprovação,
   o próprio menu leva a **Ajustes → Geral → Itens de Início de
   Sessão** — aprove lá. (Isso só funciona com o app em Aplicativos,
   pelo motivo do passo 2.)

Se o firewall perguntar se o PainelMac pode aceitar conexões de
entrada, clique em **Permitir** — é assim que o tablet fala com ele.

## O que o app faz

- Ícone na barra de menus (sem ícone no Dock, `LSUIElement`).
- Inicia o agente embutido como processo filho e o encerra ao sair
  (SIGTERM, com SIGKILL após 5 s, sem travar a interface). Crash
  reinicia com limite de 3 tentativas e espera crescente; o contador
  só zera após 60 s de saúde contínua. Ao subir o filho, o app passa
  `PAINELMAC_PARENT_PID=<pid do app>` no ambiente: se o app morrer
  feio (crash/kill), o agente percebe que o pai sumiu e sai sozinho,
  em vez de virar órfão segurando a porta.
- Se já houver um agente respondendo (ex.: instalação via
  `install.sh`/launchd), não sobe um segundo: só acompanha o estado.
  A sondagem inicial espera alguns segundos para não duplicar um
  agente externo lento para subir. Se o agente externo morrer e não
  voltar (~15 s), o app **assume** com o agente embutido — a
  configuração e os dispositivos pareados são os mesmos
  (`~/.painel-mac/`, ou `$PAINELMAC_HOME`).
- Menu (atualizado a cada abertura): estado e porta, **Mostrar código
  de pareamento** (com botão de copiar), **Abrir painel web**,
  **Histórico da área de transferência** (liga/desliga com confirmação
  de privacidade), **Iniciar no login** (`SMAppService`, macOS 13+),
  **Reiniciar agente** (ou **Iniciar agente**, se ele estiver parado;
  itens que dependem do agente desabilitam com ele parado), Sobre e
  Sair. Com agente externo, o menu avisa que quem serve é o outro
  processo.
- Configuração, dispositivos e logs são os mesmos da CLI:
  `~/.painel-mac/` e `~/Library/Logs/painel-mac/` (o log do processo
  filho, `app-agent.log`, rotaciona em 1 MB e fica com permissão 0600).

## Build

No Mac (Xcode + Python 3.11–3.13 **arm64**) ou no CI (`macos-15`, job
`macos-app`, que também roda smoke tests e publica o DMG na release):

```bash
./macos-app/build-app.sh            # .app + .dmg em macos-app/dist/
./macos-app/build-app.sh --no-dmg   # só o .app
./macos-app/build-app.sh --skip-agent  # reaproveita dist/painelmac-agent
./macos-app/build-app.sh --dry-run  # valida estrutura (qualquer SO)
```

O build valida o Python (3.11–3.13, arm64 — Python x86_64/Rosetta
geraria um agente Intel que não roda no M1) e o venv de build
(`.build-venv/`, recriado se inválido). PyInstaller gera
`dist/painelmac-agent/`, `swiftc` compila a casca (arm64, macOS 13+),
o ícone é desenhado por código com o Python do venv
(`generate_icon.py` + `iconutil`; se o ícone não gerar, o build
falha), o bundle é montado com `Info.plist` gerado via `plistlib`
(incluindo `NSBonjourServices: _painelmac._tcp`) e assinado **ad-hoc**
(`codesign -s -`, só nos arquivos Mach-O, com
`codesign --verify --deep --strict` no fim), e o DMG é criado com
`hdiutil` (app + atalho para Aplicativos).

## Assinatura, identidade e Gatekeeper

Sem conta paga da Apple não há notarização nem Developer ID: a
assinatura é **ad-hoc**. Consequências práticas:

- Na primeira abertura o macOS bloqueia; libere uma vez em **Ajustes
  do Sistema → Privacidade e Segurança → Abrir Mesmo Assim**.
- A identidade do app para o sistema é o hash da assinatura ad-hoc,
  que muda a cada build. Por isso cada DMG novo pode pedir a
  liberação do Gatekeeper de novo e pode fazer o firewall perguntar
  outra vez. Não é defeito do download.
- Saída alternativa, se o botão "Abrir Mesmo Assim" não aparecer:
  remover o atributo de quarentena no Terminal —

  ```bash
  xattr -dr com.apple.quarantine /Applications/PainelMac.app
  ```

  Isso diz ao macOS "eu sei de onde veio"; só faça com o DMG baixado
  da release oficial deste repositório.

## Arquivos

| Arquivo | Papel |
|---|---|
| `Sources/PainelMacMenuBar/main.swift` | Casca AppKit (menu, processo filho, login item) |
| `agent_entry.py` | Entrada da CLI embutida (mesma `painelmac`) |
| `painelmac-agent.spec` | Receita do PyInstaller (onedir, web embutida) |
| `generate_icon.py` | Ícone desenhado com Pillow |
| `build-app.sh` | Monta `.app` e `.dmg` |
