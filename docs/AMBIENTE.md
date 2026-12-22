# Ambiente real e preparação

Levantado por diagnóstico em 20/12/2026. Não adivinhe versões nem caminhos.

## Mac (agente)

| Item | Valor |
|---|---|
| Máquina | MacBook Air (`MacBookAir10,1`), Apple M1, 8 núcleos, 16 GB |
| Sistema | macOS 27.2.1 (build 26B131), arm64 |
| Homebrew | `/opt/homebrew`; `python@3.13` (3.13.5), `python@3.14`, `android-platform-tools` (adb) |
| Pythons | Homebrew 3.13.5 e 3.14.0; python.org 3.13.5; Xcode 3.9.6 em `/usr/bin/python3` (**não usar**) |
| Java | JDK 17.0.7 (Oracle) — atende ao mínimo; prefira um 17 mais recente para compilar local |
| Android Studio/SDK | **Não instalados** — e não precisam: o APK compila no GitHub Actions |
| Rede | Wi-Fi `en0`, nome `.local` do Mac (genérico aqui: `nome-do-mac.local`), porta 8765 livre |
| Firewall | **Ligado** (bloquear tudo: desligado; furtivo: desligado) |
| Energia | Na tomada nunca dorme; na bateria dorme em 1 min |
| Disco | `/System/Volumes/Data`: 460 GiB, 89% usado — é o disco principal exibido |

## Tablet (painel)

| Item | Valor |
|---|---|
| Aparelho | Amazon Fire HD 8 |
| Sistema | Fire OS 7.3.3.1 (Android 9, API 28) |
| Google | Sem Play Services e sem Play Store |
| Instalação | APK manual ("fontes desconhecidas") ou `adb install -r` |

## Regras derivadas

1. **Instalação principal no Mac é o app** (`PainelMac.dmg` da release
   `latest` — build mais novo da `main` — ou de uma `vX.Y.Z` estável;
   agente embutido, sem Python). A `v1.0.0` antiga é histórica. A alternativa `install.sh`
   usa **Python 3.11–3.13** (recomendado 3.13; `requires-python = ">=3.11,<3.14"`), escolhido
   nesta ordem: `$PAINELMAC_PYTHON`, `/opt/homebrew/bin/python3.13`,
   python.org 3.13, `python3` do PATH; recusa `/usr/bin/python3` e o
   3.14. `PAINELMAC_HOME`/`PAINELMAC_PORT` definidos na instalação são
   gravados no plist do launchd.
2. **Disco principal é `/System/Volumes/Data`**, mesmo com a marca
   `nobrowse`; Recovery e volumes do simulador ficam fora da lista.
3. **APK no GitHub Actions** (`ubuntu-latest`, JDK 17). Nada de Android SDK
   local por padrão.
4. **Firewall:** na primeira execução, permita o Python no aviso do macOS.
   Alternativa manual (exige `sudo`; confira antes o caminho real com
   `python -c "import os, sys; print(os.path.realpath(sys.executable))"`):

   ```bash
   sudo /usr/libexec/ApplicationFirewall/socketfilterfw --add <caminho-do-python>
   sudo /usr/libexec/ApplicationFirewall/socketfilterfw --unblockapp <caminho-do-python>
   ```

   `--add` cadastra o programa na lista do firewall; `--unblockapp` libera
   as conexões de entrada dele.
5. **Atalho** `~/.local/bin/painelmac` (já está no `PATH`).
6. **IP muda:** prefira o nome `.local` do Mac (ex.: `nome-do-mac.local`)
   ou reserve o IP no roteador.

## Compilar o Android localmente (opcional)

Só se quiser; o caminho oficial é o Actions. Antes de instalar qualquer
coisa, confira com `which`, `ls` e `brew info`; nunca rode `sudo` sem
entender o comando.

- **Com IDE:** `brew install --cask android-studio` (confira antes com
  `brew info --cask android-studio` e `ls /Applications`), abra uma vez
  para baixar o SDK e defina `ANDROID_HOME=$HOME/Library/Android/sdk`.
- **Leve:** `brew install --cask android-commandlinetools`, depois
  `sdkmanager --licenses` e os pacotes que `sdkmanager --list` mostrar
  (`platform-tools`, `platforms;android-35`, `build-tools;35.0.0`).
- **JDK 17 atualizado:** `brew search temurin`, instale o 17 mais recente e
  aponte `JAVA_HOME` com `/usr/libexec/java_home -v 17`.
- O `adb` do Homebrew já existe; se instalar o `platform-tools` do SDK,
  escolha qual vem primeiro no `PATH`.

## Fire HD 8 por ADB

Configurações → Opções do dispositivo: toque 7 vezes em "Número de série",
ative **Depuração ADB**, conecte o cabo e aceite a janela no tablet. Depois:
`adb install -r app-debug.apk` (na troca de chave de assinatura,
 desinstale antes: `adb uninstall br.dev.painelmac` — ver abaixo).

## Assinatura do APK: chave debug versionada (padrão) e release (opcional)

### Debug versionado — o padrão publicado

O CI publica o **`app-debug.apk`** assinado com uma chave debug
**versionada no repositório** (`android/keystore/debug.keystore`,
alias `androiddebugkey`, senhas `android`), gerada uma única vez pelo
workflow manual **Generate debug keystore** (aba Actions). A
fingerprint SHA-256 do certificado fica em
`android/keystore/debug-cert-sha256.txt` e o CI confere o APK contra
ela a cada build — se divergir, o CI falha em vez de publicar APK
com chave trocada.

Por que versionar uma chave? Ela é pública de propósito (senha
conhecida, sem valor de segurança): o que ela compra é
**estabilidade**. Todo build debug usa a mesma chave, então o Fire
atualiza por cima, mantendo dados e pareamento. O risco aceito (ver
`DECISOES.md`): qualquer pessoa pode assinar um APK que o Android
aceita como atualização deste app — aceitável para uso pessoal num
aparelho só; a assinatura release abaixo existe para quando isso
importar.

> ⚠️ **Troca de chave, uma única vez:** instalações feitas antes da
> chave versionada (assinadas com a chave debug aleatória do runner
> da época) não atualizam por cima. Desinstale o app uma vez
> (**perde o pareamento salvo**), instale o APK novo e pareie de
> novo. Daí em diante, atualização é por cima. O mesmo vale ao
> trocar entre debug e release.

### Release assinado — opt-in por secrets

Com os quatro secrets cadastrados no repositório (Settings →
Secrets and variables → Actions), o CI passa a publicar o
**`app-release.apk`** assinado como arquivo principal, em vez do
debug:

| Secret | Conteúdo |
|---|---|
| `KEYSTORE_BASE64` | a keystore `.jks` em base64 (`base64 -i painel-mac.jks`) |
| `KEYSTORE_PASSWORD` | senha da keystore |
| `KEY_ALIAS` | alias da chave |
| `KEY_PASSWORD` | senha da chave |

Detalhes do desenho: os secrets só são injetados em evento de
publicação (push na `main`/tag ou dispatch manual na `main`/tag) —
PR sempre compila sem eles; secret parcial (1–3 de 4) falha o CI com
mensagem clara; a keystore decodificada vive só num arquivo
temporário do runner e é apagada no fim do job; o CI confere que o
certificado do release é diferente do debug. Sem nenhum secret, nada
muda: publica o debug. Gerar a keystore release (fora do Git — o
`.gitignore` barra `*.jks`/`*.keystore`, com a única exceção da
chave debug pública commitada pelo workflow):

```bash
keytool -genkeypair -v -keystore painel-mac.jks -alias painelmac \
  -keyalg RSA -keysize 2048 -validity 10000
```

`-genkeypair` gera o par de chaves; `-keystore` é o arquivo (guarde
fora do Git e com backup: perder a chave = nunca mais atualizar por
cima); `-alias` nomeia a chave; `-validity` é em dias. Depois
cadastre os secrets e faça um push: o próximo `latest` já traz o
`app-release.apk`. Lembre da desinstalação única no Fire ao trocar
de chave.

## Certificado estável do app do Mac (opcional, A5)

Sem certificado, o `PainelMac.app` é assinado ad-hoc e a identidade
dele muda a cada build: cada DMG novo pode reperguntar Gatekeeper,
firewall e item de login. Com um certificado autoassinado estável
nos secrets do CI, a identidade fica fixa e as atualizações mantêm
firewall e **Iniciar no login**. A primeira abertura continua
exigindo **Ajustes → Privacidade e Segurança → Abrir Mesmo Assim**
(sem notarização, certificado autoassinado não muda isso).

Criar o certificado no Mac (uma vez):

1. Abra o **Acesso às Chaves** (Keychain Access).
2. Menu **Acesso às Chaves → Assistente de Certificado → Criar um
   Certificado…**
3. Nome: `Painel Mac Signing` (ou outro; anote o nome exato).
   Tipo de Identidade: **Raiz Autoassinada**. Tipo de Certificado:
   **Assinatura de Código**. Marque **Permitir que eu substitua os
   padrões** se quiser validade longa (ex.: 3650 dias); senão vale o
   padrão do assistente.
4. Conclua. O certificado e a chave privada ficam no chaveiro
   `login`, categoria **Meus Certificados**.
5. Clique com o botão direito no certificado → **Exportar…** →
   formato **Troca de Informações Pessoais (.p12)**, defina uma
   senha forte para o arquivo. Guarde o `.p12` e a senha fora do
   Git, com backup: trocar de certificado depois muda a identidade
   do app de novo (firewall/login reperguntam uma vez).
6. Cadastre os secrets no GitHub (Settings → Secrets and variables
   → Actions):
   - `MACOS_CERT_P12_BASE64`: o `.p12` em base64
     (`base64 -i painel-mac-signing.p12 | pbcopy`);
   - `MACOS_CERT_PASSWORD`: a senha do `.p12` do passo 5.
   - Opcional, em **Variables**: `MACOS_CODESIGN_IDENTITY` com o
     nome exato do certificado, se o `.p12` tiver mais de um. Sem a
     variável, o CI deriva a identidade do keychain temporário.
7. Faça um push (ou rode o CI manualmente na `main`): o job
   `macos-app` importa o certificado num keychain temporário, assina
   com ele (`CODESIGN_IDENTITY` no `build-app.sh`), confere que o
   app não saiu ad-hoc e apaga o keychain no fim. Em PR os secrets
   não são injetados e o build sai ad-hoc, como antes.

Localmente, `CODESIGN_IDENTITY="Painel Mac Signing"
./macos-app/build-app.sh` assina com o certificado do seu chaveiro;
sem a variável, ad-hoc.

## CI (resumo)

`.github/workflows/ci.yml`, jobs em ordem de dependência:

- **`agent`** (ubuntu): ruff, mypy, pytest (cobertura com piso via
  `addopts` do `pyproject.toml`), sintaxe de web/scripts/contratos,
  drift de dependências, `pip-audit==2.10.1` nos dois requirements,
  sem `|| true`. Cache pip ligado.
- **`android-smoke`** (ubuntu, `needs: agent`, só leitura): emulador
  API 28 x86_64 com KVM (Fire OS 7 = Android 9), roda
  `connectedDebugAndroidTest`. Não publica nada.
- **`android`** (ubuntu, `needs: [agent, android-smoke]`): grep de
  trava no IME (nenhuma leitura de texto do campo), wrapper 8.13
  validado (`wrapper-validation`) + cache do Gradle, `test`,
  `lintDebug`, `detekt`, `assembleDebug`/`assembleRelease`, ausência
  de `play-services` nas duas classpaths, fingerprint do APK debug
  conferida contra a versionada, attestation de provenance em push,
  artifact quando a cota permite (`continue-on-error`) e publicação
  do APK.
- **`macos-app`** (`macos-15`, `needs: agent`): compila
  `.app`/`.dmg` (ad-hoc ou certificado estável dos secrets), smoke
  forte (`--version`, assinatura, `minos`, DMG montado, agente real
  com pareamento + `/info`, demo), `pip-audit` do venv de build,
  attestation em push e publicação do DMG.
- **`release-notes`** (finalizador): confere marcador de commit, tag
  e arquivos publicados (baixando os assets), gera e sobe o
  `SHA256SUMS` e só então as notas afirmam APK+DMG+`SHA256SUMS` do
  mesmo commit.

Canais e proteções:

- **`latest`** é a pré-release móvel da `main`: cada publicação
  recria a release e move a tag para o commit atual (nenhum arquivo
  de commit anterior sobrevive misturado). **`vX.Y.Z`** é imutável:
  se a release da tag já existe de outro commit, a publicação falha
  — nunca `--clobber` nela. A **`v1.0.0`** antiga é histórica e não
  recebe mais arquivos. Dispatch manual do CI na `main`/tag também
  publica; em branch comum, só testa.
- **Notas parciais honestas:** cada job afirma só o seu arquivo; o
  finalizador afirma os dois + `SHA256SUMS` depois de conferir.
  Execução velha não sobrescreve um `latest` mais novo (marcador de
  commit nas notas + comparação de ancestralidade).
- **Token e secrets em PR:** checkout com
  `persist-credentials: false` em todos os jobs; `GH_TOKEN` só nos
  passos de publicação; secrets de assinatura (Android e Mac) só
  injetados em evento de publicação. PR compila sem eles.
- **Corrida entre publicações:** grupo de concorrência
  `painel-mac-release` com `queue: max` nos jobs que publicam e no
  finalizador — publicar nunca corre em paralelo, nem main × tag.
- **Workflows manuais** (`workflow_dispatch`, únicos com
  `contents: write` para commitar na `main`): **Generate debug
  keystore** (chave debug + fingerprint, idempotente, nunca
  regenera) e **Generate Gradle wrapper** (wrapper 8.13
  versionado). Commit feito com `GITHUB_TOKEN` não dispara o CI:
  depois de rodá-los, rode o CI manualmente na `main` ou faça o
  próximo push.

O comportamento real no Mac (Gatekeeper, firewall, login item,
clipboard) continua sendo conferido manualmente no aparelho
(checklist em `DECISOES.md`).
