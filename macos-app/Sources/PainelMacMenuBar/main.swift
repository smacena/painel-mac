// Painel Mac — casca de barra de menus (macOS 13+).
//
// Responsabilidades: iniciar/parar o agente Python embutido como processo
// filho, mostrar o estado, gerar o código de pareamento, abrir o painel
// web, ligar/desligar o histórico da área de transferência, registrar o
// início no login (SMAppService) e sair encerrando o agente.
// Nenhuma lógica de métricas vive aqui: tudo é do agente embutido.
//
// Se já houver um agente externo respondendo (install.sh/launchd), o app
// só acompanha — mas se esse agente morrer e não voltar, o app assume
// com o agente embutido em vez de ficar mostrando "parado" para sempre.

import AppKit
import CoreImage
import Foundation
import Security
import ServiceManagement

private let agentPortDefault = 8765
/// Falhas seguidas de health (~5 s cada) antes de assumir um agente
/// externo que morreu. Dá tempo do launchd reiniciar o dele (throttle
/// de 10 s) sem o app duplicar o serviço.
private let externalDeathFailures = 3
/// Tempo de health contínuo para zerar o contador de reinícios: um
/// agente que sobe e cai em segundos não ganha tentativas infinitas.
private let stableHealthSeconds: TimeInterval = 60
private let logMaxBytes = 1_000_000

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    private var statusItem: NSStatusItem!
    private var agentProcess: Process?
    private var agentIsExternal = false
    private var healthTimer: Timer?
    private var restartAttempts = 0
    private var shuttingDown = false
    private var lastHealthOK = false
    private var healthOKSince: Date?
    private var consecutiveHealthFailures = 0
    /// Sondagem inicial em andamento: impede duas subidas simultâneas.
    private var startingAgent = false
    /// Encerramentos pedidos por nós (reiniciar/sair), por processo:
    /// um Bool solto vazava para o processo seguinte se o handler do
    /// antigo chegasse depois do novo subir (rodada 3).
    private var expectedTerminations: Set<ObjectIdentifier> = []
    /// Geração da sondagem de health: resposta de sondagem antiga
    /// (timer e probe se sobrepondo) não sobrescreve estado mais novo.
    private var healthGeneration = 0
    /// Aviso de certificado TLS perto de expirar (N17): já mostrado
    /// nesta execução do app; o item no menu fica enquanto valer.
    private var certificateWarningShown = false

    /// Uma única sessão reutilizável para o health (criar URLSession a
    /// cada 5 s vazava sessões). Invalidada ao sair.
    private lazy var healthSession: URLSession = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = 2
        return URLSession(configuration: configuration,
                          delegate: LocalhostTLSDelegate.shared,
                          delegateQueue: nil)
    }()

    // MARK: - Caminhos e configuração

    /// Binário do agente embutido: Contents/Resources/agent/painelmac-agent
    private var agentBinaryURL: URL? {
        Bundle.main.resourceURL?
            .appendingPathComponent("agent/painelmac-agent", isDirectory: false)
    }

    /// Mesma regra do agente (config.home_dir): $PAINELMAC_HOME ou
    /// ~/.painel-mac, com ~ expandido.
    private var configHomeURL: URL {
        if let override = ProcessInfo.processInfo.environment["PAINELMAC_HOME"],
           !override.isEmpty {
            return URL(fileURLWithPath: (override as NSString).expandingTildeInPath,
                       isDirectory: true)
        }
        return FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent(".painel-mac", isDirectory: true)
    }

    private var configURL: URL {
        configHomeURL.appendingPathComponent("config.json")
    }

    private var logURL: URL {
        FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Library/Logs/painel-mac/app-agent.log")
    }

    private func configJSON() -> [String: Any]? {
        guard let data = try? Data(contentsOf: configURL),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
        else { return nil }
        return json
    }

    /// Bool estrito, igual ao _as_bool do Python: só true/false do JSON
    /// valem; 1 ou "false" caem no padrão.
    private func strictBool(_ value: Any?) -> Bool? {
        guard let number = value as? NSNumber,
              CFGetTypeID(number) == CFBooleanGetTypeID()
        else { return nil }
        return number.boolValue
    }

    /// Porta estrita, igual ao _as_port do Python: só int de verdade
    /// (sem bool, sem 8765.0) entre 1 e 65535.
    private func strictPort(_ value: Any?) -> Int? {
        guard let number = value as? NSNumber,
              CFGetTypeID(number) != CFBooleanGetTypeID()
        else { return nil }
        let type = String(cString: number.objCType)
        guard type != "d", type != "f" else { return nil }
        let port = number.intValue
        return (1...65535).contains(port) ? port : nil
    }

    /// Porta e TLS da configuração do agente (mesma fonte e mesmo parse
    /// da CLI, incluindo o override PAINELMAC_PORT validado).
    private func agentSettings() -> (port: Int, tls: Bool) {
        let json = configJSON()
        var port = strictPort(json?["port"]) ?? agentPortDefault
        if let raw = ProcessInfo.processInfo.environment["PAINELMAC_PORT"],
           let parsed = Int(raw.trimmingCharacters(in: .whitespaces)),
           (1...65535).contains(parsed) {
            port = parsed
        }
        let tlsDict = json?["tls"] as? [String: Any]
        let tls = strictBool(tlsDict?["enabled"]) ?? false
        return (port, tls)
    }

    private func clipboardEnabled() -> Bool {
        let clipboard = configJSON()?["clipboard"] as? [String: Any]
        return strictBool(clipboard?["enabled"]) ?? false
    }

    // MARK: - Ciclo de vida

    func applicationDidFinishLaunching(_ notification: Notification) {
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = statusItem.button {
            let image = NSImage(systemSymbolName: "gauge.with.dots.needle.33percent",
                                accessibilityDescription: "Painel Mac")
                ?? NSImage(systemSymbolName: "speedometer",
                           accessibilityDescription: "Painel Mac")
            if let image {
                image.isTemplate = true
                button.image = image
            } else {
                button.title = "PM"
            }
            button.toolTip = "Painel Mac"
        }
        let menu = NSMenu()
        menu.delegate = self // menuNeedsUpdate: estado sempre fresco ao abrir
        statusItem.menu = menu
        rebuildMenu()
        startAgentIfNeeded()
        healthTimer = Timer.scheduledTimer(withTimeInterval: 5, repeats: true) { [weak self] _ in
            self?.checkHealth()
        }
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        shuttingDown = true
        healthTimer?.invalidate()
        guard agentProcess != nil else { return .terminateNow }
        // Espera o agente encerrar sem travar a thread principal:
        // o app só sai quando o filho morreu (ou foi morto após 5 s).
        stopAgent { NSApp.reply(toApplicationShouldTerminate: true) }
        return .terminateLater
    }

    func applicationWillTerminate(_ notification: Notification) {
        shuttingDown = true
        healthTimer?.invalidate()
        healthSession.finishTasksAndInvalidate()
        if let process = agentProcess, process.isRunning {
            process.terminate()
        }
    }

    // MARK: - Processo do agente

    /// Sobe o agente embutido só se nenhum outro estiver respondendo.
    /// A sondagem tenta algumas vezes ao longo de ~5 s: um agente
    /// externo lento para subir (launchd recém-iniciado) não pode ser
    /// confundido com "não existe" e duplicado na mesma porta.
    private func startAgentIfNeeded(attemptsLeft: Int = 6) {
        guard !shuttingDown, agentProcess == nil, !startingAgent else { return }
        startingAgent = true
        probe(attemptsLeft: attemptsLeft)
    }

    private func probe(attemptsLeft: Int) {
        checkHealth { [weak self] ok in
            guard let self else { return }
            if ok {
                self.startingAgent = false
                self.agentIsExternal = self.agentProcess == nil
                self.rebuildMenu()
                return
            }
            if attemptsLeft > 1, !self.shuttingDown, self.agentProcess == nil {
                DispatchQueue.main.asyncAfter(deadline: .now() + 1) { [weak self] in
                    self?.probe(attemptsLeft: attemptsLeft - 1)
                }
                return
            }
            self.startingAgent = false
            guard !self.shuttingDown, self.agentProcess == nil else { return }
            self.agentIsExternal = false
            self.launchAgent()
        }
    }

    /// Log do filho com rotação simples (1 arquivo .1) e permissão 0600
    /// sempre — inclusive se o arquivo já existia com outra permissão.
    private func prepareLogHandle() -> FileHandle? {
        let manager = FileManager.default
        let directory = logURL.deletingLastPathComponent()
        try? manager.createDirectory(at: directory, withIntermediateDirectories: true,
                                     attributes: [.posixPermissions: 0o700])
        if let attributes = try? manager.attributesOfItem(atPath: logURL.path),
           let size = attributes[.size] as? NSNumber, size.intValue > logMaxBytes {
            let rotated = logURL.appendingPathExtension("1")
            try? manager.removeItem(at: rotated)
            try? manager.moveItem(at: logURL, to: rotated)
            try? manager.setAttributes([.posixPermissions: 0o600],
                                       ofItemAtPath: rotated.path)
        }
        if !manager.fileExists(atPath: logURL.path) {
            manager.createFile(atPath: logURL.path, contents: nil,
                               attributes: [.posixPermissions: 0o600])
        }
        try? manager.setAttributes([.posixPermissions: 0o600], ofItemAtPath: logURL.path)
        guard let handle = try? FileHandle(forWritingTo: logURL) else { return nil }
        _ = try? handle.seekToEnd()
        return handle
    }

    private func launchAgent() {
        guard agentProcess == nil, !shuttingDown else { return }
        guard let binary = agentBinaryURL,
              FileManager.default.isExecutableFile(atPath: binary.path) else {
            showAlert(title: "Agente não encontrado",
                      message: "O binário do agente não está dentro do aplicativo. "
                        + "Baixe o PainelMac.dmg novamente da release.")
            return
        }
        let process = Process()
        process.executableURL = binary
        process.arguments = ["run"]
        var environment = ProcessInfo.processInfo.environment
        environment["PAINELMAC_NO_CONSOLE_LOG"] = "1"
        // Se o app morrer feio (crash/kill), o agente filho não vira
        // órfão segurando a porta: ele recebe o PID do pai e sai
        // sozinho quando o pai some (lado do agente, rodada 3).
        environment["PAINELMAC_PARENT_PID"] =
            String(ProcessInfo.processInfo.processIdentifier)
        process.environment = environment
        if let handle = prepareLogHandle() {
            process.standardOutput = handle
            process.standardError = handle
        }

        process.terminationHandler = { [weak self] finished in
            DispatchQueue.main.async {
                guard let self else { return }
                let wasExpected = self.expectedTerminations
                    .remove(ObjectIdentifier(finished)) != nil
                guard self.agentProcess === finished else { return }
                self.agentProcess = nil
                self.lastHealthOK = false
                self.healthOKSince = nil
                self.rebuildMenu()
                if wasExpected {
                    return
                }
                // Reinício automático limitado: crash em loop não vira
                // tempestade de processos. Antes de relançar, confere se
                // um agente externo assumiu a porta nesse meio-tempo.
                if !self.shuttingDown, self.restartAttempts < 3 {
                    self.restartAttempts += 1
                    let delay = Double(self.restartAttempts) * 2
                    DispatchQueue.main.asyncAfter(deadline: .now() + delay) { [weak self] in
                        guard let self, !self.shuttingDown, self.agentProcess == nil
                        else { return }
                        self.startAgentIfNeeded(attemptsLeft: 2)
                    }
                }
            }
        }
        do {
            try process.run()
            agentProcess = process
            agentIsExternal = false
            rebuildMenu()
        } catch {
            showAlert(title: "Não foi possível iniciar o agente",
                      message: error.localizedDescription)
        }
    }

    /// Para o agente filho sem bloquear a thread principal: SIGTERM,
    /// espera até 5 s numa fila de fundo, SIGKILL se precisar, e chama
    /// o completion na thread principal quando ele realmente morreu.
    private func stopAgent(completion: (() -> Void)? = nil) {
        guard let process = agentProcess, process.isRunning else {
            agentProcess = nil
            completion?()
            return
        }
        expectedTerminations.insert(ObjectIdentifier(process))
        process.terminate() // SIGTERM: uvicorn encerra limpo
        DispatchQueue.global(qos: .userInitiated).async {
            let deadline = Date().addingTimeInterval(5)
            while process.isRunning, Date() < deadline {
                Thread.sleep(forTimeInterval: 0.1)
            }
            if process.isRunning {
                kill(process.processIdentifier, SIGKILL)
            }
            process.waitUntilExit()
            DispatchQueue.main.async { completion?() }
        }
    }

    @objc private func startAgentFromMenu() {
        restartAttempts = 0
        consecutiveHealthFailures = 0
        startAgentIfNeeded()
        rebuildMenu()
    }

    @objc private func restartAgent() {
        if agentIsExternal {
            showAlert(title: "Agente externo",
                      message: "Este agente foi iniciado fora do aplicativo "
                        + "(por exemplo, pelo install.sh). Reinicie pelo "
                        + "launchctl ou encerre aquele serviço para o app assumir. "
                        + "Se ele parar de responder, o app assume sozinho.")
            return
        }
        restartAttempts = 0
        consecutiveHealthFailures = 0
        stopAgent { [weak self] in
            self?.launchAgent()
        }
    }

    // MARK: - Saúde

    private func checkHealth(completion: ((Bool) -> Void)? = nil) {
        let (port, tls) = agentSettings()
        let scheme = tls ? "https" : "http"
        guard let url = URL(string: "\(scheme)://127.0.0.1:\(port)/api/v1/health") else {
            completion?(false)
            return
        }
        healthGeneration += 1
        let generation = healthGeneration
        var request = URLRequest(url: url)
        request.timeoutInterval = 2
        healthSession.dataTask(with: request) { [weak self] data, response, _ in
            // Identidade, não só status 200: qualquer outro serviço na
            // porta responderia 200 e o app acompanharia um estranho.
            // O health real devolve {"status":"ok","version":...}.
            var ok = (response as? HTTPURLResponse)?.statusCode == 200
            if ok {
                let json = data.flatMap {
                    try? JSONSerialization.jsonObject(with: $0) as? [String: Any]
                }
                ok = (json?["status"] as? String) == "ok"
                    && (json?["version"] as? String)?.isEmpty == false
            }
            DispatchQueue.main.async {
                guard let self else { return }
                // Sondagem sobreposta: só a mais nova mexe no estado;
                // o completion de cada uma recebe o seu resultado.
                guard generation == self.healthGeneration else {
                    completion?(ok)
                    return
                }
                if ok {
                    self.consecutiveHealthFailures = 0
                    if let since = self.healthOKSince {
                        // Só zera os reinícios após 60 s estáveis.
                        if Date().timeIntervalSince(since) >= stableHealthSeconds {
                            self.restartAttempts = 0
                        }
                    } else {
                        self.healthOKSince = Date()
                    }
                    if self.agentProcess == nil, !self.startingAgent {
                        self.agentIsExternal = true
                    }
                } else {
                    self.healthOKSince = nil
                    self.consecutiveHealthFailures += 1
                    // Agente externo morreu e não voltou: o app assume
                    // com o embutido (config/dispositivos são os mesmos).
                    if self.agentIsExternal, self.agentProcess == nil,
                       !self.startingAgent, !self.shuttingDown,
                       self.consecutiveHealthFailures >= externalDeathFailures {
                        self.agentIsExternal = false
                        self.consecutiveHealthFailures = 0
                        self.restartAttempts = 0
                        self.launchAgent()
                    }
                }
                if ok != self.lastHealthOK {
                    self.lastHealthOK = ok
                    self.rebuildMenu()
                }
                if ok {
                    self.warnCertificateExpiringIfNeeded()
                }
                completion?(ok)
            }
        }.resume()
    }

    // MARK: - Certificado TLS (N17)

    /// Dias até o certificado HTTPS expirar, lidos do próprio
    /// arquivo que o agente gera (~/.painel-mac/tls/cert.pem, mesmo
    /// caminho de tls.cert_path) — sem depender de campo novo na
    /// API. nil = HTTPS desligado, arquivo ausente ou ilegível:
    /// nesses casos não há o que avisar (e nada quebra).
    private func certificateDaysLeft() -> Int? {
        guard agentSettings().tls else { return nil }
        let certURL = configHomeURL.appendingPathComponent("tls/cert.pem")
        guard let pem = try? String(contentsOf: certURL, encoding: .utf8),
              let der = Self.derData(fromPEM: pem),
              let certificate = SecCertificateCreateWithData(nil, der as CFData),
              let values = SecCertificateCopyValues(
                certificate,
                [kSecOIDX509V1ValidityNotAfter] as CFArray, nil) as? [String: Any],
              let entry = values[kSecOIDX509V1ValidityNotAfter as String]
                as? [String: Any]
        else { return nil }
        // O valor vem como Date; aceita também CFAbsoluteTime
        // (NSNumber) por defesa entre versões do macOS.
        let rawValue = entry[kSecPropertyKeyValue as String]
        let notAfter: Date?
        if let date = rawValue as? Date {
            notAfter = date
        } else if let absolute = rawValue as? NSNumber {
            notAfter = Date(timeIntervalSinceReferenceDate: absolute.doubleValue)
        } else {
            notAfter = nil
        }
        guard let notAfter else { return nil }
        return Int(notAfter.timeIntervalSinceNow / 86_400)
    }

    private static func derData(fromPEM pem: String) -> Data? {
        let base64 = pem
            .split(separator: "\n")
            .filter { !$0.hasPrefix("-----") }
            .joined()
        return Data(base64Encoded: base64)
    }

    /// Um alerta por execução do app quando faltam ≤ 30 dias: ao
    /// expirar, o agente gera outro certificado, o fingerprint muda
    /// e os aparelhos param de conectar até parear de novo. Se já
    /// houver janela modal aberta, espera a próxima sondagem.
    private func warnCertificateExpiringIfNeeded() {
        guard !certificateWarningShown, NSApp.modalWindow == nil,
              let days = certificateDaysLeft(), days <= 30
        else { return }
        certificateWarningShown = true
        showAlert(
            title: "Certificado HTTPS perto de expirar",
            message: (days < 0
                ? "O certificado HTTPS do agente já expirou."
                : "O certificado HTTPS do agente expira em \(days) dia(s).")
                + " Quando ele for regerado, o fingerprint muda e os "
                + "aparelhos pareados param de conectar: será preciso "
                + "parear de novo pelo código/QR do menu.")
        rebuildMenu()
    }

    // MARK: - Menu

    func menuNeedsUpdate(_ menu: NSMenu) {
        populate(menu)
    }

    private func rebuildMenu() {
        guard let menu = statusItem?.menu else { return }
        populate(menu)
    }

    private func populate(_ menu: NSMenu) {
        // Sem isto o AppKit reabilita item com target/action sozinho e
        // o isEnabled abaixo não vale.
        menu.autoenablesItems = false
        menu.removeAllItems()
        let (port, _) = agentSettings()
        let state: String
        if lastHealthOK {
            state = agentIsExternal
                ? "Agente rodando (externo) · porta \(port)"
                : "Agente rodando · porta \(port)"
        } else if agentProcess != nil {
            state = "Agente iniciando…"
        } else if agentIsExternal {
            state = "Agente externo não responde…"
        } else {
            state = "Agente parado"
        }
        let stateItem = NSMenuItem(title: state, action: nil, keyEquivalent: "")
        stateItem.isEnabled = false
        menu.addItem(stateItem)
        if let days = certificateDaysLeft(), days <= 30 {
            let warning = NSMenuItem(
                title: days < 0
                    ? "⚠ Certificado HTTPS expirado: pareie de novo"
                    : "⚠ Certificado HTTPS expira em \(days) dia(s)",
                action: nil, keyEquivalent: "")
            warning.isEnabled = false
            menu.addItem(warning)
        }
        menu.addItem(.separator())

        // Com o agente parado, parear/abrir painel/clipboard não levam
        // a lugar nenhum: desabilita em vez de fingir que funciona.
        let agentAvailable = lastHealthOK || agentProcess != nil || agentIsExternal
        let pairItem = menu.addItem(withTitle: "Mostrar código de pareamento…",
                                    action: #selector(showPairingCode),
                                    keyEquivalent: "p")
        pairItem.isEnabled = agentAvailable
        let panelItem = menu.addItem(withTitle: "Abrir painel web",
                                     action: #selector(openWebPanel),
                                     keyEquivalent: "o")
        panelItem.isEnabled = lastHealthOK
        menu.addItem(.separator())

        let clipboardItem = NSMenuItem(
            title: "Histórico da área de transferência",
            action: #selector(toggleClipboard), keyEquivalent: "")
        clipboardItem.state = clipboardEnabled() ? .on : .off
        clipboardItem.isEnabled = agentAvailable
        menu.addItem(clipboardItem)

        let loginItem = NSMenuItem(title: "Iniciar no login",
                                   action: #selector(toggleLoginItem), keyEquivalent: "")
        switch SMAppService.mainApp.status {
        case .enabled:
            loginItem.state = .on
        case .requiresApproval:
            loginItem.state = .mixed // registrado, esperando aprovação
        default:
            loginItem.state = .off
        }
        menu.addItem(loginItem)
        menu.addItem(.separator())

        if agentAvailable {
            menu.addItem(withTitle: "Reiniciar agente",
                         action: #selector(restartAgent), keyEquivalent: "r")
        } else {
            // Parado de vez (crash esgotou os reinícios): o caminho de
            // volta é este item, não fechar e reabrir o app.
            menu.addItem(withTitle: "Iniciar agente",
                         action: #selector(startAgentFromMenu),
                         keyEquivalent: "r")
        }
        menu.addItem(withTitle: "Sobre o Painel Mac",
                     action: #selector(showAbout), keyEquivalent: "")
        menu.addItem(withTitle: "Sair do Painel Mac",
                     action: #selector(quit), keyEquivalent: "q")
        for item in menu.items where item.action != nil {
            item.target = self
        }
    }

    // MARK: - CLI embutida (assíncrona, com timeout e código de saída)

    /// Roda a CLI embutida fora da thread principal. O completion recebe
    /// a saída (stdout+stderr) e o código de saída — nil em timeout ou
    /// falha ao lançar. Nunca trava o menu esperando o processo.
    private func runAgentCLI(_ arguments: [String], timeout: TimeInterval = 15,
                             completion: @escaping (String, Int32?) -> Void) {
        guard let binary = agentBinaryURL else {
            completion("", nil)
            return
        }
        DispatchQueue.global(qos: .userInitiated).async {
            let process = Process()
            process.executableURL = binary
            process.arguments = arguments
            var environment = ProcessInfo.processInfo.environment
            environment["PAINELMAC_NO_CONSOLE_LOG"] = "1"
            process.environment = environment
            let pipe = Pipe()
            process.standardOutput = pipe
            process.standardError = pipe
            var collected = Data()
            let lock = NSLock()
            pipe.fileHandleForReading.readabilityHandler = { handle in
                let chunk = handle.availableData
                if chunk.isEmpty {
                    handle.readabilityHandler = nil
                    return
                }
                lock.lock()
                collected.append(chunk)
                lock.unlock()
            }
            do {
                try process.run()
            } catch {
                pipe.fileHandleForReading.readabilityHandler = nil
                DispatchQueue.main.async { completion("", nil) }
                return
            }
            let deadline = Date().addingTimeInterval(timeout)
            while process.isRunning, Date() < deadline {
                Thread.sleep(forTimeInterval: 0.05)
            }
            var timedOut = false
            if process.isRunning {
                timedOut = true
                process.terminate()
                let grace = Date().addingTimeInterval(2)
                while process.isRunning, Date() < grace {
                    Thread.sleep(forTimeInterval: 0.05)
                }
                if process.isRunning {
                    kill(process.processIdentifier, SIGKILL)
                }
            }
            process.waitUntilExit()
            pipe.fileHandleForReading.readabilityHandler = nil
            let rest = (try? pipe.fileHandleForReading.readToEnd()) ?? Data()
            lock.lock()
            collected.append(rest)
            let output = String(data: collected, encoding: .utf8) ?? ""
            lock.unlock()
            let status: Int32? = timedOut ? nil : process.terminationStatus
            DispatchQueue.main.async { completion(output, status) }
        }
    }

    /// Aviso quando quem está servindo é um agente externo: a CLI embutida
    /// mexe na mesma configuração, mas quem responde é o outro processo.
    private var externalWarning: String {
        agentIsExternal
            ? "\n\nAtenção: quem está rodando é um agente externo (install.sh). "
                + "A configuração é a mesma, mas ele pode precisar ser "
                + "reiniciado para valer."
            : ""
    }

    // MARK: - Ações

    @objc private func showPairingCode() {
        presentPairingCode()
    }

    /// Mostra código + QR na própria janela (N18). Fechar a janela
    /// encerra o assunto: nada reabre com código novo — se o código
    /// expirar (5 min), o usuário pede outro pelo menu. O QR codifica
    /// a linha "URL do QR:" que a CLI embutida imprime
    /// (painelmac://pair?host=…&port=…&code=…&name=…[&tls=1&fp=…]),
    /// o mesmo formato de sempre, sem remontar a URL aqui.
    private func presentPairingCode() {
        runAgentCLI(["pair"]) { [weak self] output, status in
            guard let self else { return }
            guard status == 0 else {
                self.showAlert(
                    title: "Não foi possível gerar o código",
                    message: (status == nil
                        ? "O agente embutido demorou demais para responder."
                        : "O agente embutido saiu com código \(status!).")
                        + (output.isEmpty ? "" : "\n\n\(output)"))
                return
            }
            // Parse ancorado nas linhas que a CLI imprime — nunca um
            // XXXX-XXXX qualquer que apareça no meio da saída (QR etc.).
            var code: String?
            var addressLine = ""
            var pairURL: String?
            for line in output.split(separator: "\n") {
                if line.hasPrefix("Código de pareamento:") {
                    let rest = String(line.dropFirst("Código de pareamento:".count))
                    code = rest.range(of: "[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}",
                                      options: .regularExpression)
                        .map { String(rest[$0]) }
                } else if line.hasPrefix("Endereço:") {
                    addressLine = String(line)
                } else if line.hasPrefix("URL do QR:") {
                    let url = String(line.dropFirst("URL do QR:".count))
                        .trimmingCharacters(in: .whitespaces)
                    if url.hasPrefix("painelmac://pair?") {
                        pairURL = url
                    }
                }
            }
            guard let code else {
                self.showAlert(title: "Não foi possível gerar o código",
                               message: "Saída inesperada do agente:\n\n\(output)")
                return
            }
            let offlineWarning = Self.offlinePairingWarning(for: pairURL)
            let alert = NSAlert()
            alert.messageText = "Código de pareamento"
            alert.informativeText = """
                \(code)\(offlineWarning)

                Escaneie o QR com o app do tablet (Adicionar Mac) ou
                digite este código nele (Adicionar Mac → Manual).
                Vale por 5 minutos e uma única vez; se expirar, peça
                outro pelo menu.
                \(addressLine)\(self.externalWarning)
                """
            if let pairURL, let qrImage = Self.qrImage(for: pairURL) {
                alert.accessoryView = Self.qrAccessoryView(image: qrImage)
            }
            alert.addButton(withTitle: "Copiar código")
            alert.addButton(withTitle: "Fechar")
            activateApp()
            if alert.runModal() == .alertFirstButtonReturn {
                // ConcealedType: o agente ignora tipos confidenciais
                // (clipboard.py, PRIVACY_TYPES), então o código não
                // entra no histórico nem chega aos aparelhos pareados.
                // A string normal fica: colar em outro app funciona.
                let pasteboard = NSPasteboard.general
                let concealed = NSPasteboard.PasteboardType(
                    "org.nspasteboard.ConcealedType")
                pasteboard.clearContents()
                _ = pasteboard.declareTypes([.string, concealed], owner: nil)
                pasteboard.setString(code, forType: .string)
                _ = pasteboard.setData(Data(), forType: concealed)
            }
        }
    }

    /// Aviso de Mac sem rede local (R7-6). A CLI embutida não expõe
    /// um campo "sem rede" na saída que esta janela lê, então a
    /// detecção é pelo host da URL do QR: com rede, o agente põe o
    /// IP local anunciável; sem rede, põe o nome .local (antes era
    /// 127.0.0.1, sem aviso nenhum). Loopback, 0.0.0.0 e link-local
    /// (169.254.x.x, DHCP ainda sem resposta) também não são
    /// alcançáveis pelo tablet — mesmo critério de
    /// is_announceable_ip no agente. Se um dia o agente passar a
    /// usar .local também com rede, este aviso precisa mudar junto.
    /// Sem pairURL (QR ausente) não há host para julgar: sem aviso,
    /// e a linha "Endereço:" continua visível na janela.
    private static func offlinePairingWarning(for pairURL: String?) -> String {
        guard let pairURL,
              let rawHost = URLComponents(string: pairURL)?
                  .queryItems?.first(where: { $0.name == "host" })?
                  .value?.lowercased()
        else { return "" }
        let host = rawHost.hasSuffix(".")
            ? String(rawHost.dropLast()) : rawHost
        let offline = host == "localhost" || host == "0.0.0.0"
            || host.hasPrefix("127.") || host.hasPrefix("169.254.")
            || host.hasSuffix(".local")
        guard offline else { return "" }
        return "\n\n⚠ Mac sem rede local — conecte ao Wi-Fi e gere "
            + "um novo código pelo menu. Sem rede, o tablet não "
            + "alcança este Mac, então este QR/código não vai "
            + "funcionar agora."
    }

    /// QR desenhado com CoreImage (CIQRCodeGenerator), ampliado sem
    /// interpolação para os módulos ficarem nítidos na tela e na
    /// câmera do tablet.
    private static func qrImage(for payload: String) -> NSImage? {
        guard let filter = CIFilter(name: "CIQRCodeGenerator") else { return nil }
        filter.setValue(Data(payload.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scale = 220 / max(output.extent.width, 1)
        let scaled = output.transformed(
            by: CGAffineTransform(scaleX: scale, y: scale))
        let context = CIContext()
        guard let cgImage = context.createCGImage(scaled, from: scaled.extent)
        else { return nil }
        return NSImage(cgImage: cgImage,
                       size: NSSize(width: 220, height: 220))
    }

    /// QR sobre fundo branco com margem (zona silenciosa), para a
    /// leitura funcionar também no modo escuro.
    private static func qrAccessoryView(image: NSImage) -> NSView {
        let container = NSView(frame: NSRect(x: 0, y: 0, width: 244, height: 244))
        container.wantsLayer = true
        container.layer?.backgroundColor = NSColor.white.cgColor
        let imageView = NSImageView(
            frame: NSRect(x: 12, y: 12, width: 220, height: 220))
        imageView.image = image
        imageView.imageScaling = .scaleProportionallyUpOrDown
        container.addSubview(imageView)
        return container
    }

    @objc private func openWebPanel() {
        let (port, tls) = agentSettings()
        let scheme = tls ? "https" : "http"
        if let url = URL(string: "\(scheme)://127.0.0.1:\(port)/") {
            NSWorkspace.shared.open(url)
        }
    }

    @objc private func toggleClipboard() {
        if clipboardEnabled() {
            runAgentCLI(["clipboard", "off"]) { [weak self] output, status in
                guard let self else { return }
                if status != 0 {
                    self.showAlert(title: "Histórico da área de transferência",
                                   message: "Não foi possível desligar."
                                       + (output.isEmpty ? "" : "\n\n\(output)"))
                } else if self.agentIsExternal {
                    self.showAlert(title: "Histórico desligado",
                                   message: "A configuração foi desligada."
                                       + self.externalWarning)
                } else {
                    self.restartAgent()
                }
                self.rebuildMenu()
            }
            return
        }
        let alert = NSAlert()
        alert.messageText = "Ligar o histórico da área de transferência?"
        alert.informativeText = """
            O que você copiar no Mac passará a ficar acessível, na rede \
            local, para os aparelhos pareados — para colar no tablet com o \
            teclado Painel Mac. Itens que parecem senhas e cópias de \
            gerenciadores de senha são ignorados, e o histórico vive só na \
            memória do agente.
            """
        alert.addButton(withTitle: "Ligar")
        alert.addButton(withTitle: "Cancelar")
        activateApp()
        guard alert.runModal() == .alertFirstButtonReturn else { return }
        runAgentCLI(["clipboard", "on"]) { [weak self] output, status in
            guard let self else { return }
            if status != 0 {
                self.showAlert(title: "Histórico da área de transferência",
                               message: "Não foi possível ligar."
                                   + (output.isEmpty ? "" : "\n\n\(output)"))
            } else if self.agentIsExternal {
                self.showAlert(title: "Histórico ligado",
                               message: "A configuração foi ligada."
                                   + self.externalWarning)
            } else {
                self.restartAgent()
            }
            self.rebuildMenu()
        }
    }

    @objc private func toggleLoginItem() {
        let service = SMAppService.mainApp
        do {
            switch service.status {
            case .enabled:
                try service.unregister()
            case .requiresApproval:
                // Registrado mas esperando o usuário aprovar nos Ajustes:
                // registrar de novo não resolve, abrir os Ajustes resolve.
                offerLoginItemsSettings(
                    message: "O Painel Mac está registrado para iniciar no "
                        + "login, mas o macOS espera sua aprovação em Ajustes "
                        + "do Sistema → Geral → Itens de Início de Sessão.")
            default:
                try service.register()
                if service.status == .requiresApproval {
                    offerLoginItemsSettings(
                        message: "Quase lá: o macOS pede sua aprovação em "
                            + "Ajustes do Sistema → Geral → Itens de Início "
                            + "de Sessão para o Painel Mac iniciar no login.")
                }
            }
        } catch {
            showAlert(title: "Iniciar no login",
                      message: "Não foi possível alterar: \(error.localizedDescription)\n"
                        + "Você também pode ligar em Ajustes do Sistema → "
                        + "Geral → Itens de Início de Sessão.")
        }
        rebuildMenu()
    }

    private func offerLoginItemsSettings(message: String) {
        let alert = NSAlert()
        alert.messageText = "Iniciar no login"
        alert.informativeText = message
        alert.addButton(withTitle: "Abrir Ajustes")
        alert.addButton(withTitle: "Depois")
        activateApp()
        if alert.runModal() == .alertFirstButtonReturn {
            SMAppService.openSystemSettingsLoginItems()
        }
    }

    @objc private func showAbout() {
        let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String
            ?? "1.0.0"
        showAlert(title: "Painel Mac \(version)",
                  message: "Métricas deste Mac no tablet, na rede local.\n"
                    + "Agente embutido, sem depender do Python instalado.")
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }

    /// Traz o app para a frente antes de um alerta modal.
    /// activate(ignoringOtherApps:) é depreciado no macOS 14 e o build
    /// usa -warnings-as-errors; activate() só existe do 14 em diante.
    private func activateApp() {
        if #available(macOS 14.0, *) {
            NSApp.activate()
        } else {
            NSApp.activate(ignoringOtherApps: true)
        }
    }

    private func showAlert(title: String, message: String) {
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = message
        alert.addButton(withTitle: "OK")
        activateApp()
        alert.runModal()
    }
}

/// Aceita o certificado autoassinado do agente SOMENTE em 127.0.0.1
/// (consulta de saúde local com HTTPS ligado). Nada além disso.
final class LocalhostTLSDelegate: NSObject, URLSessionDelegate {
    static let shared = LocalhostTLSDelegate()

    func urlSession(_ session: URLSession,
                    didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping (URLSession.AuthChallengeDisposition,
                                                  URLCredential?) -> Void) {
        let host = challenge.protectionSpace.host
        if host == "127.0.0.1" || host == "localhost",
           let trust = challenge.protectionSpace.serverTrust {
            completionHandler(.useCredential, URLCredential(trust: trust))
        } else {
            completionHandler(.performDefaultHandling, nil)
        }
    }
}

let arguments = CommandLine.arguments
if arguments.contains("--version") {
    let version = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String
        ?? "1.0.0"
    print("PainelMac \(version)")
    exit(0)
}

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.setActivationPolicy(.accessory) // só barra de menus, sem Dock
app.run()
