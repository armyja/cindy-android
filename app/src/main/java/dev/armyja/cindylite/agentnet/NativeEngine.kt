package dev.armyja.cindylite.agentnet

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONObject
import java.io.IOException

/** One serialized handle owns the native protocol state, including secret key material. */
class NativeEngine(seed: String, context: String, deviceId: String) : AutoCloseable {
    companion object {
        val available by lazy {
            try {
                System.loadLibrary("lite_agentnet")
                true
            } catch (_: UnsatisfiedLinkError) { false }
        }
    }

    private var handle: Long
    init {
        if (!available) throw IOException(tr(R.string.lite_agent_native))
        val options = JSONObject().put("deviceId", deviceId).put("seed", seed)
            .put("context", context).put("udp", false).toString().toByteArray()
        handle = try { nativeCreate(options) } finally { options.fill(0) }
        if (handle == 0L) throw IOException(tr(R.string.lite_agent_init))
    }

    @Synchronized
    fun command(op: String, fields: JSONObject = JSONObject()): Any? {
        if (handle == 0L) throw IOException(tr(R.string.lite_agent_closed))
        val input = fields.put("op", op).toString().toByteArray()
        val bytes = nativeCommand(handle, input) ?: throw IOException(tr(R.string.lite_agent_no_reply))
        val reply = JSONObject(bytes.decodeToString())
        if (!reply.optBoolean("ok")) {
            val code = reply.optString("code").takeIf { it.matches(Regex("[A-Z0-9_]{1,80}")) } ?: "UNKNOWN"
            throw IOException(tr(R.string.lite_agent_protocol, code))
        }
        return reply.opt("value").takeUnless { it === JSONObject.NULL }
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) nativeDestroy(handle)
        handle = 0L
    }
    private external fun nativeCreate(options: ByteArray): Long
    private external fun nativeCommand(handle: Long, input: ByteArray): ByteArray?
    private external fun nativeDestroy(handle: Long)
}
