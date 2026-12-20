package br.dev.painelmac.domain

/**
 * Perfis de energia do modo painel (seção 10.11). Num Fire HD (LCD) o que
 * mais gasta é a luz de fundo: brilho baixo e tela apagada valem mais que tema.
 */
enum class PowerProfile(
    val activeIntervalSeconds: Int,
    val idleIntervalSeconds: Int,
    val activeBrightness: Float,
    val idleBrightness: Float,
    val animations: Boolean,
) {
    REALTIME(2, 5, 0.40f, 0.15f, true),
    ECONOMY(10, 30, 0.30f, 0.10f, true),
    MAX_ECONOMY(15, 120, 0.25f, 0.03f, false),
    PROTECTION(0, 0, 0.05f, 0.01f, false),
}

enum class DisplayMode { ALWAYS_VISIBLE, ON_DEMAND }

enum class PowerProfileChoice { AUTO, REALTIME, ECONOMY, MAX_ECONOMY, PROTECTION }

enum class DisplayModeChoice { AUTO, ALWAYS_VISIBLE, ON_DEMAND }

data class PowerSelection(
    val profile: PowerProfile,
    val displayMode: DisplayMode,
    val screenOnSeconds: Int,
)

object PowerProfileSelector {
    const val HYSTERESIS_POINTS = 3
    const val DEFAULT_SCREEN_ON_SECONDS = 60
    const val LOW_BATTERY_SCREEN_ON_SECONDS = 15

    /**
     * Perfil automático pela bateria do tablet, com margem de 3 pontos para
     * não alternar: subir de faixa exige passar do limite + 3; descer é imediato.
     */
    fun selectAuto(
        batteryPercent: Int,
        plugged: Boolean,
        previous: PowerSelection?,
    ): PowerSelection {
        if (plugged) {
            return PowerSelection(
                PowerProfile.MAX_ECONOMY, DisplayMode.ALWAYS_VISIBLE,
                DEFAULT_SCREEN_ON_SECONDS,
            )
        }
        val percent = batteryPercent.coerceIn(0, 100)
        val previousMode = previous?.displayMode
        val previousProfile = previous?.profile
        return when {
            percent <= 8 ||
                (previousProfile == PowerProfile.PROTECTION &&
                    percent <= 8 + HYSTERESIS_POINTS) ->
                PowerSelection(
                    PowerProfile.PROTECTION, DisplayMode.ON_DEMAND,
                    LOW_BATTERY_SCREEN_ON_SECONDS,
                )
            percent <= 20 ->
                PowerSelection(
                    PowerProfile.MAX_ECONOMY, DisplayMode.ON_DEMAND,
                    LOW_BATTERY_SCREEN_ON_SECONDS,
                )
            percent <= 50 ||
                (previousMode == DisplayMode.ON_DEMAND &&
                    percent <= 50 + HYSTERESIS_POINTS) ->
                PowerSelection(
                    PowerProfile.MAX_ECONOMY, DisplayMode.ON_DEMAND,
                    DEFAULT_SCREEN_ON_SECONDS,
                )
            else ->
                PowerSelection(
                    PowerProfile.MAX_ECONOMY, DisplayMode.ALWAYS_VISIBLE,
                    DEFAULT_SCREEN_ON_SECONDS,
                )
        }
    }

    fun resolve(
        profileChoice: PowerProfileChoice,
        displayChoice: DisplayModeChoice,
        configuredScreenOnSeconds: Int,
        batteryPercent: Int,
        plugged: Boolean,
        previous: PowerSelection?,
    ): PowerSelection {
        val auto = selectAuto(batteryPercent, plugged, previous)
        val profile = when (profileChoice) {
            PowerProfileChoice.AUTO -> auto.profile
            PowerProfileChoice.REALTIME -> PowerProfile.REALTIME
            PowerProfileChoice.ECONOMY -> PowerProfile.ECONOMY
            PowerProfileChoice.MAX_ECONOMY -> PowerProfile.MAX_ECONOMY
            PowerProfileChoice.PROTECTION -> PowerProfile.PROTECTION
        }
        val displayMode = when (displayChoice) {
            DisplayModeChoice.AUTO -> auto.displayMode
            DisplayModeChoice.ALWAYS_VISIBLE -> DisplayMode.ALWAYS_VISIBLE
            DisplayModeChoice.ON_DEMAND -> DisplayMode.ON_DEMAND
        }
        val screenOn = if (profileChoice == PowerProfileChoice.AUTO &&
            displayChoice == DisplayModeChoice.AUTO
        ) {
            auto.screenOnSeconds
        } else {
            configuredScreenOnSeconds.coerceIn(15, 300)
        }
        return PowerSelection(profile, displayMode, screenOn)
    }
}

object PollingScheduler {
    const val ACTIVE_WINDOW_MS = 30_000L
    const val HTTP_MIN_INTERVAL_SECONDS = 10

    enum class Transport { WEBSOCKET, HTTP, NONE }

    fun isActive(lastTouchMs: Long?, nowMs: Long): Boolean {
        val last = lastTouchMs ?: return false
        return nowMs - last < ACTIVE_WINDOW_MS
    }

    /** Intervalo atual em segundos; 0 significa não atualizar (Proteção). */
    fun intervalSeconds(profile: PowerProfile, active: Boolean, night: Boolean): Int {
        if (profile == PowerProfile.PROTECTION) return 0
        val effective = if (night) PowerProfile.MAX_ECONOMY else profile
        return if (active) effective.activeIntervalSeconds
        else effective.idleIntervalSeconds
    }

    /** Abaixo de 10 s WebSocket; 10 s ou mais, HTTP sem socket aberto. */
    fun transport(intervalSeconds: Int): Transport = when {
        intervalSeconds <= 0 -> Transport.NONE
        intervalSeconds >= HTTP_MIN_INTERVAL_SECONDS -> Transport.HTTP
        else -> Transport.WEBSOCKET
    }

    fun brightness(profile: PowerProfile, active: Boolean, night: Boolean): Float {
        if (night) return 0.01f
        return if (active) profile.activeBrightness else profile.idleBrightness
    }

    fun isNight(hour: Int, enabled: Boolean, startHour: Int, endHour: Int): Boolean {
        if (!enabled || startHour == endHour) return false
        return if (startHour < endHour) {
            hour in startHour until endHour
        } else {
            hour >= startHour || hour < endHour
        }
    }
}
