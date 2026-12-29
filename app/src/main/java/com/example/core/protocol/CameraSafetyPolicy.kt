package com.example.core.protocol

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Non-negotiable camera safety & anti-brick guardrails for chuangmi.camera.029b06 (MJSXJ18CM).
 * Enforced in `core.protocol` BEFORE any packet or RPC touches a socket.
 */
object MissAllowlist {
    val ALLOWED_OPCODES: Set<Int> = setOf(
        MissCommands.CMD_AUTH_REQ,          // 0x100 auth request
        MissCommands.CMD_VIDEO_START,       // 0x102 video start / quality switch
        MissCommands.CMD_VIDEO_STOP,        // 0x103 video stop
        MissCommands.CMD_AUDIO_START,       // 0x104 audio start (unmute)
        MissCommands.CMD_AUDIO_STOP,        // 0x105 audio stop (mute)
        MissCommands.CMD_SPEAKER_START,     // 0x106 speaker start (PTT)
        MissCommands.CMD_SPEAKER_STOP,      // 0x108 speaker stop (PTT release)
        MissCommands.CMD_AUDIO_FORMAT_REQ,  // 0x10B audio format query (NOT PTZ!)
        MissCommands.CMD_RDT_CLOSE,         // 0x110 RDT close
        MissCommands.CMD_MOTOR_REQ          // 0x112 relative motor/PTZ move
    )

    fun isAllowed(opcode: Int): Boolean = opcode in ALLOWED_OPCODES

    fun requireAllowed(opcode: Int) {
        if (opcode !in ALLOWED_OPCODES) {
            val hex = "0x${opcode.toString(16).uppercase()}"
            throw SecurityException(
                "MISS opcode $hex is blocked by camera safety allowlist."
            )
        }
    }
}

object MiioSafetyPolicy {
    val ALLOWED_METHODS: Set<String> = setOf(
        "miIO.info",
        "get_properties",
        "set_properties"
    )

    val ALLOWED_WRITABLE_SIIDS: Set<Int> = setOf(2, 3, 6, 8)
    const val READ_ONLY_SD_SIID = 4

    private val BLOCKED_METHOD_SUBSTRINGS = listOf(
        "set_motor",
        "motor",
        "ota",
        "firmware",
        "flash",
        "reboot",
        "reset",
        "factory",
        "format",
        "eject",
        "upgrade",
        "burn",
        "erase",
        "dd",
        "shell"
    )

    fun requireAllowedMethod(method: String) {
        val normalized = method.trim()
        val lower = normalized.lowercase()
        if (BLOCKED_METHOD_SUBSTRINGS.any { lower.contains(it) }) {
            throw SecurityException("miIO RPC '$normalized' is permanently blocked by MiCam safety policy.")
        }
        if (normalized !in ALLOWED_METHODS) {
            throw SecurityException("miIO RPC '$normalized' is not in the strict allowlist (miIO.info, get_properties, set_properties).")
        }
    }

    fun requireAllowedWrite(siid: Int, piid: Int) {
        if (siid == READ_ONLY_SD_SIID) {
            throw SecurityException("SIID 4 (microSD storage) is strictly read-only. Writes and actions are blocked.")
        }
        if (siid !in ALLOWED_WRITABLE_SIIDS) {
            throw SecurityException("miIO write to SIID $siid / PIID $piid is blocked (allowed SIIDs: 2, 3, 6, 8).")
        }
    }

    fun requireAllowedRead(siid: Int) {
        if (siid != READ_ONLY_SD_SIID && siid !in ALLOWED_WRITABLE_SIIDS) {
            throw SecurityException("miIO read from SIID $siid is blocked (allowed SIIDs: 2, 3, 4, 6, 8).")
        }
    }
}

/**
 * Verified relative PTZ operation mapping for MISS 0x112 (decimal 274) -> 0x113 (decimal 275):
 * 1 / 2 = horizontal pan moves, 3 / 4 = vertical tilt moves.
 */
object PtzCommandHelper {
    const val OP_PAN_LEFT = 1
    const val OP_PAN_RIGHT = 2
    const val OP_TILT_UP = 3
    const val OP_TILT_DOWN = 4
    const val MIN_COOLDOWN_MS = 350L

    fun mapDeltaToOperation(panDelta: Int, tiltDelta: Int): Int? = when {
        panDelta < 0 -> OP_PAN_LEFT
        panDelta > 0 -> OP_PAN_RIGHT
        tiltDelta > 0 -> OP_TILT_UP
        tiltDelta < 0 -> OP_TILT_DOWN
        else -> null
    }

    fun operationLabel(operation: Int): String = when (operation) {
        OP_PAN_LEFT -> "Pan Left"
        OP_PAN_RIGHT -> "Pan Right"
        OP_TILT_UP -> "Tilt Up"
        OP_TILT_DOWN -> "Tilt Down"
        else -> "Unknown($operation)"
    }

    fun buildPayloadJson(operation: Int): String = """{"operation":$operation}"""
}

/**
 * Per-camera rate limiter enforcing single in-flight PTZ move + minimum cooldown,
 * and minimum spacing between miIO writes.
 */
class CameraRateLimiter(
    private val ptzCooldownMs: Long = PtzCommandHelper.MIN_COOLDOWN_MS,
    private val miioWriteCooldownMs: Long = 300L,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val ptzInFlight = ConcurrentHashMap<String, AtomicBoolean>()
    private val lastPtzAtMs = ConcurrentHashMap<String, AtomicLong>()
    private val lastMiioWriteAtMs = ConcurrentHashMap<String, AtomicLong>()

    /**
     * Attempts to acquire the single in-flight PTZ slot for [cameraId].
     * Returns null if acquired, or a human-readable rejection reason if rate-limited.
     */
    fun tryAcquirePtz(cameraId: String): String? {
        val inFlight = ptzInFlight.getOrPut(cameraId) { AtomicBoolean(false) }
        if (!inFlight.compareAndSet(false, true)) {
            return "PTZ busy (move already in flight)"
        }
        val now = clockMs()
        val last = lastPtzAtMs.getOrPut(cameraId) { AtomicLong(0L) }.get()
        val elapsed = now - last
        if (last > 0L && elapsed < ptzCooldownMs) {
            inFlight.set(false)
            return "PTZ cooldown active (${ptzCooldownMs - elapsed}ms left)"
        }
        return null
    }

    fun releasePtz(cameraId: String) {
        lastPtzAtMs.getOrPut(cameraId) { AtomicLong(0L) }.set(clockMs())
        ptzInFlight[cameraId]?.set(false)
    }

    /**
     * Returns 0 if a miIO write is permitted immediately, or remaining ms to wait/reject.
     */
    fun tryAcquireMiioWrite(cameraId: String): Long {
        val now = clockMs()
        val ref = lastMiioWriteAtMs.getOrPut(cameraId) { AtomicLong(0L) }
        val last = ref.get()
        val elapsed = now - last
        if (last > 0L && elapsed < miioWriteCooldownMs) {
            return miioWriteCooldownMs - elapsed
        }
        ref.set(now)
        return 0L
    }
}

/**
 * Tracks rollback intent before temporary camera property writes (e.g., Siren volume SIID 8, PIID 1)
 * so the original value is guaranteed to be restored even if cancelled or backed out.
 */
data class RollbackIntent(
    val cameraId: String,
    val siid: Int,
    val piid: Int,
    val originalValue: String,
    val reason: String,
    val createdAtMs: Long = System.currentTimeMillis()
)

class TemporaryWriteRollbackGuard {
    private val pending = ConcurrentHashMap<String, RollbackIntent>()

    private fun key(cameraId: String, siid: Int, piid: Int): String = "$cameraId:$siid:$piid"

    fun recordBeforeWrite(cameraId: String, siid: Int, piid: Int, originalValue: String, reason: String) {
        MiioSafetyPolicy.requireAllowedWrite(siid, piid)
        pending.putIfAbsent(
            key(cameraId, siid, piid),
            RollbackIntent(cameraId, siid, piid, originalValue, reason)
        )
    }

    fun consume(cameraId: String, siid: Int, piid: Int): RollbackIntent? =
        pending.remove(key(cameraId, siid, piid))

    fun pendingForCamera(cameraId: String): List<RollbackIntent> =
        pending.values.filter { it.cameraId == cameraId }

    fun consumeAllForCamera(cameraId: String): List<RollbackIntent> {
        val items = pendingForCamera(cameraId)
        items.forEach { pending.remove(key(it.cameraId, it.siid, it.piid)) }
        return items
    }
}
