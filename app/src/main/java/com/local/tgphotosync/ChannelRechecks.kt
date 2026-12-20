package com.local.tgphotosync

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 仅持有本次服务的频道权限复核。检查本身不接触相册，也不发送探测消息。 */
internal class ChannelRechecks(
    private val executor: ScheduledThreadPoolExecutor,
    private val active: () -> Boolean,
    private val refresh: () -> Unit,
    private val wake: () -> Unit
) {
    private class Check(val verify: (() -> Boolean) -> Boolean) {
        var delayMinutes = 5
        var due = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(5)
    }
    val blocked = ConcurrentHashMap<String, String>()
    private val checks = ConcurrentHashMap<String, Check>()
    private val busy = AtomicBoolean()
    @Volatile private var closed = false
    val count get() = checks.size
    val checking get() = busy.get()
    private val timer = executor.scheduleWithFixedDelay({ request(false) }, 1, 1, TimeUnit.MINUTES)

    @Synchronized fun block(target: String, reason: String, verify: ((() -> Boolean) -> Boolean)?) {
        if (closed) return
        blocked[target] = reason
        if (verify == null) checks.remove(target) else checks[target] = Check(verify)
    }

    @Synchronized fun discard(target: String) {
        checks.remove(target)
        blocked.remove(target)
    }

    fun request(manual: Boolean) {
        if (closed || !active() || busy.get()) return
        val now = SystemClock.elapsedRealtime()
        val batch = checks.entries.mapNotNull { (target, check) ->
            if (manual || now >= check.due) target to check else null
        }
        if (batch.isEmpty() || !busy.compareAndSet(false, true)) return
        refresh()
        try {
            executor.execute {
                try {
                    for ((target, check) in batch) {
                        val cancelled = { closed || !active() || checks[target] !== check || Thread.currentThread().isInterrupted }
                        if (cancelled()) continue
                        val verified = try { check.verify(cancelled) } catch (_: Exception) { false }
                        synchronized(this) {
                            if (!cancelled()) {
                                if (verified) {
                                    discard(target)
                                    wake()
                                } else {
                                    check.due = SystemClock.elapsedRealtime() + TimeUnit.MINUTES.toMillis(check.delayMinutes.toLong())
                                    check.delayMinutes = (check.delayMinutes * 2).coerceAtMost(30)
                                }
                            }
                        }
                    }
                } finally {
                    busy.set(false)
                    if (!closed) refresh()
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            busy.set(false) // 服务已结束
        }
    }

    @Synchronized fun close() {
        closed = true
        timer.cancel(false)
        checks.clear()
        blocked.clear()
    }
}
