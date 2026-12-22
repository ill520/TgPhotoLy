package com.local.tgphotosync

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import java.security.MessageDigest
import java.util.Locale

/**
 * 同一接收方两次请求的最小间隔，依据 Telegram 机器人 FAQ：同一会话尽量每秒不超过 1 条；群组每分钟最多 20 条。
 * 正数 ID 是与个人的私聊，按 1.1 秒；负数 ID（群组、超级群、频道）及无法识别的目标按 3.05 秒。
 * 同一接收方跨机器人共用发送间隔。429 则暂停该机器人的全部请求，旧版未分身份的冷却仍全局生效。
 */
internal fun telegramSendIntervalMs(target: String): Long =
    if ((target.trim().toLongOrNull() ?: 0L) > 0L) PRIVATE_CHAT_INTERVAL_MS else GROUP_CHAT_INTERVAL_MS

internal const val PRIVATE_CHAT_INTERVAL_MS = 1_100L
internal const val GROUP_CHAT_INTERVAL_MS = 3_050L

/** 等待期间每隔 1 秒检查一次是否已暂停或停止。 */
internal const val RATE_WAIT_SLICE_MS = 1_000L

/** 服务端给出的正整数秒数完整保留，缺失或无效时保守等 15 秒。 */
internal fun clampRetryAfter(seconds: Int?, fallback: Int = 15): Int =
    seconds?.takeIf { it > 0 } ?: fallback.coerceAtLeast(1)

internal class TelegramRateGate private constructor(
    private val botKey: String,
    private val shared: Lazy<RateState>
) {
    constructor(context: Context) : this(GLOBAL_KEY, sharedRateState(context.applicationContext))
    constructor(context: Context, token: String) : this(keyForToken(token), sharedRateState(context.applicationContext))

    private val state by shared

    fun forToken(token: String): TelegramRateGate {
        val key = keyForToken(token)
        return if (botKey == key) this else TelegramRateGate(key, shared)
    }

    fun awaitAvailability(target: String, checkActive: () -> Unit) =
        awaitAvailability(state, "channel_" + hashTarget(target), checkActive)

    fun serverWaitRemainingMs(): Long = synchronized(state) {
        (state.serverDeadline(botKey) - SystemClock.elapsedRealtime()).coerceAtLeast(0)
    }

    private fun awaitAvailability(gate: RateState, key: String, checkActive: () -> Unit) {
        while (true) {
            checkActive()
            val delay = synchronized(gate) { gate.remaining(key, botKey) }
            if (delay <= 0L) return
            // 分段等待：暂停或停止后最多 1 秒内响应，不必睡满服务器要求的全部时间。
            Thread.sleep(delay.coerceAtMost(RATE_WAIT_SLICE_MS))
        }
    }

    fun awaitTurn(
        target: String,
        beforeTransmit: () -> Unit = {},
        definitelyNotDelivered: () -> Unit = {},
        messageCount: Int = 1,
        checkActive: () -> Unit
    ) {
        val key = "channel_" + hashTarget(target)
        // 一次文件组请求会产生多条消息，为每个文件预留频道配额。
        val interval = telegramSendIntervalMs(target) * messageCount
        val gate = state
        while (true) {
            awaitAvailability(gate, key, checkActive)
            // SQLite 记录可能较慢。建连和落盘均完成后再确定实际发送时刻。
            beforeTransmit()
            var reserved = false
            try {
                synchronized(gate) {
                    checkActive()
                    if (gate.remaining(key, botKey) <= 0L) {
                        gate.save(key, SystemClock.elapsedRealtime() + interval)
                        gate.channels[key] = SystemClock.elapsedRealtime() + interval
                        reserved = true
                    }
                }
                if (reserved) return
            } finally {
                // 另一频道刚触发 429 或被暂停，尚未打开请求体，可安全清除记录。
                if (!reserved) definitelyNotDelivered()
            }
        }
    }

    fun deferAll(seconds: Int) {
        val gate = state
        synchronized(gate) {
            val until = SystemClock.elapsedRealtime() + clampRetryAfter(seconds).toLong() * 1000L
            if (until > gate.serverDeadline(botKey)) {
                gate.cooldowns[botKey] = until
                gate.save(botKey, until)
            }
        }
    }

    private class RateState(context: Context) {
        private val prefs = context.getSharedPreferences("tg_sync_rate", Context.MODE_PRIVATE)
        private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        private val initializedAt = SystemClock.elapsedRealtime()
        val channels = HashMap<String, Long>()
        val cooldowns = hashMapOf(GLOBAL_KEY to restore(GLOBAL_KEY))

        init {
            if (prefs.contains("wall")) {
                // 旧版使用一个截止时间同时维护限频与 429，因此接续时按全局冷却处理。
                val legacy = restore("")
                val globalDeadline = maxOf(cooldowns.getValue(GLOBAL_KEY), legacy, initializedAt + MIN_INTERVAL_MS)
                cooldowns[GLOBAL_KEY] = globalDeadline
                val edit = prefs.edit().remove("elapsed").remove("wall").remove("boot")
                putDeadline(edit, GLOBAL_KEY, globalDeadline)
                check(edit.commit()) { "无法接续 Telegram 请求限频" }
            }
        }

        fun restoreChannel(key: String): Long {
            if (!prefs.contains("${key}wall")) return 0L
            // 进程被停止时，旧请求可能晚于保存截止值的一瞬才真正发出。
            return maxOf(restore(key), initializedAt + MIN_INTERVAL_MS)
        }

        fun serverDeadline(botKey: String): Long =
            maxOf(cooldowns.getValue(GLOBAL_KEY), cooldowns.getOrPut(botKey) { restore(botKey) })

        fun remaining(key: String, botKey: String): Long =
            maxOf(channels.getOrPut(key) { restoreChannel(key) }, serverDeadline(botKey)) - SystemClock.elapsedRealtime()

        fun save(key: String, until: Long) {
            val edit = prefs.edit()
            putDeadline(edit, key, until)
            check(edit.commit()) { "无法保存 Telegram 请求限频" }
        }

        private fun putDeadline(edit: SharedPreferences.Editor, key: String, until: Long) {
            val remaining = (until - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            edit.putLong("${key}elapsed", until)
                .putLong("${key}wall", System.currentTimeMillis() + remaining)
                .putLong("${key}duration", remaining)
                .putInt("${key}boot", boot)
        }

        private fun restore(key: String): Long {
            val wall = prefs.getLong("${key}wall", 0L)
            if (wall == 0L) return 0L
            val now = SystemClock.elapsedRealtime()
            // 跨重启时若系统时间回拨，最多恢复当时剩余的等待。旧格式最多保存过一小时。
            val duration = prefs.getLong("${key}duration", 3_600_000L).coerceIn(0L, Int.MAX_VALUE * 1_000L)
            return if (boot >= 0 && prefs.getInt("${key}boot", -2) == boot) {
                prefs.getLong("${key}elapsed", 0L).coerceIn(0L, now + duration)
            } else {
                now + (wall - System.currentTimeMillis()).coerceIn(0L, duration)
            }
        }
    }

    private companion object {
        /** 进程重启或旧版接续时的保守等待：不知道上一条发往哪类会话，按群组间隔。 */
        const val MIN_INTERVAL_MS = GROUP_CHAT_INTERVAL_MS
        const val GLOBAL_KEY = "global_"
        val sharedLock = Any()
        var sharedState: RateState? = null

        fun sharedRateState(context: Context) = lazy {
            synchronized(sharedLock) {
                sharedState ?: RateState(context).also { sharedState = it }
            }
        }

        // 只使用规范化的机器人数字 ID。更换同一机器人的令牌不会重置冷却。
        fun keyForToken(token: String): String {
            val id = token.trim().substringBefore(':', "").toLongOrNull()?.takeIf { it > 0L } ?: return GLOBAL_KEY
            return "bot_" + hashTarget(id.toString())
        }

        fun hashTarget(target: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(target.trim().lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) } + "_"
    }
}
