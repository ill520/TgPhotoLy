package com.local.tgphotosync

import android.app.Application
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

internal enum class PinKind(val digits: Int, val title: Int) {
    APP(6, R.string.pin_app_title),
    ROUTES(4, R.string.pin_routes_title)
}

/**
 * Only salted, Keystore-keyed verifiers are persisted. The retry counter and deadline
 * have a separate MAC. Neither short PIN is a key for decrypting a bot credential.
 * All operations except the enabled flag run on the single PIN worker.
 */
internal object PinStore {
    private const val TRIES = 5
    private const val FORMAT = 1
    private const val SALT = 16
    private const val HASH = 32
    private const val PAYLOAD = 4 + SALT + HASH + 4 + 4 + 8
    private const val ANDROID_STORE = "AndroidKeyStore"
    private const val ALGORITHM = KeyProperties.KEY_ALGORITHM_HMAC_SHA256
    private lateinit var app: Application
    @Volatile private var active = emptySet<PinKind>()

    fun init(application: Application) {
        app = application
        PinFingerprint.init(application)
        active = PinKind.entries.filter { kind ->
            val path = file(kind).baseFile
            path.exists() || File(path.path + ".bak").exists()
        }.toSet()
    }

    fun enabled(kind: PinKind) = kind in active
    fun any() = active.isNotEmpty()

    // This proof stays in the current challenge only. A second edit invalidates it.
    // 指纹得到的凭证只能解锁，不能用来修改或关闭密码。
    class Proof internal constructor(
        internal val kind: PinKind, internal val verifier: ByteArray, internal val fingerprint: Boolean = false
    )
    sealed interface Result {
        class Accepted(val proof: Proof) : Result
        class Incorrect(val remaining: Int) : Result
        class Wait(val millis: Long) : Result
        object Ready : Result
        object Changed : Result
        object Unavailable : Result
    }

    private class State(
        val salt: ByteArray,
        val verifier: ByteArray,
        val attempts: Int = 0,
        val boot: Int = 0,
        val deadline: Long = 0
    )

    private fun file(kind: PinKind) = AtomicFile(File(app.noBackupFilesDir, "access-" + kind.name))
    private fun boot() = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT)

    private fun key(kind: PinKind, create: Boolean): SecretKey {
        val alias = "TgPhotoLy.access.v1." + kind.name
        val store = KeyStore.getInstance(ANDROID_STORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(ALGORITHM, ANDROID_STORE).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setDigests(KeyProperties.DIGEST_SHA256).setKeySize(256).build())
            generateKey()
        }
    }

    private fun mac(key: SecretKey, domain: Byte, vararg pieces: ByteArray): ByteArray =
        Mac.getInstance(ALGORITHM).run {
            init(key)
            update(domain)
            pieces.forEach { update(it) }
            doFinal()
        }

    private fun read(kind: PinKind, key: SecretKey): State {
        val bytes = ByteArray(PAYLOAD + HASH)
        file(kind).openRead().use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            check(input.read() == -1)
        }
        val payload = bytes.copyOf(PAYLOAD)
        check(MessageDigest.isEqual(mac(key, 2, payload), bytes.copyOfRange(PAYLOAD, bytes.size)))
        return ByteBuffer.wrap(payload).run {
            check(int == FORMAT)
            State(ByteArray(SALT).also { get(it) }, ByteArray(HASH).also { get(it) }, int, int, long)
        }
    }

    private fun write(kind: PinKind, key: SecretKey, state: State) {
        val payload = ByteBuffer.allocate(PAYLOAD).putInt(FORMAT).put(state.salt).put(state.verifier)
            .putInt(state.attempts).putInt(state.boot).putLong(state.deadline).array()
        val tag = mac(key, 2, payload)
        val target = file(kind)
        val output = target.startWrite()
        try {
            output.write(payload)
            output.write(tag)
            output.fd.sync()
            target.finishWrite(output)
        } catch (e: Exception) {
            target.failWrite(output)
            throw e
        }
        // AtomicFile.finishWrite can return normally after a failed rename.
        val saved = read(kind, key)
        check(saved.verifier.contentEquals(state.verifier) && saved.attempts == state.attempts &&
            saved.deadline == state.deadline && saved.boot == state.boot)
    }

    private fun delay(attempts: Int): Long = if (attempts < TRIES) 0L
        else (30_000L shl (attempts - TRIES).coerceAtMost(5)).coerceAtMost(900_000L)

    private fun valid(kind: PinKind, digits: ByteArray): Boolean =
        digits.size == kind.digits && digits.all { it.toInt() in 0..9 }

    // A reboot starts the outstanding cooldown again. Wall-clock changes cannot shorten it.
    fun checkPin(kind: PinKind, digits: ByteArray? = null): Result = safely {
        check(enabled(kind))
        val key = key(kind, create = false)
        val state = read(kind, key)
        val now = SystemClock.elapsedRealtime()
        val boot = boot()
        val left = when {
            state.deadline == 0L -> 0L
            boot == state.boot -> state.deadline - now
            else -> delay(state.attempts).also {
                write(kind, key, State(state.salt, state.verifier, state.attempts, boot, now + it))
            }
        }
        if (left > 0) return@safely Result.Wait(left)
        if (digits == null) return@safely Result.Ready
        require(valid(kind, digits))
        if (MessageDigest.isEqual(state.verifier, mac(key, 1, state.salt, digits))) {
            if (state.attempts != 0) write(kind, key, State(state.salt, state.verifier))
            Result.Accepted(Proof(kind, state.verifier))
        } else {
            val failures = (state.attempts + 1).coerceAtMost(TRIES + 5)
            val wait = delay(failures)
            write(kind, key, State(state.salt, state.verifier, failures, boot, if (wait == 0L) 0 else now + wait))
            if (wait > 0) Result.Wait(wait) else Result.Incorrect(TRIES - failures)
        }
    }

    fun configure(kind: PinKind, proof: Proof?, replacement: ByteArray?): Result = safely {
        val exists = enabled(kind)
        check(exists == (proof != null) && proof?.fingerprint != true)
        val key = key(kind, create = !exists)
        if (proof != null) {
            val before = read(kind, key)
            check(kind == proof.kind && before.attempts == 0 &&
                MessageDigest.isEqual(proof.verifier, before.verifier))
        }
        if (replacement == null) {
            check(exists)
            val target = file(kind)
            target.delete()
            check(!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists())
            active = active - kind
        } else {
            require(valid(kind, replacement))
            val salt = ByteArray(SALT).also { SecureRandom().nextBytes(it) }
            write(kind, key, State(salt, mac(key, 1, salt, replacement)))
            active = active + kind
        }
        // 密码变了，旧的指纹凭证随之作废，需要时重新打开。
        PinFingerprint.clear(kind)
        Result.Changed
    }

    /** 系统已核对指纹。再确认凭证对应当前密码，才算解锁成功。 */
    fun checkFingerprint(kind: PinKind, authorized: Mac): Result = safely {
        check(enabled(kind) && PinFingerprint.enabled(kind))
        val verifier = read(kind, key(kind, create = false)).verifier
        check(PinFingerprint.matches(kind, verifier, authorized))
        Result.Accepted(Proof(kind, verifier, fingerprint = true))
    }

    /** 用刚通过的密码凭证登记指纹。 */
    fun enrollFingerprint(proof: Proof, authorized: Mac): Result = safely {
        check(!proof.fingerprint && enabled(proof.kind))
        val verifier = read(proof.kind, key(proof.kind, create = false)).verifier
        check(MessageDigest.isEqual(proof.verifier, verifier))
        PinFingerprint.save(proof.kind, verifier, authorized)
        Result.Accepted(proof)
    }

    private inline fun safely(block: () -> Result): Result = try {
        block()
    } catch (_: Exception) {
        // Never convert malformed data, a locked Keystore or a storage error into a successful unlock.
        init(app)
        Result.Unavailable
    }
}
