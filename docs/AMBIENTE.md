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
| Rede | Wi-Fi `en0`, nome `MacBook-Air-de-Sandro.local`, porta 8765 livre |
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
   `v1.0.0`, agente embutido, sem Python). A alternativa `install.sh`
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
6. **IP muda:** prefira `MacBook-Air-de-Sandro.local` ou reserve o IP no
   roteador.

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
`adb install -r app-debug.apk`.

## Keystore de assinatura (release, opcional) — estado real do CI

Hoje o CI publica **o APK debug** (na release `v1.0.0` e, quando a cota
permite, como artifact). Ele também roda `assembleRelease` **sem
assinatura**, só para validar R8/shrink a cada build; esse APK release
**não é publicado** e, sem assinatura, nem instala.

O `android/app/build.gradle.kts` já sabe assinar o release se as variáveis
de ambiente `KEYSTORE_PATH`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` e
`KEY_PASSWORD` estiverem presentes — mas o workflow **ainda não** decodifica
nenhum secret nem define essas variáveis. Ou seja: cadastrar secrets
`KEYSTORE_BASE64` etc. no GitHub, sozinho, **não assina nada**. Para passar
a publicar release assinado é preciso, numa mudança futura do CI:

1. gerar a keystore (comando abaixo) e guardá-la fora do Git;
2. cadastrar os secrets no repositório;
3. adicionar ao workflow o passo que decodifica a keystore para um arquivo
   temporário e exporta as quatro variáveis acima para o Gradle;
4. publicar o `app-release.apk` em vez do debug.

Atenção à troca de assinatura: o Fire já tem o APK debug instalado. Um APK
assinado com outra chave **não atualiza por cima** — seria preciso
desinstalar antes (perdendo o pareamento salvo no app) ou manter o debug
para sempre. Para uso pessoal num aparelho só, o debug é aceitável; a
decisão é consciente, não um esquecimento.

```bash
keytool -genkeypair -v -keystore painel-mac.jks -alias painelmac \
  -keyalg RSA -keysize 2048 -validity 10000
```

`-genkeypair` gera o par de chaves; `-keystore` é o arquivo (fora do Git,
o `.gitignore` já barra `*.jks`/`*.keystore`); `-alias` nomeia a chave;
`-validity` é em dias.

## CI (resumo)

`.github/workflows/ci.yml`: o job `agent` (ruff, pytest, sintaxe de
web/scripts/`build-app.sh`/contratos, `pip-audit==2.10.1` nos dois
requirements, sem `|| true`) roda primeiro. Os jobs `android`
(ubuntu) e `macos-app` (`macos-15`: compila o `PainelMac.app`/`.dmg`,
smoke de `--version`, assinatura, `diagnose`/`pair` do agente embutido
e health em modo demo) têm `needs: agent`, então a release só é
publicada se o agente passar.

- **Release `v1.0.0` é o canal atual** (decisão do usuário): push na
  `main` republica `app-debug.apk` e `PainelMac.dmg` nela, com título
  e notas atualizados (data + commit); push de tag `v*` publica na
  própria tag. Sem artifact entre jobs (cota) — cada job publica o
  arquivo que ele mesmo compilou.
- **Token em PR:** os jobs que publicam têm `contents: write`, mas o
  checkout usa `persist-credentials: false` em todos os jobs (o token
  não fica no `.git/config` para código de PR ler) e o `GH_TOKEN` só
  é citado nos passos de release, que só rodam em push.
- **Corrida main × tag / APK × DMG:** em push, `android` e
  `macos-app` dividem o grupo de concorrência `painel-mac-release`
  (sem cancelar): publicar na mesma release nunca corre em paralelo.

O comportamento real no Mac (Gatekeeper, firewall, login item,
clipboard) continua sendo conferido manualmente no aparelho
(checklist em `DECISOES.md`).
