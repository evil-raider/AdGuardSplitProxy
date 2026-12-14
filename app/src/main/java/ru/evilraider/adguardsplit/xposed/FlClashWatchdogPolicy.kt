package ru.evilraider.adguardsplit.xposed

/**
 * Pure event-driven state machine for the FlClash watchdog (zero timers/polling).
 *
 * Tracks consecutive outbound proxy failures, enforces cooldowns so dead mobile
 * signal never causes recovery loops, and chooses between starting FlClash
 * (when the local proxy port is closed) and resetting its network sockets
 * (when the local proxy port is open but upstream connections fail).
 */
class FlClashWatchdogPolicy(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val failureWindowMs: Long = DEFAULT_FAILURE_WINDOW_MS,
    private val failureCooldownMs: Long = DEFAULT_FAILURE_COOLDOWN_MS,
    private val eventCooldownMs: Long = DEFAULT_EVENT_COOLDOWN_MS
) {
    enum class Trigger {
        PROXY_FAILED,
        NETWORK_CHANGED,
        USER_PRESENT
    }

    enum class RecoveryAction {
        NONE,
        START,
        RESET_NETWORK
    }

    private val lock = Any()
    private var consecutiveFailures = 0
    private var firstFailureMs = 0L
    private var lastRecoveryMs = Long.MIN_VALUE / 2

    fun onProxySuccess() {
        synchronized(lock) {
            consecutiveFailures = 0
            firstFailureMs = 0L
        }
    }

    /**
     * Records a failed outbound proxy request and returns true if the policy
     * authorizes probing the local proxy port and attempting recovery.
     */
    fun shouldProbeOnFailure(enabled: Boolean, nowMs: Long): Boolean {
        if (!enabled) return false
        synchronized(lock) {
            if (nowMs - lastRecoveryMs < failureCooldownMs) {
                return false
            }
            if (consecutiveFailures == 0 || nowMs - firstFailureMs > failureWindowMs) {
                consecutiveFailures = 1
                firstFailureMs = nowMs
            } else {
                consecutiveFailures++
            }
            if (consecutiveFailures >= failureThreshold) {
                consecutiveFailures = 0
                firstFailureMs = 0L
                return true
            }
            return false
        }
    }

    /**
     * Checks whether a network-change or screen-unlock event passes cooldown.
     */
    fun shouldProbeOnEvent(enabled: Boolean, nowMs: Long): Boolean {
        if (!enabled) return false
        synchronized(lock) {
            return (nowMs - lastRecoveryMs) >= eventCooldownMs
        }
    }

    /**
     * Chooses the recovery action based on the trigger and whether FlClash's
     * local proxy port is currently accepting TCP connections.
     */
    fun decideAction(
        enabled: Boolean,
        trigger: Trigger,
        localPortOpen: Boolean,
        nowMs: Long
    ): RecoveryAction {
        if (!enabled) return RecoveryAction.NONE
        val action = when (trigger) {
            Trigger.PROXY_FAILED ->
                if (localPortOpen) RecoveryAction.RESET_NETWORK else RecoveryAction.START

            Trigger.NETWORK_CHANGED ->
                if (localPortOpen) RecoveryAction.RESET_NETWORK else RecoveryAction.START

            Trigger.USER_PRESENT ->
                // Never disturb healthy open sockets just because the user unlocked the screen
                if (localPortOpen) RecoveryAction.NONE else RecoveryAction.START
        }
        if (action != RecoveryAction.NONE) {
            synchronized(lock) {
                lastRecoveryMs = nowMs
                consecutiveFailures = 0
                firstFailureMs = 0L
            }
        }
        return action
    }

    fun reset() {
        synchronized(lock) {
            consecutiveFailures = 0
            firstFailureMs = 0L
            lastRecoveryMs = Long.MIN_VALUE / 2
        }
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 2
        const val DEFAULT_FAILURE_WINDOW_MS = 15_000L
        const val DEFAULT_FAILURE_COOLDOWN_MS = 25_000L
        const val DEFAULT_EVENT_COOLDOWN_MS = 10_000L
    }
}
