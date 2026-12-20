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

1. **Python 3.13** (`requires-python = ">=3.11,<3.14"`). O `install.sh`
   escolhe nesta ordem: `$PAINELMAC_PYTHON`, `/opt/homebrew/bin/python3.13`,
   python.org 3.13, `python3` do PATH; recusa `/usr/bin/python3` e o 3.14.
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

## Keystore de assinatura (release, opcional)

```bash
keytool -genkeypair -v -keystore painel-mac.jks -alias painelmac \
  -keyalg RSA -keysize 2048 -validity 10000
```

`-genkeypair` gera o par de chaves; `-keystore` é o arquivo (fora do Git);
`-alias` nomeia a chave; `-validity` é em dias. Para o CI assinar o
release, cadastre os secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`,
`KEY_ALIAS` e `KEY_PASSWORD`. Sem eles, o CI publica o APK debug, que já
instala no Fire.
