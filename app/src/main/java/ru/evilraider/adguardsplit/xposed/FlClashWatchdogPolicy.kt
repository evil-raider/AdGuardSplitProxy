package ru.evilraider.adguardsplit.xposed

/**
 * Pure event-driven state machine for the FlClash watchdog (zero timers/polling).
 *
 * Strictly start-only: never resets or interrupts live proxy connections on traffic
 * or network glitches. Only triggers a start recovery when:
 * - watchdog is enabled,
 * - a physical network is currently available,
 * - FlClash was not manually stopped by the user, and
 * - FlClash's local split proxy ports (7891/7892) are actually closed.
 */
class FlClashWatchdogPolicy(
    private val eventCooldownMs: Long = DEFAULT_EVENT_COOLDOWN_MS
) {
    enum class Trigger {
        NETWORK_CHANGED,
        USER_PRESENT
    }

    enum class RecoveryAction {
        NONE,
        START
    }

    private val lock = Any()
    private var hasRecovered = false
    private var lastRecoveryElapsedMs = 0L

    /**
     * Checks whether a network-recovery or screen-unlock event may probe local ports.
     */
    fun shouldProbeOnEvent(
        enabled: Boolean,
        hasPhysicalNetwork: Boolean,
        userStopped: Boolean,
        elapsedNowMs: Long
    ): Boolean {
        if (!enabled || !hasPhysicalNetwork || userStopped) return false
        synchronized(lock) {
            return !hasRecovered || (elapsedNowMs - lastRecoveryElapsedMs) >= eventCooldownMs
        }
    }

    /**
     * Chooses the recovery action based on current state and whether FlClash's
     * local split proxy port is currently accepting TCP connections.
     *
     * Never resets an already-open port.
     */
    fun decideAction(
        enabled: Boolean,
        hasPhysicalNetwork: Boolean,
        userStopped: Boolean,
        @Suppress("UNUSED_PARAMETER") trigger: Trigger,
        localPortOpen: Boolean,
        elapsedNowMs: Long
    ): RecoveryAction {
        if (!enabled || !hasPhysicalNetwork || userStopped || localPortOpen) {
            return RecoveryAction.NONE
        }
        synchronized(lock) {
            hasRecovered = true
            lastRecoveryElapsedMs = elapsedNowMs
        }
        return RecoveryAction.START
    }

    fun reset() {
        synchronized(lock) {
            hasRecovered = false
            lastRecoveryElapsedMs = 0L
        }
    }

    companion object {
        const val DEFAULT_EVENT_COOLDOWN_MS = 10_000L
    }
}
