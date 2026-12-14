package ru.evilraider.adguardsplit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.evilraider.adguardsplit.data.SplitConfig
import ru.evilraider.adguardsplit.xposed.FlClashWatchdogPolicy
import ru.evilraider.adguardsplit.xposed.FlClashWatchdogPolicy.RecoveryAction
import ru.evilraider.adguardsplit.xposed.FlClashWatchdogPolicy.Trigger

class FlClashWatchdogPolicyTest {

    @Test
    fun disabledWatchdogNeverTriggersOrActs() {
        val policy = FlClashWatchdogPolicy(failureThreshold = 1)
        assertFalse(policy.shouldProbeOnFailure(enabled = false, nowMs = 1_000L))
        assertFalse(policy.shouldProbeOnEvent(enabled = false, nowMs = 1_000L))
        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(enabled = false, Trigger.PROXY_FAILED, localPortOpen = false, nowMs = 1_000L)
        )
    }

    @Test
    fun requiresConsecutiveFailuresWithinWindowAndResetsOnSuccess() {
        val policy = FlClashWatchdogPolicy(
            failureThreshold = 2,
            failureWindowMs = 10_000L,
            failureCooldownMs = 25_000L
        )

        // First failure does not trigger probe yet
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 1_000L))

        // Success resets streak
        policy.onProxySuccess()
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 2_000L))

        // Second consecutive failure within window triggers probe
        assertTrue(policy.shouldProbeOnFailure(enabled = true, nowMs = 5_000L))
    }

    @Test
    fun staleFailureOutsideWindowStartsNewStreak() {
        val policy = FlClashWatchdogPolicy(
            failureThreshold = 2,
            failureWindowMs = 10_000L
        )
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 1_000L))
        // 20s later (> 10s window) starts a fresh count of 1
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 21_000L))
        assertTrue(policy.shouldProbeOnFailure(enabled = true, nowMs = 22_000L))
    }

    @Test
    fun enforcesCooldownAfterRecovery() {
        val policy = FlClashWatchdogPolicy(
            failureThreshold = 2,
            failureWindowMs = 10_000L,
            failureCooldownMs = 25_000L,
            eventCooldownMs = 10_000L
        )

        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 1_000L))
        assertTrue(policy.shouldProbeOnFailure(enabled = true, nowMs = 2_000L))
        assertEquals(
            RecoveryAction.START,
            policy.decideAction(enabled = true, Trigger.PROXY_FAILED, localPortOpen = false, nowMs = 2_000L)
        )

        // Within 25s failure cooldown -> blocked
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 10_000L))
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 26_999L))
        // Within 10s event cooldown -> blocked, after 10s -> allowed
        assertFalse(policy.shouldProbeOnEvent(enabled = true, nowMs = 11_999L))
        assertTrue(policy.shouldProbeOnEvent(enabled = true, nowMs = 12_000L))

        // After 25s failure cooldown -> allowed again
        assertFalse(policy.shouldProbeOnFailure(enabled = true, nowMs = 27_000L))
        assertTrue(policy.shouldProbeOnFailure(enabled = true, nowMs = 28_000L))
    }

    @Test
    fun userPresentDoesNotDisturbHealthyOpenPort() {
        val policy = FlClashWatchdogPolicy(eventCooldownMs = 10_000L)
        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(enabled = true, Trigger.USER_PRESENT, localPortOpen = true, nowMs = 5_000L)
        )
        // Because action was NONE, cooldown was NOT consumed
        assertTrue(policy.shouldProbeOnEvent(enabled = true, nowMs = 5_500L))

        // Closed port on unlock triggers START
        assertEquals(
            RecoveryAction.START,
            policy.decideAction(enabled = true, Trigger.USER_PRESENT, localPortOpen = false, nowMs = 6_000L)
        )
    }

    @Test
    fun openPortOnFailureOrNetworkChangeTriggersResetNetwork() {
        val policy = FlClashWatchdogPolicy()
        assertEquals(
            RecoveryAction.RESET_NETWORK,
            policy.decideAction(enabled = true, Trigger.PROXY_FAILED, localPortOpen = true, nowMs = 1_000L)
        )
        assertEquals(
            RecoveryAction.RESET_NETWORK,
            policy.decideAction(enabled = true, Trigger.NETWORK_CHANGED, localPortOpen = true, nowMs = 50_000L)
        )
    }

    @Test
    fun splitConfigSerializesFlClashWatchdog() {
        val defaultCfg = SplitConfig.fromJson("{}")
        assertFalse(defaultCfg.flClashWatchdog)

        val enabledCfg = SplitConfig(flClashWatchdog = true)
        val roundTripped = SplitConfig.fromJson(enabledCfg.toJson())
        assertTrue(roundTripped.flClashWatchdog)
    }
}
