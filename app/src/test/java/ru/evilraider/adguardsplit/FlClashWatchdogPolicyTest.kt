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
    fun disabledOrOfflineOrManuallyStoppedNeverTriggersOrActs() {
        val policy = FlClashWatchdogPolicy()
        assertFalse(policy.shouldProbeOnEvent(enabled = false, hasPhysicalNetwork = true, userStopped = false, elapsedNowMs = 1_000L))
        assertFalse(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = false, userStopped = false, elapsedNowMs = 1_000L))
        assertFalse(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = true, userStopped = true, elapsedNowMs = 1_000L))

        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(
                enabled = false,
                hasPhysicalNetwork = true,
                userStopped = false,
                trigger = Trigger.USER_PRESENT,
                localPortOpen = false,
                elapsedNowMs = 1_000L
            )
        )
        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(
                enabled = true,
                hasPhysicalNetwork = false,
                userStopped = false,
                trigger = Trigger.NETWORK_CHANGED,
                localPortOpen = false,
                elapsedNowMs = 1_000L
            )
        )
        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(
                enabled = true,
                hasPhysicalNetwork = true,
                userStopped = true,
                trigger = Trigger.USER_PRESENT,
                localPortOpen = false,
                elapsedNowMs = 1_000L
            )
        )
    }

    @Test
    fun openPortNeverInterruptsLiveConnections() {
        val policy = FlClashWatchdogPolicy(eventCooldownMs = 10_000L)

        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(
                enabled = true,
                hasPhysicalNetwork = true,
                userStopped = false,
                trigger = Trigger.NETWORK_CHANGED,
                localPortOpen = true,
                elapsedNowMs = 5_000L
            )
        )
        assertEquals(
            RecoveryAction.NONE,
            policy.decideAction(
                enabled = true,
                hasPhysicalNetwork = true,
                userStopped = false,
                trigger = Trigger.USER_PRESENT,
                localPortOpen = true,
                elapsedNowMs = 5_100L
            )
        )

        // Because no recovery happened, cooldown was NOT consumed
        assertTrue(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = true, userStopped = false, elapsedNowMs = 5_200L))
    }

    @Test
    fun enforcesMonotonicCooldownStartingFromZeroElapsedTime() {
        val policy = FlClashWatchdogPolicy(eventCooldownMs = 10_000L)

        // Even at elapsedNowMs == 0L right after boot, the first closed-port event must succeed
        assertTrue(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = true, userStopped = false, elapsedNowMs = 0L))
        assertEquals(
            RecoveryAction.START,
            policy.decideAction(
                enabled = true,
                hasPhysicalNetwork = true,
                userStopped = false,
                trigger = Trigger.USER_PRESENT,
                localPortOpen = false,
                elapsedNowMs = 0L
            )
        )

        // Within 10s cooldown -> blocked
        assertFalse(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = true, userStopped = false, elapsedNowMs = 9_999L))

        // At 10s -> allowed again
        assertTrue(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = true, userStopped = false, elapsedNowMs = 10_000L))
        assertEquals(
            RecoveryAction.START,
            policy.decideAction(
                enabled = true,
                hasPhysicalNetwork = true,
                userStopped = false,
                trigger = Trigger.NETWORK_CHANGED,
                localPortOpen = false,
                elapsedNowMs = 10_000L
            )
        )

        // Reset clears cooldown immediately
        policy.reset()
        assertTrue(policy.shouldProbeOnEvent(enabled = true, hasPhysicalNetwork = true, userStopped = false, elapsedNowMs = 10_100L))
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
