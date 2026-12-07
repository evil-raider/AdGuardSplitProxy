package ru.evilraider.adguardsplit.xposed

import android.net.Uri
import android.os.Bundle
import ru.evilraider.adguardsplit.Constants
import ru.evilraider.adguardsplit.data.ModeOverride
import ru.evilraider.adguardsplit.data.NetworkKind
import java.text.SimpleDateFormat
import java.util.ArrayList
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Buffered asynchronous debug logger running inside the AdGuard process.
 * Zero-cost no-op when `SplitConfig.debugLogging == false`.
 *
 * Batches lines and flushes them via our companion app's `ConfigProvider.append_logs`,
 * which writes 12-hour rotating files with 7-day automatic retention on disk.
 */
object HookLogger {

    private const val FLUSH_INTERVAL_SEC = 2L
    private const val FLUSH_BATCH_THRESHOLD = 25
    private const val MAX_QUEUE_SIZE = 500
    private const val DECISION_THROTTLE_MS = 15_000L

    private val queue = ConcurrentLinkedQueue<String>()
    private val queueSize = AtomicInteger(0)
    private val schedulerStarted = AtomicBoolean(false)
    private val flushScheduled = AtomicBoolean(false)

    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "SplitProxyLogFlusher").apply { isDaemon = true }
    }

    private data class DecisionThrottleState(
        val key: String,
        var lastLoggedMs: Long,
        var suppressedCount: Int
    )

    private val lastDecisionByUid = ConcurrentHashMap<Int, DecisionThrottleState>()

    private val timeFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    fun isEnabled(): Boolean = HookState.config.get().debugLogging

    fun logEvent(category: String, message: String) {
        if (!isEnabled()) return
        enqueue("$category | $message")
    }

    fun logDecision(
        uid: Int,
        packages: Array<String>?,
        network: NetworkKind,
        mode: ModeOverride,
        decision: Boolean?,
        delegateRaw: Any?
    ) {
        if (!isEnabled()) return

        val decisionStr = when (decision) {
            true -> "VPN"
            false -> "DIRECT"
            null -> "DELEGATE_ADGUARD"
        }
        val key = "${network.wireName}|${mode.wireName}|$decisionStr"
        val now = System.currentTimeMillis()
        val prev = lastDecisionByUid[uid]

        if (prev != null && prev.key == key && (now - prev.lastLoggedMs) < DECISION_THROTTLE_MS) {
            prev.suppressedCount++
            return
        }

        val repeatSuffix = if (prev != null && prev.suppressedCount > 0) {
            " (+${prev.suppressedCount} repeated)"
        } else {
            ""
        }
        lastDecisionByUid[uid] = DecisionThrottleState(key, now, 0)

        val pkgText = if (packages.isNullOrEmpty()) "<none>" else packages.joinToString(",")
        val bypassed = !packages.isNullOrEmpty() &&
            packages.any { it in HookState.adGuardBypassedPackages.get() }
        val bypassFlag = if (bypassed) " [TUN_BYPASSED]" else ""
        val origStr = delegateRaw?.toString()?.take(80) ?: "null"

        enqueue(
            "ROUTE | net=${network.wireName} mode=${mode.wireName} uid=$uid pkg=$pkgText -> " +
                "$decisionStr$bypassFlag$repeatSuffix | adguardOrig=$origStr"
        )
    }

    fun flushNow() {
        executor.execute { flushInternal() }
    }

    private fun enqueue(payload: String) {
        if (queueSize.get() >= MAX_QUEUE_SIZE) {
            queue.poll()
            queueSize.decrementAndGet()
        }
        val ts = timeFmt.get()!!.format(Date())
        queue.offer("$ts | $payload")
        val size = queueSize.incrementAndGet()

        if (schedulerStarted.compareAndSet(false, true)) {
            executor.scheduleWithFixedDelay(
                { flushInternal() },
                FLUSH_INTERVAL_SEC,
                FLUSH_INTERVAL_SEC,
                TimeUnit.SECONDS
            )
        }
        if (size >= FLUSH_BATCH_THRESHOLD && flushScheduled.compareAndSet(false, true)) {
            executor.execute {
                flushScheduled.set(false)
                flushInternal()
            }
        }
    }

    private fun flushInternal() {
        val ctx = HookState.appContextRef.get() ?: return
        val batch = ArrayList<String>(64)
        while (batch.size < 100) {
            val line = queue.poll() ?: break
            queueSize.decrementAndGet()
            batch.add(line)
        }
        if (batch.isEmpty()) return

        try {
            val uri = Uri.parse("content://${Constants.PROVIDER_AUTHORITY}")
            val extras = Bundle().apply {
                putStringArrayList(Constants.EXTRA_LOG_LINES, batch)
            }
            ctx.contentResolver.call(uri, Constants.PROVIDER_METHOD_APPEND_LOGS, null, extras)
        } catch (_: Throwable) {
            // Companion app may be upgrading or unavailable; drop silently to never impact AdGuard
        }
    }
}
