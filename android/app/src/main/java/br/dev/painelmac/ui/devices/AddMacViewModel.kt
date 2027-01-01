package br.dev.painelmac.ui.devices

import android.os.Build
import androidx.lifecycle.ViewModel
import br.dev.painelmac.data.local.AddMacResult
import br.dev.painelmac.data.model.MacDevice
import br.dev.painelmac.data.remote.ApiResult
import br.dev.painelmac.data.remote.MacEndpoint
import br.dev.painelmac.diagnostics.DiagLog
import br.dev.painelmac.domain.MacName
import br.dev.painelmac.domain.PairingCode
import br.dev.painelmac.domain.TlsFingerprint
import br.dev.painelmac.domain.PairingParser
import br.dev.painelmac.domain.PairingRequest
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ManualForm(
    val name: String = "",
    val host: String = "",
    val port: String = "8765",
    val credential: String = "",
    val tls: Boolean = false,
    val tlsFingerprint: String = "",
)

class AddMacViewModel(
    private val container: br.dev.painelmac.AppContainer,
) : ViewModel() {
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()
    private val _messageIsError = MutableStateFlow(false)
    val messageIsError: StateFlow<Boolean> = _messageIsError.asStateFlow()

    fun clearMessage() {
        _message.value = null
    }

    private fun show(text: String, isError: Boolean) {
        _message.value = text
        _messageIsError.value = isError
    }

    /**
     * Callback de sucesso SEMPRE na main thread: o pareamento roda no
     * appScope (Default) e o onSuccess navega (navController exige main).
     */
    private suspend fun notifySuccess(
        onSuccess: (MacDevice) -> Unit,
        mac: MacDevice,
    ) {
        withContext(Dispatchers.Main) { onSuccess(mac) }
    }

    /** Pareia a partir do QR validado. */
    fun pairFromQr(
        request: PairingRequest,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        if (!_busy.compareAndSet(false, true)) return
        container.appScope.launch {
            try {
                val endpoint = MacEndpoint(
                    request.host, request.port, request.tls,
                    request.tlsFingerprint,
                )
                pairWithCode(
                    endpoint = endpoint,
                    code = request.code,
                    preferredName = request.name,
                    strings = strings,
                    onSuccess = onSuccess,
                )
            } finally {
                _busy.value = false
            }
        }
    }

    fun testConnection(form: ManualForm, strings: PairingStrings) {
        if (_busy.value) return
        val endpoint = endpointFrom(form, strings) ?: return
        if (!_busy.compareAndSet(false, true)) return
        container.appScope.launch {
            try {
                when (val health = container.apiClient.health(endpoint)) {
                    is ApiResult.Success -> {
                        val kind = PairingCode.classify(form.credential)
                        if (kind == PairingCode.CredentialKind.TOKEN) {
                            when (val info = container.apiClient.info(
                                endpoint, form.credential.trim(),
                            )) {
                                is ApiResult.Success -> show(
                                    strings.testOk(
                                        info.data.machineName,
                                        info.data.agentVersion,
                                    ),
                                    isError = false,
                                )
                                ApiResult.Unauthorized ->
                                    show(strings.unauthorized, isError = true)
                                else -> show(strings.unreachable, isError = true)
                            }
                        } else {
                            show(
                                strings.testOkCode(health.data.name),
                                isError = false,
                            )
                        }
                    }
                    ApiResult.RateLimited ->
                        show(strings.rateLimited, isError = true)
                    else -> show(strings.unreachable, isError = true)
                }
            } finally {
                _busy.value = false
            }
        }
    }

    fun pairManual(
        form: ManualForm,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        if (_busy.value) return
        val endpoint = endpointFrom(form, strings) ?: return
        when (PairingCode.classify(form.credential)) {
            PairingCode.CredentialKind.INVALID ->
                show(strings.errorCredential, isError = true)
            PairingCode.CredentialKind.CODE -> {
                if (!_busy.compareAndSet(false, true)) return
                container.appScope.launch {
                try {
                    pairWithCode(
                        endpoint = endpoint,
                        code = PairingCode.normalize(form.credential),
                        preferredName = form.name.trim().takeIf { it.isNotEmpty() },
                        strings = strings,
                        onSuccess = onSuccess,
                    )
                } finally {
                    _busy.value = false
                }
                }
            }
            PairingCode.CredentialKind.TOKEN -> {
                if (!_busy.compareAndSet(false, true)) return
                container.appScope.launch {
                try {
                    if (!container.settingsStore.canAddMac(
                            endpoint.host, endpoint.port,
                        )
                    ) {
                        show(strings.limitReached, isError = true)
                        return@launch
                    }
                    val token = form.credential.trim()
                    when (val info = container.apiClient.info(endpoint, token)) {
                        is ApiResult.Success -> {
                            val mac = MacDevice(
                                id = UUID.randomUUID().toString(),
                                name = MacName.sanitize(
                                    form.name.trim()
                                        .ifEmpty { info.data.machineName },
                                    endpoint.host,
                                ),
                                host = endpoint.host,
                                port = endpoint.port,
                                token = token,
                                tls = endpoint.tls,
                                tlsFingerprint = endpoint.tlsFingerprint,
                            )
                            val saved = save(mac, strings)
                            if (saved != null) notifySuccess(onSuccess, saved)
                        }
                        ApiResult.Unauthorized ->
                            show(strings.unauthorized, isError = true)
                        ApiResult.RateLimited ->
                            show(strings.rateLimited, isError = true)
                        else -> show(strings.unreachable, isError = true)
                    }
                } finally {
                    _busy.value = false
                }
                }
            }
        }
    }

    private suspend fun pairWithCode(
        endpoint: MacEndpoint,
        code: String,
        preferredName: String?,
        strings: PairingStrings,
        onSuccess: (MacDevice) -> Unit,
    ) {
        // Limite/duplicado ANTES de consumir o código de uso único.
        if (!container.settingsStore.canAddMac(endpoint.host, endpoint.port)) {
            show(strings.limitReached, isError = true)
            return
        }
        val deviceName = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "Android" }
        val existingToken = existingTokenFor(
            endpoint, container.settingsStore.current().macs,
        )
        when (val result = container.apiClient.pair(
            endpoint, code, deviceName, existingToken,
        )) {
            is ApiResult.Success -> {
                val pair = result.data
                // Valida a resposta antes de gravar: token fora do formato
                // não vira pareamento quebrado salvo.
                if (!PairingCode.isToken(pair.token)) {
                    show(strings.unreachable, isError = true)
                    return
                }
                // Persiste o token IMEDIATAMENTE após o /pair: o código já
                // foi consumido e perder o token aqui obrigaria a reparear.
                val mac = MacDevice(
                    id = UUID.randomUUID().toString(),
                    name = MacName.sanitize(
                        preferredName?.takeIf { it.isNotBlank() }
                            ?: pair.machineName,
                        endpoint.host,
                    ),
                    host = endpoint.host,
                    port = endpoint.port,
                    token = pair.token,
                    deviceId = pair.deviceId.takeIf { it.isNotBlank() },
                    tls = endpoint.tls,
                    tlsFingerprint = endpoint.tlsFingerprint,
                )
                val saved = save(mac, strings, announceSuccess = false)
                    ?: return
                DiagLog.log("Pareamento salvo com ${saved.name}")
                // Confirma com /info autenticado; falha aqui não apaga o
                // pareamento salvo nem finge sucesso silencioso.
                when (val info = container.apiClient.info(endpoint, pair.token)) {
                    is ApiResult.Success -> {
                        val infoName = MacName.sanitize(
                            info.data.machineName, endpoint.host,
                        )
                        val named = if (preferredName.isNullOrBlank() &&
                            infoName != saved.name
                        ) {
                            save(
                                saved.copy(name = infoName),
                                strings,
                                announceSuccess = false,
                            ) ?: saved
                        } else {
                            saved
                        }
                        show(strings.success, isError = false)
                        notifySuccess(onSuccess, named)
                    }
                    ApiResult.Unauthorized -> {
                        // Token recusado logo após parear: fica salvo para o
                        // usuário ver/remover, com erro claro e sem navegar.
                        show(strings.unauthorized, isError = true)
                    }
                    else -> {
                        show(strings.infoFailedSaved, isError = true)
                        notifySuccess(onSuccess, saved)
                    }
                }
            }
            ApiResult.Unauthorized -> show(strings.invalidCode, isError = true)
            ApiResult.RateLimited -> show(strings.rateLimited, isError = true)
            is ApiResult.NetworkError -> show(strings.unreachable, isError = true)
            else -> show(strings.unreachable, isError = true)
        }
    }

    /** Salva e devolve o Mac como ficou gravado (id preservado em update). */
    private suspend fun save(
        mac: MacDevice,
        strings: PairingStrings,
        announceSuccess: Boolean = true,
    ): MacDevice? {
        val outcome = container.settingsStore.addOrUpdateMac(mac)
        return when (outcome.result) {
            AddMacResult.LIMIT_REACHED -> {
                show(strings.limitReached, isError = true)
                null
            }
            AddMacResult.UNREADABLE,
            AddMacResult.WRITE_FAILED,
            AddMacResult.INVALID_INPUT,
            -> {
                show(strings.saveFailed, isError = true)
                null
            }
            AddMacResult.ADDED, AddMacResult.UPDATED -> {
                // Só o Mac relido e confirmado do disco; sem confirmação
                // não navega para um UUID que talvez não foi salvo.
                val saved = outcome.mac
                if (saved == null) {
                    show(strings.saveFailed, isError = true)
                    null
                } else {
                    // Re-pareamento do mesmo Mac: revoga o deviceId
                    // anterior com o token novo, para os dispositivos
                    // não se acumularem até o limite no agente.
                    // Best-effort: falha aqui não desfaz o pareamento
                    // salvo (o anterior pode ser revogado à mão).
                    val previousDeviceId = outcome.previousDeviceId
                    if (previousDeviceId != null) {
                        when (container.apiClient.revokeDevice(
                            saved, previousDeviceId,
                        )) {
                            is ApiResult.Success -> DiagLog.log(
                                "Dispositivo anterior revogado no Mac",
                            )
                            else -> DiagLog.log(
                                "Não revogou o dispositivo anterior; " +
                                    "revogue em Dispositivos pareados",
                            )
                        }
                    }
                    if (announceSuccess) {
                        show(strings.success, isError = false)
                    }
                    saved
                }
            }
        }
    }

    private fun endpointFrom(
        form: ManualForm,
        strings: PairingStrings,
    ): MacEndpoint? {
        val host = form.host.trim()
        if (!PairingParser.isValidHost(host)) {
            show(strings.errorHost, isError = true)
            return null
        }
        val port = form.port.trim().toIntOrNull()
        if (port == null || port !in 1..65535) {
            show(strings.errorPort, isError = true)
            return null
        }
        val fingerprint = form.tlsFingerprint.trim()
            .takeIf { it.isNotEmpty() }
        if (form.tls && !TlsFingerprint.isValid(fingerprint)) {
            show(strings.errorTlsFingerprint, isError = true)
            return null
        }
        return MacEndpoint(
            host = host,
            port = port,
            tls = form.tls,
            // Fingerprint sem TLS não viaja: não degrada nem confunde.
            tlsFingerprint = if (form.tls) fingerprint else null,
        )
    }
}

/** Textos resolvidos na UI para o ViewModel não guardar strings fixas. */
data class PairingStrings(
    val invalidCode: String,
    val unreachable: String,
    val rateLimited: String,
    val unauthorized: String,
    val errorHost: String,
    val errorPort: String,
    val errorCredential: String,
    val limitReached: String,
    val success: String,
    val infoFailedSaved: String,
    val errorTlsFingerprint: String,
    val saveFailed: String,
    val testOk: (String, String) -> String,
    val testOkCode: (String) -> String,
)

/**
 * R8-2: token só para o MESMO endereço/porta (e fingerprint, com TLS),
 * para o agente substituir o dispositivo sem contar no limite.
 * Nunca para outro endereço.
 */
internal fun existingTokenFor(
    endpoint: MacEndpoint,
    macs: List<MacDevice>,
): String? = macs.firstOrNull { mac ->
    mac.host.equals(endpoint.host, ignoreCase = true) &&
        mac.port == endpoint.port && mac.tls == endpoint.tls &&
        (!endpoint.tls ||
            mac.tlsFingerprint.equals(
                endpoint.tlsFingerprint, ignoreCase = true,
            ))
}?.token
