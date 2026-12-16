package com.rc1.cockpit

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class CameraStreamService(private val context: Context) {

    companion object {
        const val CAM_IP = "192.168.18.1"
        const val CAM_PORT = 7070
        const val HTTP_HOST = "127.0.0.1"
        const val HTTP_PORT = 8088

        private val CMD_START = byteArrayOf(0x20, 0x36, 0x01)
        private val CMD_STOP = byteArrayOf(0x20, 0x37)

        private const val SCRAMBLE_KEY = 0xEB
        private val SCRAMBLE_CYCLE = intArrayOf(
            241, 247, 259, 283, 331, 427, 619, 1003,
            303, 371, 507, 779, 1323, 943, 183, 238
        )
    }

    private class PendingFrame {
        val slices = HashMap<Int, ByteArray>()
        var endSlice: Int? = null
    }

    private class FrameReassembler(private val maxPending: Int = 4) {
        private val frames = HashMap<Int, PendingFrame>()
        private val order = ArrayDeque<Int>()

        @Synchronized
        fun reset() {
            frames.clear()
            order.clear()
        }

        @Synchronized
        fun feed(packet: ByteArray, length: Int): ByteArray? {
            if (length < 5) return null

            val frameId = packet[0].toInt() and 0xFF
            val endFlag = packet[1].toInt() and 0xFF
            val sliceIdx = (packet[2].toInt() and 0xFF) or ((packet[3].toInt() and 0xFF) shl 8)
            if (sliceIdx == 0) return null

            val chunk = packet.copyOfRange(4, length)
            var entry = frames[frameId]
            if (entry == null) {
                entry = PendingFrame()
                frames[frameId] = entry
                order.addLast(frameId)
                while (order.size > maxPending) {
                    val oldId = order.removeFirst()
                    frames.remove(oldId)
                }
            }

            entry.slices[sliceIdx] = chunk
            if (endFlag == 1) {
                entry.endSlice = sliceIdx
            }

            val endSlice = entry.endSlice ?: return null
            if (entry.slices.size != endSlice) return null

            val out = ByteArrayOutputStream(endSlice * 1468)
            for (idx in 1..endSlice) {
                val part = entry.slices[idx] ?: return null
                out.write(part)
            }

            while (order.isNotEmpty()) {
                val fid = order.removeFirst()
                frames.remove(fid)
                if (fid == frameId) break
            }

            val raw = out.toByteArray()
            if (raw.size < 4 || raw[0] != 0xFF.toByte() || raw[1] != 0xD8.toByte()) {
                return null
            }

            var eoi = -1
            for (i in raw.size - 2 downTo 2) {
                if (raw[i] == 0xFF.toByte() && raw[i + 1] == 0xD9.toByte()) {
                    eoi = i
                    break
                }
            }
            if (eoi == -1) return null

            val jpeg = raw.copyOfRange(0, eoi + 2)
            var s = 0
            while (true) {
                val off = s * 1468 + SCRAMBLE_CYCLE[s and 15]
                if (off >= jpeg.size - 2) break
                jpeg[off] = (jpeg[off].toInt() xor SCRAMBLE_KEY).toByte()
                s++
            }
            return jpeg
        }
    }

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    var activeWifiNetwork: Network? = null
        private set

    @Volatile
    var httpPort: Int = HTTP_PORT
        private set

    @Volatile
    private var localWifiIp: String = "0.0.0.0"

    @Volatile
    private var running = false

    @Volatile
    private var udpRunning = false

    @Volatile
    private var processWifiBindingEnabled = false

    @Volatile
    private var camEnabled = false

    @Volatile
    private var latestJpeg: ByteArray? = null

    @Volatile
    private var frameSeq = 0

    @Volatile
    private var lastFrameAtMs = 0L

    @Volatile
    private var lastPacketAtMs = 0L

    private val fpsTimes = ArrayDeque<Long>(30)
    private val frameLock = Object()
    private val reassembler = FrameReassembler()
    private val sendLock = Object()

    private var udpSocket: DatagramSocket? = null
    private var httpServerSocket: ServerSocket? = null
    private var udpThread: Thread? = null
    private var httpThread: Thread? = null
    private var clientPool: ExecutorService? = null
    private var networkCallbackRegistered = false

    private val cockpitHtmlBytes: ByteArray by lazy {
        context.assets.open("cockpit.html").use { it.readBytes() }
    }

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            bindToWifi(network, connectivityManager.getLinkProperties(network))
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            bindToWifi(network, linkProperties)
        }

        override fun onLost(network: Network) {
            if (activeWifiNetwork == network) {
                activeWifiNetwork = null
                localWifiIp = detectLocalIpFallback()
                try {
                    connectivityManager.bindProcessToNetwork(null)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun bindToWifi(network: Network, linkProps: LinkProperties?) {
        activeWifiNetwork = network
        if (processWifiBindingEnabled) {
            try {
                connectivityManager.bindProcessToNetwork(network)
            } catch (_: Throwable) {
            }
        }
        try {
            udpSocket?.let { network.bindSocket(it) }
        } catch (_: Throwable) {
        }
        val ip = linkProps?.linkAddresses
            ?.map { it.address }
            ?.filterIsInstance<Inet4Address>()
            ?.firstOrNull { !it.isLoopbackAddress }
            ?.hostAddress
        localWifiIp = if (!ip.isNullOrBlank()) ip else detectLocalIpFallback()
        if (camEnabled && running) {
            clientPool?.execute { sendWake() }
        }
    }

    fun setProcessWifiBindingEnabled(enabled: Boolean) {
        processWifiBindingEnabled = enabled
        try {
            if (enabled) {
                activeWifiNetwork?.let { connectivityManager.bindProcessToNetwork(it) }
            } else {
                connectivityManager.bindProcessToNetwork(null)
            }
        } catch (_: Throwable) {
        }
    }

    private fun detectLocalIpFallback(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "0.0.0.0"
            var fallback: String? = null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (host.startsWith("192.168.18.")) return host
                        if (fallback == null) fallback = host
                    }
                }
            }
            if (fallback != null) return fallback
        } catch (_: Throwable) {
        }
        return "0.0.0.0"
    }

    fun start() {
        if (running) return
        running = true
        localWifiIp = detectLocalIpFallback()

        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            connectivityManager.registerNetworkCallback(req, wifiCallback)
            networkCallbackRegistered = true
        } catch (_: Throwable) {
        }

        clientPool = Executors.newCachedThreadPool()

        val loopback = InetAddress.getByName(HTTP_HOST)
        val srv = try {
            ServerSocket(HTTP_PORT, 32, loopback).apply { reuseAddress = true }
        } catch (_: Throwable) {
            ServerSocket(0, 32, loopback).apply { reuseAddress = true }
        }
        httpPort = srv.localPort
        httpServerSocket = srv

        httpThread = Thread({ runHttpServer() }, "CockpitHTTP").apply {
            isDaemon = true
            start()
        }

        if (camEnabled) {
            startUdpLoop()
        }
    }

    private fun startUdpLoop() {
        if (!running || udpRunning) return
        udpRunning = true
        udpThread = Thread({ runUdpReceiver() }, "CameraUDP").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopUdpLoop() {
        udpRunning = false
        try {
            udpSocket?.close()
        } catch (_: Throwable) {
        }
        udpSocket = null
    }

    fun stop() {
        if (!running) return
        running = false
        sendStop()
        stopUdpLoop()

        synchronized(frameLock) {
            frameLock.notifyAll()
        }

        try {
            udpSocket?.close()
        } catch (_: Throwable) {
        }
        udpSocket = null

        try {
            httpServerSocket?.close()
        } catch (_: Throwable) {
        }
        httpServerSocket = null

        clientPool?.shutdownNow()
        clientPool = null

        if (networkCallbackRegistered) {
            try {
                connectivityManager.unregisterNetworkCallback(wifiCallback)
            } catch (_: Throwable) {
            }
            networkCallbackRegistered = false
        }
        try {
            connectivityManager.bindProcessToNetwork(null)
        } catch (_: Throwable) {
        }
    }

    fun sendWake(): Boolean {
        val sock = udpSocket ?: return false
        return synchronized(sendLock) {
            try {
                val target = InetAddress.getByName(CAM_IP)
                sock.send(DatagramPacket(CMD_START, CMD_START.size, target, CAM_PORT))
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun sendStop() {
        val sock = udpSocket ?: return
        synchronized(sendLock) {
            try {
                val target = InetAddress.getByName(CAM_IP)
                sock.send(DatagramPacket(CMD_STOP, CMD_STOP.size, target, CAM_PORT))
            } catch (_: Throwable) {
            }
        }
    }

    fun setCamEnabled(enabled: Boolean): Boolean {
        synchronized(frameLock) {
            camEnabled = enabled
            if (!enabled) {
                latestJpeg = null
                fpsTimes.clear()
                reassembler.reset()
                frameLock.notifyAll()
            }
        }
        if (enabled) {
            lastPacketAtMs = 0L
            startUdpLoop()
            try {
                clientPool?.execute { sendWake() }
            } catch (_: Throwable) {
            }
        } else {
            try {
                clientPool?.execute {
                    sendStop()
                    stopUdpLoop()
                }
            } catch (_: Throwable) {
                stopUdpLoop()
            }
        }
        return enabled
    }

    private fun statusJson(): String {
        val now = System.currentTimeMillis()
        synchronized(frameLock) {
            val enabled = camEnabled
            val connected = enabled && frameSeq > 0 && (now - lastFrameAtMs) < 2500L
            var fps = 0.0
            if (connected && fpsTimes.size >= 2) {
                val spanMs = fpsTimes.last - fpsTimes.first
                if (spanMs > 0L) {
                    val raw = ((fpsTimes.size - 1) * 1000.0) / spanMs.toDouble()
                    fps = kotlin.math.round(raw * 10.0) / 10.0
                }
            }
            return """{"cam_enabled":$enabled,"connected":$connected,"fps":$fps,"frames":$frameSeq,"local_ip":"$localWifiIp"}"""
        }
    }

    private fun runUdpReceiver() {
        try {
            val sock = DatagramSocket()
            sock.receiveBufferSize = 1024 * 1024
            sock.soTimeout = 500
            activeWifiNetwork?.let {
                try {
                    it.bindSocket(sock)
                } catch (_: Throwable) {
                }
            }
            udpSocket = sock

            if (camEnabled) {
                sendWake()
            }

            val buf = ByteArray(4096)
            val pkt = DatagramPacket(buf, buf.size)
            var lastWakeMs = 0L

            while (running && udpRunning) {
                val now = System.currentTimeMillis()
                if (camEnabled && (now - lastPacketAtMs) > 2000L && (now - lastWakeMs) >= 2000L) {
                    sendWake()
                    lastWakeMs = now
                }

                try {
                    pkt.length = buf.size
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    if (!running || !udpRunning) break
                    continue
                }

                if (!camEnabled || pkt.address?.hostAddress != CAM_IP) {
                    continue
                }

                lastPacketAtMs = System.currentTimeMillis()
                val jpeg = reassembler.feed(pkt.data, pkt.length)
                if (jpeg != null) {
                    val ts = System.currentTimeMillis()
                    synchronized(frameLock) {
                        if (camEnabled) {
                            latestJpeg = jpeg
                            frameSeq++
                            lastFrameAtMs = ts
                            if (fpsTimes.size >= 30) {
                                fpsTimes.removeFirst()
                            }
                            fpsTimes.addLast(ts)
                            frameLock.notifyAll()
                        }
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            udpRunning = false
            try {
                udpSocket?.close()
            } catch (_: Throwable) {
            }
            udpSocket = null
        }
    }

    private fun runHttpServer() {
        val srv = httpServerSocket ?: return
        while (running) {
            try {
                val client = srv.accept()
                clientPool?.execute {
                    try {
                        handleHttpClient(client)
                    } catch (_: Throwable) {
                    }
                } ?: client.close()
            } catch (_: Throwable) {
                if (!running) break
            }
        }
    }

    private fun handleHttpClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 10000
            val input = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()

            while (running) {
                val reqLine = readHeaderLine(input) ?: break
                if (reqLine.isEmpty()) continue

                while (true) {
                    val hdr = readHeaderLine(input) ?: break
                    if (hdr.isEmpty()) break
                }

                val parts = reqLine.split(' ')
                if (parts.size < 2) break
                val rawTarget = parts[1]
                val qIdx = rawTarget.indexOf('?')
                val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
                val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

                when (path) {
                    "/" -> {
                        writeResponse(out, "200 OK", "text/html; charset=utf-8", cockpitHtmlBytes)
                    }
                    "/status" -> {
                        writeResponse(out, "200 OK", "application/json", statusJson().toByteArray(Charsets.UTF_8))
                    }
                    "/wake" -> {
                        val ok = sendWake()
                        writeResponse(out, "200 OK", "application/json", """{"ok":$ok}""".toByteArray(Charsets.UTF_8))
                    }
                    "/cam" -> {
                        val onParam = parseQueryParam(query, "on") ?: "1"
                        val enabled = setCamEnabled(onParam != "0")
                        writeResponse(
                            out,
                            "200 OK",
                            "application/json",
                            """{"cam_enabled":$enabled}""".toByteArray(Charsets.UTF_8)
                        )
                    }
                    "/frame.jpg" -> {
                        val jpeg = synchronized(frameLock) { latestJpeg }
                        if (jpeg == null) {
                            writeResponse(
                                out,
                                "503 Service Unavailable",
                                "text/plain",
                                "No frame available".toByteArray(Charsets.UTF_8)
                            )
                        } else {
                            writeResponse(out, "200 OK", "image/jpeg", jpeg)
                        }
                    }
                    "/stream" -> {
                        streamMjpeg(out)
                        return
                    }
                    else -> {
                        writeResponse(out, "404 Not Found", "text/plain", "Not Found".toByteArray(Charsets.UTF_8))
                    }
                }
            }
        }
    }

    private fun streamMjpeg(out: OutputStream) {
        val header = (
            "HTTP/1.1 200 OK\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        out.write(header)
        out.flush()

        var lastSeq = -1
        while (running && camEnabled) {
            var seqSnap: Int
            var jpegSnap: ByteArray?
            synchronized(frameLock) {
                if (frameSeq == lastSeq && camEnabled) {
                    try {
                        frameLock.wait(1000L)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
                seqSnap = frameSeq
                jpegSnap = latestJpeg
            }

            if (!camEnabled) break
            val jpeg = jpegSnap
            if (jpeg == null || seqSnap == lastSeq) continue
            lastSeq = seqSnap

            try {
                val partHeader = (
                    "--frame\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${jpeg.size}\r\n\r\n"
                    ).toByteArray(Charsets.US_ASCII)
                out.write(partHeader)
                out.write(jpeg)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun writeResponse(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val hdr = (
            "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: keep-alive\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)
        out.write(hdr)
        out.write(body)
        out.flush()
    }

    private fun readHeaderLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        var prevCr = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (prevCr && sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            prevCr = (b == '\r'.code)
            sb.append(b.toChar())
        }
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val k = URLDecoder.decode(if (eq >= 0) pair.substring(0, eq) else pair, "UTF-8")
            if (k == key) {
                return if (eq >= 0) URLDecoder.decode(pair.substring(eq + 1), "UTF-8") else ""
            }
        }
        return null
    }
}