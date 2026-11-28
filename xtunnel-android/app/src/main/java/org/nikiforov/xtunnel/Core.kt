package org.nikiforov.xtunnel

// libxtunnel.so (xtunnel-android/core): xray in this process, one instance at a time. Each call blocks; call it off
// the main thread.
object Core {
    init {
        System.loadLibrary("xtunnel")
    }

    @JvmStatic private external fun start(config: ByteArray, fd: Int, dir: ByteArray): ByteArray
    @JvmStatic private external fun stop()
    @JvmStatic private external fun control(request: ByteArray): ByteArray

    // replaces the running instance by one of the configuration (xray's JSON) on the TUN descriptor fd:
    // null, or the error
    fun run(config: String, fd: Int, dir: String): String? =
        String(start(config.toByteArray(), fd, dir.toByteArray())).ifEmpty { null }

    // the running instance closed; the descriptor is not read any more afterwards
    fun halt() = stop()

    // one request of the control protocol (bo, bi, version, measure, fetch): the lines of the answer
    fun ask(request: String): List<String> =
        String(control(request.toByteArray())).split('\n').filter { it.isNotEmpty() }
}
