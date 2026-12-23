package org.openintercom.app.nativebridge

/**
 * JNI bridge to the Rust `open_intercom_core` library.
 */
object NativeIntercom {
    init {
        System.loadLibrary("open_intercom_core")
        initLogger()
    }

    external fun initLogger()
    external fun startEngine(callsign: String, pin: String): Boolean
    external fun stopEngine(nowMs: Long)
    external fun setMuted(muted: Boolean)
    external fun setVadEnabled(enabled: Boolean)
    external fun setWindPreset(preset: Int)
    external fun setLoopback(enabled: Boolean)
    external fun rebindTransport(): Boolean
    external fun addManualPeer(ip: String, port: Int): Boolean
    external fun tick(nowMs: Long)
    external fun pushMicPcm(pcm: ShortArray, nowMs: Long)
    external fun popPlaybackPcm(outPcm: ShortArray): Int
    external fun feedExternalPacket(packet: ByteArray, nowMs: Long)
    external fun drainOutboundBt(): ByteArray
    external fun getStatusJson(nowMs: Long): String
}
