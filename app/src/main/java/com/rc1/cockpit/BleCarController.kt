package com.rc1.cockpit

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Base64
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class BleCarController(
    private val context: Context,
    private val wifiNetworkProvider: () -> Network?,
    private val listener: Listener
) {

    interface Listener {
        fun onTransportChanged(connected: Boolean, mode: String, label: String)
        fun onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean, batPct: Int, batV: Float, camLedOn: Boolean? = null)
        fun onWifiStatus(json: String)
        fun onOledStatus(json: String)
        fun onOledUploadProgress(pct: Int, msg: String)
        fun onOledPreviewData(slotName: String, fps: Int, frameCount: Int, base64Frames: String)
        fun onToast(message: String)
    }

    companion object {
        const val TARGET_NAME = "RC-1-CAR"
        const val WIFI_CAR_BASE = "http://192.168.4.1"

        val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        val CMD_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
        val TEL_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a9")
        val CFG_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26aa")
        val OLED_CMD_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26ab")
        val OLED_DATA_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26ac")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_TIMEOUT_MS = 8000L
        private const val MTU_FALLBACK_MS = 1200L
    }

    private enum class Transport { NONE, BLE, WIFI }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpExecutor = Executors.newSingleThreadExecutor()
    private val uploadExecutor = Executors.newSingleThreadExecutor()

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager.adapter

    @Volatile
    private var transport = Transport.NONE

    @Volatile
    private var scanning = false

    private var leScanner: BluetoothLeScanner? = null
    private var gatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    private var telChar: BluetoothGattCharacteristic? = null
    private var cfgChar: BluetoothGattCharacteristic? = null
    private var oledCmdChar: BluetoothGattCharacteristic? = null
    private var oledDataChar: BluetoothGattCharacteristic? = null
    @Volatile private var pendingSecondCccd: BluetoothGattCharacteristic? = null
    @Volatile private var negotiatedMtu: Int = 23
    @Volatile private var oledWriteLatch: CountDownLatch? = null
    @Volatile private var oledWriteOk: Boolean = false

    private val prevLock = Any()
    private var prevActiveSlot: String = ""
    private var prevFps: Int = 8
    private var prevSamples: Int = 0
    private val prevParts = HashMap<String, ByteArray>()
    private val prevFrames = HashMap<Int, ByteArray>()
    @Volatile private var prevLatch: CountDownLatch? = null
    @Volatile private var prevSuccess: Boolean = false

    private val servicesDiscoveryStarted = AtomicBoolean(false)
    private val bleWriting = AtomicBoolean(false)
    private val packetLock = Any()
    private var pendingPacket: ByteArray? = null

    private val httpSending = AtomicBoolean(false)
    private var lastHttpTxMs = 0L

    @Volatile private var lastSpeedPct = 75
    @Volatile private var lastFlags = 0
    @Volatile private var lastPanDeg = 90
    @Volatile private var lastTiltDeg = 90

    private fun notifyTransport(connected: Boolean, mode: String, label: String) {
        try {
            listener.onTransportChanged(connected, mode, label)
        } catch (_: Throwable) {
        }
    }

    private fun notifyTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean, batPct: Int = 0, batV: Float = 0f, camLedOn: Boolean? = null) {
        try {
            listener.onTelemetry(leftPct, rightPct, smokeOn, batPct, batV, camLedOn)
        } catch (_: Throwable) {
        }
    }

    private fun notifyWifiStatus(json: String) {
        try {
            listener.onWifiStatus(json)
        } catch (_: Throwable) {
        }
    }

    private fun notifyOledStatus(json: String) {
        try {
            listener.onOledStatus(json)
        } catch (_: Throwable) {
        }
    }

    private fun notifyOledProgress(pct: Int, msg: String) {
        try {
            listener.onOledUploadProgress(pct, msg)
        } catch (_: Throwable) {
        }
    }

    private fun notifyOledPreviewData(slotName: String, fps: Int, frameCount: Int, base64Frames: String) {
        try {
            listener.onOledPreviewData(slotName, fps, frameCount, base64Frames)
        } catch (_: Throwable) {
        }
    }

    private fun notifyToast(msg: String) {
        try {
            listener.onToast(msg)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerDiscoverServices(g: BluetoothGatt) {
        if (!servicesDiscoveryStarted.compareAndSet(false, true)) return
        try {
            g.discoverServices()
        } catch (_: Throwable) {
            notifyToast("Bluetooth permission denied")
            disconnect()
        }
    }

    private val mtuFallbackRunnable = Runnable {
        val g = gatt ?: return@Runnable
        triggerDiscoverServices(g)
    }

    private val scanTimeoutRunnable = Runnable {
        try {
            if (scanning) {
                stopBleScan()
                probeWifiCar(fallbackFromBle = true)
            }
        } catch (_: Throwable) {
        }
    }

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            try {
                val dev = result.device ?: return
                val name = try {
                    dev.name ?: result.scanRecord?.deviceName
                } catch (_: Throwable) {
                    null
                }
                val hasSvc = result.scanRecord?.serviceUuids?.any { it.uuid == SERVICE_UUID } == true
                if (name == TARGET_NAME || hasSvc) {
                    stopBleScan()
                    connectToDevice(dev)
                }
            } catch (_: Throwable) {
            }
        }

        override fun onScanFailed(errorCode: Int) {
            try {
                stopBleScan()
                probeWifiCar(fallbackFromBle = true)
            } catch (_: Throwable) {
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            try {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    servicesDiscoveryStarted.set(false)
                    try {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                        val mtuOk = try {
                            g.requestMtu(512)
                        } catch (_: Throwable) {
                            false
                        }
                        if (mtuOk) {
                            mainHandler.removeCallbacks(mtuFallbackRunnable)
                            mainHandler.postDelayed(mtuFallbackRunnable, MTU_FALLBACK_MS)
                        } else {
                            triggerDiscoverServices(g)
                        }
                    } catch (_: Throwable) {
                        notifyToast("Bluetooth permission denied")
                        disconnect()
                    }
                } else {
                    mainHandler.removeCallbacks(mtuFallbackRunnable)
                    cmdChar = null
                    telChar = null
                    cfgChar = null
                    oledCmdChar = null
                    oledDataChar = null
                    pendingSecondCccd = null
                    negotiatedMtu = 23
                    oledWriteLatch?.countDown()
                    try {
                        g.close()
                    } catch (_: Throwable) {
                    }
                    if (gatt == g) gatt = null
                    transport = Transport.NONE
                    notifyTransport(false, "none", "CONNECT CAR")
                    notifyTelemetry(0, 0, false)
                    if (status != BluetoothGatt.GATT_SUCCESS && status != 0) {
                        notifyToast("BLE disconnected (status $status)")
                    } else {
                        notifyToast("BLE disconnected")
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                negotiatedMtu = mtu
            }
            mainHandler.removeCallbacks(mtuFallbackRunnable)
            triggerDiscoverServices(g)
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            try {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    notifyToast("BLE service discovery failed")
                    disconnect()
                    return
                }
                val svc = g.getService(SERVICE_UUID)
                if (svc == null) {
                    notifyToast("RC-1-CAR service not found")
                    disconnect()
                    return
                }
                val cChar = svc.getCharacteristic(CMD_CHAR_UUID)
                val tChar = svc.getCharacteristic(TEL_CHAR_UUID)
                if (cChar == null || tChar == null) {
                    notifyToast("RC-1-CAR characteristics missing")
                    disconnect()
                    return
                }
                cmdChar = cChar
                telChar = tChar
                cfgChar = svc.getCharacteristic(CFG_CHAR_UUID)
                oledCmdChar = svc.getCharacteristic(OLED_CMD_CHAR_UUID)
                oledDataChar = svc.getCharacteristic(OLED_DATA_CHAR_UUID)
                pendingSecondCccd = oledCmdChar

                enableNotifications(g, tChar)

                transport = Transport.BLE
                notifyTransport(true, "ble", "BLE ON")
                notifyToast("Connected to RC-1-CAR over BLE")
                sendCommand(0, 0, 75, 0, 90, 90)
            } catch (_: Throwable) {
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            val next = pendingSecondCccd
            if (next != null && descriptor.characteristic.uuid == TEL_CHAR_UUID) {
                pendingSecondCccd = null
                enableNotifications(g, next)
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (characteristic.uuid == OLED_CMD_CHAR_UUID || characteristic.uuid == OLED_DATA_CHAR_UUID) {
                oledWriteOk = (status == BluetoothGatt.GATT_SUCCESS)
                oledWriteLatch?.countDown()
                return
            }
            if (characteristic.uuid == CFG_CHAR_UUID) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    notifyToast("Home Wi-Fi saved via BLE — ESP32 connecting...")
                    mainHandler.postDelayed({ readWifiStatus() }, 3500L)
                } else {
                    notifyToast("BLE Wi-Fi save failed (code $status)")
                }
                return
            }
            if (characteristic.uuid != CMD_CHAR_UUID) return
            bleWriting.set(false)
            val next = synchronized(packetLock) {
                val p = pendingPacket
                pendingPacket = null
                p
            }
            if (next != null) {
                writeBleBytes(next)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && status == BluetoothGatt.GATT_SUCCESS) {
                @Suppress("DEPRECATION")
                val data = characteristic.value ?: return
                handleCharacteristicRead(characteristic, data)
            }
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                handleCharacteristicRead(characteristic, value)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val data = characteristic.value ?: return
                handleCharacteristicNotify(characteristic, data)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleCharacteristicNotify(characteristic, value)
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        try {
            g.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(CCCD_UUID) ?: return
            val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, enable)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = enable
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleCharacteristicNotify(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        if (characteristic.uuid == OLED_CMD_CHAR_UUID) {
            val text = String(data, Charsets.UTF_8)
            if (text.contains("\"prev_")) {
                handleBlePreviewPacket(text)
            } else {
                notifyOledStatus(text)
            }
        } else if (characteristic.uuid == TEL_CHAR_UUID) {
            handleTelemetryBytes(data)
        }
    }

    private fun handleBlePreviewPacket(jsonText: String) {
        try {
            val obj = JSONObject(jsonText)
            val op = obj.optString("op", "")
            val slot = obj.optString("slot", "")
            synchronized<Unit>(prevLock) {
                if (prevActiveSlot.isNotEmpty() && (slot.isEmpty() || slot == prevActiveSlot)) {
                    when (op) {
                        "prev_begin" -> {
                            prevFps = obj.optInt("fps", 8).coerceIn(1, 15)
                            prevSamples = obj.optInt("samples", 0)
                            prevParts.clear()
                            prevFrames.clear()
                        }
                        "prev_chunk" -> {
                            val idx = obj.optInt("i", -1)
                            val sub = obj.optInt("sub", 0)
                            val n = obj.optInt("n", 1)
                            val b64 = obj.optString("b64", "")
                            if (idx >= 0 && b64.isNotEmpty()) {
                                val raw = Base64.decode(b64, Base64.DEFAULT)
                                if (n <= 1) {
                                    prevFrames[idx] = raw
                                } else {
                                    prevParts["$idx:$sub"] = raw
                                    var allOk = true
                                    for (s in 0 until n) {
                                        if (!prevParts.containsKey("$idx:$s")) {
                                            allOk = false
                                            break
                                        }
                                    }
                                    if (allOk) {
                                        val out = ByteArrayOutputStream(1024)
                                        for (s in 0 until n) {
                                            val part = prevParts["$idx:$s"]
                                            if (part != null) out.write(part, 0, part.size)
                                        }
                                        prevFrames[idx] = out.toByteArray()
                                    }
                                }
                            }
                        }
                        "prev_end" -> {
                            prevSuccess = true
                            prevLatch?.countDown()
                        }
                        "prev_err" -> {
                            prevSuccess = false
                            prevLatch?.countDown()
                        }
                        else -> {}
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun handleCharacteristicRead(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        if (characteristic.uuid == CFG_CHAR_UUID) {
            val text = String(data, Charsets.UTF_8)
            notifyWifiStatus(text)
        } else if (characteristic.uuid == OLED_CMD_CHAR_UUID) {
            val text = String(data, Charsets.UTF_8)
            notifyOledStatus(text)
        }
    }

    private fun handleTelemetryBytes(data: ByteArray) {
        if (data.size < 3) return
        val leftPct = data[0].toInt()
        val rightPct = data[1].toInt()
        val smokeOn = (data[2].toInt() and 0xFF) == 1
        var batPct = 0
        var batV = 0f
        if (data.size >= 6) {
            batPct = data[3].toInt() and 0xFF
            val batMv = (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8)
            batV = batMv / 1000.0f
        }
        val camLedOn: Boolean? = if (data.size >= 7) ((data[6].toInt() and 0x01) != 0) else null
        notifyTelemetry(leftPct, rightPct, smokeOn, batPct, batV, camLedOn)
    }

    @SuppressLint("MissingPermission")
    fun connect() {
        if (transport != Transport.NONE) {
            disconnect()
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            notifyToast("Bluetooth off — checking Wi-Fi 192.168.4.1...")
            probeWifiCar(fallbackFromBle = false)
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            probeWifiCar(fallbackFromBle = false)
            return
        }

        stopBleScan()
        leScanner = scanner
        scanning = true
        notifyTransport(false, "scan", "SCANNING...")

        val filters = listOf(
            ScanFilter.Builder().setDeviceName(TARGET_NAME).build(),
            ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build()
        )
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        try {
            scanner.startScan(filters, settings, scanCallback)
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
        } catch (_: Throwable) {
            scanning = false
            notifyTransport(false, "none", "CONNECT CAR")
            notifyToast("Grant Bluetooth permissions to scan for RC-1-CAR")
            probeWifiCar(fallbackFromBle = false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        if (!scanning) return
        scanning = false
        try {
            leScanner?.stopScan(scanCallback)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        notifyTransport(false, "scan", "LINKING...")
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: Throwable) {
            notifyTransport(false, "none", "CONNECT CAR")
            notifyToast("Bluetooth connect permission missing")
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopBleScan()
        mainHandler.removeCallbacks(mtuFallbackRunnable)
        bleWriting.set(false)
        synchronized(packetLock) { pendingPacket = null }

        val g = gatt
        gatt = null
        cmdChar = null
        telChar = null
        cfgChar = null
        oledCmdChar = null
        oledDataChar = null
        pendingSecondCccd = null
        negotiatedMtu = 23
        oledWriteLatch?.countDown()
        if (g != null) {
            try {
                g.disconnect()
                g.close()
            } catch (_: Throwable) {
            }
        }
        transport = Transport.NONE
        notifyTransport(false, "none", "CONNECT CAR")
        notifyTelemetry(0, 0, false)
    }

    fun probeWifiCar(fallbackFromBle: Boolean = false) {
        httpExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$WIFI_CAR_BASE/status")
                conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 900
                conn.readTimeout = 900
                conn.requestMethod = "GET"
                val code = conn.responseCode
                val body = if (code == 200) {
                    BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                } else {
                    ""
                }
                if (code == 200 && body.contains("\"l\"")) {
                    transport = Transport.WIFI
                    notifyTransport(true, "wifi", "WI-FI CAR")
                    notifyToast(
                        if (fallbackFromBle) "BLE unavailable — switched to Wi-Fi Car (192.168.4.1)"
                        else "Connected to RC-Car-ESP32 Wi-Fi (192.168.4.1)"
                    )
                    parseWifiJsonTelemetry(body)
                } else {
                    if (transport == Transport.WIFI) transport = Transport.NONE
                    notifyTransport(false, "none", "CONNECT CAR")
                    notifyToast("No RC-1-CAR BLE or 192.168.4.1 car found")
                }
            } catch (_: Throwable) {
                if (transport == Transport.WIFI) transport = Transport.NONE
                notifyTransport(false, "none", "CONNECT CAR")
                notifyToast(
                    if (fallbackFromBle) "RC-1-CAR BLE not found (power on car or connect Wi-Fi)"
                    else "RC-Car-ESP32 Wi-Fi (192.168.4.1) unreachable"
                )
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stopDriveOnly() {
        val t = transport
        if (t == Transport.NONE) return
        sendCommand(0, 0, lastSpeedPct, lastFlags and 0x01, lastPanDeg, lastTiltDeg)
    }

    fun sendCommand(x: Int, y: Int, speedPct: Int, flags: Int, panDeg: Int, tiltDeg: Int) {
        val xClamped = x.coerceIn(-100, 100)
        val yClamped = y.coerceIn(-100, 100)
        val spdClamped = speedPct.coerceIn(30, 100)
        val flgClamped = flags and 0xFF
        val panClamped = panDeg.coerceIn(15, 165)
        val tiltClamped = tiltDeg.coerceIn(15, 165)

        lastSpeedPct = spdClamped
        lastFlags = flgClamped
        lastPanDeg = panClamped
        lastTiltDeg = tiltClamped

        when (transport) {
            Transport.BLE -> {
                val packet = byteArrayOf(
                    xClamped.toByte(),
                    yClamped.toByte(),
                    spdClamped.toByte(),
                    flgClamped.toByte(),
                    panClamped.toByte(),
                    tiltClamped.toByte()
                )
                if (bleWriting.get()) {
                    synchronized(packetLock) {
                        pendingPacket = packet
                    }
                    return
                }
                writeBleBytes(packet)
            }
            Transport.WIFI -> {
                sendWifiCommand(xClamped, yClamped, spdClamped, flgClamped, panClamped, tiltClamped)
            }
            Transport.NONE -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeBleBytes(packet: ByteArray) {
        val g = gatt ?: return
        val ch = cmdChar ?: return
        bleWriting.set(true)
        try {
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, packet, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == 0
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                ch.value = packet
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
            if (!started) {
                bleWriting.set(false)
            }
        } catch (_: Throwable) {
            bleWriting.set(false)
        }
    }

    private fun sendWifiCommand(x: Int, y: Int, speedPct: Int, flags: Int, panDeg: Int, tiltDeg: Int) {
        val stopAll = (flags and 0x02) != 0
        val smoke = (flags and 0x01) != 0
        val center = (flags and 0x04) != 0
        val lights = (flags shr 3) and 0x03
        val camLed = (flags and 0x20) != 0
        val now = System.currentTimeMillis()
        if (!stopAll && !center && (httpSending.get() || now - lastHttpTxMs < 42L)) {
            return
        }
        httpSending.set(true)
        lastHttpTxMs = now
        httpExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val urlStr = if (stopAll) {
                    "$WIFI_CAR_BASE/stop"
                } else {
                    String.format(
                        Locale.US,
                        "%s/cmd?x=%.2f&y=%.2f&spd=%d&smoke=%d&lights=%d&cam_led=%d&flags=%d&pan=%d&tilt=%d%s",
                        WIFI_CAR_BASE,
                        x / 100.0,
                        y / 100.0,
                        speedPct,
                        if (smoke) 1 else 0,
                        lights,
                        if (camLed) 1 else 0,
                        flags,
                        panDeg,
                        tiltDeg,
                        if (center) "&center=1" else ""
                    )
                }
                val url = URL(urlStr)
                conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 600
                conn.readTimeout = 600
                conn.requestMethod = "GET"
                if (conn.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    parseWifiJsonTelemetry(body)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
                httpSending.set(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun sendWifiConfig(ssid: String, pass: String, carId: String, pin: String) {
        val payloadJson = JSONObject().apply {
            put("ssid", ssid)
            put("pass", pass)
            put("carId", carId.ifBlank { "rc1-car" })
            put("pin", pin.ifBlank { "1234" })
        }.toString()

        val g = gatt
        val ch = cfgChar
        if (transport == Transport.BLE && g != null && ch != null) {
            try {
                val bytes = payloadJson.toByteArray(Charsets.UTF_8)
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    ch.value = bytes
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(ch)
                }
                if (ok) {
                    notifyToast("Sending Home Wi-Fi to ESP32 via BLE...")
                    return
                }
            } catch (_: Throwable) {
            }
        }

        httpExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$WIFI_CAR_BASE/wifi-config")
                conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.outputStream.use { it.write(payloadJson.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code == 200) {
                    notifyToast("Home Wi-Fi saved via 192.168.4.1 — ESP32 connecting...")
                    mainHandler.postDelayed({ readWifiStatus() }, 3500L)
                } else {
                    notifyToast("ESP32 Wi-Fi config failed (HTTP $code)")
                }
            } catch (_: Throwable) {
                notifyToast("Connect RC-1-CAR BLE or RC-Car-ESP32 Wi-Fi first")
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun readWifiStatus() {
        val g = gatt
        val ch = cfgChar
        if (transport == Transport.BLE && g != null && ch != null) {
            try {
                if (g.readCharacteristic(ch)) return
            } catch (_: Throwable) {
            }
        }
        httpExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val url = URL("$WIFI_CAR_BASE/wifi-status")
                conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 1000
                conn.readTimeout = 1000
                conn.requestMethod = "GET"
                if (conn.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    notifyWifiStatus(body)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun parseWifiJsonTelemetry(json: String) {
        try {
            val obj = JSONObject(json)
            val l = obj.optInt("l", 0).coerceIn(-100, 100)
            val r = obj.optInt("r", 0).coerceIn(-100, 100)
            val s = obj.optInt("smoke", 0) == 1 || obj.optBoolean("smoke", false)
            val bp = obj.optInt("bat_pct", 0).coerceIn(0, 100)
            val bv = obj.optDouble("bat_v", 0.0).toFloat()
            val camLedOn: Boolean? = if (obj.has("cam_led")) {
                (obj.optInt("cam_led", 0) == 1 || obj.optBoolean("cam_led", false))
            } else null
            notifyTelemetry(l, r, s, bp, bv, camLedOn)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeBleCharacteristicSync(ch: BluetoothGattCharacteristic, data: ByteArray, timeoutMs: Long = 2000L): Boolean {
        val g = gatt ?: return false
        val latch = CountDownLatch(1)
        oledWriteOk = false
        oledWriteLatch = latch
        val started = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == 0
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                ch.value = data
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        } catch (_: Throwable) {
            false
        }
        if (!started) {
            oledWriteLatch = null
            return false
        }
        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS) && oledWriteOk
        } catch (_: Throwable) {
            false
        } finally {
            oledWriteLatch = null
        }
    }

    private fun postHttpJson(path: String, jsonBody: String, timeoutMs: Int = 2500): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$WIFI_CAR_BASE$path")
            conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode == 200) {
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun getHttpString(path: String, timeoutMs: Int = 2000): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$WIFI_CAR_BASE$path")
            conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            if (conn.responseCode == 200) {
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    @SuppressLint("MissingPermission")
    fun sendOledCommand(jsonStr: String) {
        uploadExecutor.execute {
            if (transport == Transport.BLE && gatt != null && oledCmdChar != null) {
                val ok = writeBleCharacteristicSync(oledCmdChar!!, jsonStr.toByteArray(Charsets.UTF_8))
                if (ok) {
                    try {
                        mainHandler.postDelayed({
                            try {
                                val g = gatt
                                val c = oledCmdChar
                                if (transport == Transport.BLE && g != null && c != null) g.readCharacteristic(c)
                            } catch (_: Throwable) {}
                        }, 120L)
                    } catch (_: Throwable) {}
                } else {
                    notifyToast("BLE OLED command failed")
                }
                return@execute
            }
            val resp = postHttpJson("/oled/cmd", jsonStr)
            if (resp != null) {
                notifyOledStatus(resp)
            } else {
                notifyToast("Connect RC-1-CAR BLE or RC-Car-ESP32 Wi-Fi first")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun listOledAnims() {
        uploadExecutor.execute {
            if (transport == Transport.BLE && gatt != null && oledCmdChar != null) {
                writeBleCharacteristicSync(oledCmdChar!!, "{\"op\":\"list\"}".toByteArray(Charsets.UTF_8))
                try {
                    mainHandler.postDelayed({
                        try {
                            val g = gatt
                            val c = oledCmdChar
                            if (transport == Transport.BLE && g != null && c != null) g.readCharacteristic(c)
                        } catch (_: Throwable) {}
                    }, 150L)
                } catch (_: Throwable) {}
                return@execute
            }
            val resp = getHttpString("/oled/list")
            if (resp != null) {
                notifyOledStatus(resp)
            }
        }
    }

    fun uploadOledAnimation(slotName: String, fps: Int, base64Frames: String) {
        uploadExecutor.execute {
            val raw = try {
                Base64.decode(base64Frames, Base64.DEFAULT)
            } catch (_: Throwable) {
                notifyOledProgress(-1, "Invalid frame data")
                return@execute
            }
            if (raw.isEmpty() || raw.size % 1024 != 0) {
                notifyOledProgress(-1, "Bad bitmap frame size")
                return@execute
            }
            val frames = raw.size / 1024
            val cleanFps = fps.coerceIn(1, 15)
            val cleanSlot = slotName.replace(Regex("[^A-Za-z0-9_-]"), "").take(15).ifBlank { "anim1" }
            notifyOledProgress(1, "Preparing $frames frames...")

            if (transport == Transport.BLE && gatt != null && oledCmdChar != null && oledDataChar != null) {
                val cmdCh = oledCmdChar!!
                val dataCh = oledDataChar!!
                val beginJson = JSONObject().apply {
                    put("op", "begin")
                    put("slot", cleanSlot)
                    put("fps", cleanFps)
                    put("frames", frames)
                }.toString()
                if (!writeBleCharacteristicSync(cmdCh, beginJson.toByteArray(Charsets.UTF_8), 3000L)) {
                    notifyOledProgress(-1, "BLE begin failed")
                    return@execute
                }
                Thread.sleep(50L)
                val maxChunk = (negotiatedMtu - 7).coerceIn(20, 480)
                var offset = 0
                while (offset < raw.size) {
                    val take = minOf(maxChunk, raw.size - offset)
                    val pkt = ByteArray(4 + take)
                    pkt[0] = (offset and 0xFF).toByte()
                    pkt[1] = ((offset ushr 8) and 0xFF).toByte()
                    pkt[2] = ((offset ushr 16) and 0xFF).toByte()
                    pkt[3] = ((offset ushr 24) and 0xFF).toByte()
                    System.arraycopy(raw, offset, pkt, 4, take)
                    if (!writeBleCharacteristicSync(dataCh, pkt, 2500L)) {
                        writeBleCharacteristicSync(cmdCh, "{\"op\":\"abort\"}".toByteArray(Charsets.UTF_8), 1000L)
                        notifyOledProgress(-1, "BLE chunk drop at $offset")
                        return@execute
                    }
                    offset += take
                    val pct = ((offset * 95L) / raw.size).toInt().coerceIn(2, 95)
                    notifyOledProgress(pct, "Uploading ${(offset + 1023) / 1024}/$frames frames...")
                }
                if (!writeBleCharacteristicSync(cmdCh, "{\"op\":\"commit\"}".toByteArray(Charsets.UTF_8), 3500L)) {
                    notifyOledProgress(-1, "BLE commit failed")
                    return@execute
                }
                notifyOledProgress(100, "Saved & playing '$cleanSlot'")
                mainHandler.postDelayed({ listOledAnims() }, 250L)
                return@execute
            }

            // Wi-Fi Direct HTTP fallback (192.168.4.1)
            val beginJson = JSONObject().apply {
                put("op", "begin")
                put("slot", cleanSlot)
                put("fps", cleanFps)
                put("frames", frames)
            }.toString()
            val beginResp = postHttpJson("/oled/upload", beginJson, 3000)
            if (beginResp == null || !beginResp.contains("\"ok\":true")) {
                notifyOledProgress(-1, "Wi-Fi car unreachable")
                return@execute
            }
            var offset = 0
            while (offset < raw.size) {
                val take = minOf(1024, raw.size - offset)
                val b64Chunk = Base64.encodeToString(raw, offset, take, Base64.NO_WRAP)
                val chunkJson = JSONObject().apply {
                    put("op", "chunk")
                    put("offset", offset)
                    put("b64", b64Chunk)
                }.toString()
                val cr = postHttpJson("/oled/upload", chunkJson, 2500)
                if (cr == null || !cr.contains("\"ok\":true")) {
                    postHttpJson("/oled/upload", "{\"op\":\"abort\"}", 1000)
                    notifyOledProgress(-1, "Wi-Fi chunk failed")
                    return@execute
                }
                offset += take
                val pct = ((offset * 95L) / raw.size).toInt().coerceIn(2, 95)
                notifyOledProgress(pct, "Uploading ${(offset + 1023) / 1024}/$frames frames...")
            }
            val commitResp = postHttpJson("/oled/upload", "{\"op\":\"commit\"}", 4000)
            if (commitResp != null && commitResp.contains("\"ok\":true")) {
                notifyOledStatus(commitResp)
                notifyOledProgress(100, "Saved & playing '$cleanSlot'")
            } else {
                notifyOledProgress(-1, "Wi-Fi commit failed")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun fetchOledPreview(slotName: String) {
        val cleanSlot = slotName.replace(Regex("[^A-Za-z0-9_-]"), "").take(15)
        if (cleanSlot.isBlank()) return
        uploadExecutor.execute {
            if (transport == Transport.BLE && gatt != null && oledCmdChar != null) {
                fetchOledPreviewBle(cleanSlot)
            } else {
                fetchOledPreviewHttp(cleanSlot)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun fetchOledPreviewBle(cleanSlot: String) {
        val cmdCh = oledCmdChar ?: return
        val latch = CountDownLatch(1)
        synchronized<Unit>(prevLock) {
            prevActiveSlot = cleanSlot
            prevFps = 8
            prevSamples = 0
            prevParts.clear()
            prevFrames.clear()
            prevSuccess = false
            prevLatch = latch
        }
        val req = JSONObject().apply {
            put("op", "get_preview")
            put("slot", cleanSlot)
        }.toString()
        if (!writeBleCharacteristicSync(cmdCh, req.toByteArray(Charsets.UTF_8), 2500L)) {
            synchronized<Unit>(prevLock) {
                prevActiveSlot = ""
                prevLatch = null
            }
            return
        }
        try {
            latch.await(9000L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        var outB64 = ""
        var outFps = 8
        var outCount = 0
        synchronized<Unit>(prevLock) {
            prevLatch = null
            prevActiveSlot = ""
            if (prevSuccess && prevSamples > 0 && prevFrames.size >= prevSamples) {
                val bos = ByteArrayOutputStream(prevSamples * 1024)
                var valid = true
                for (i in 0 until prevSamples) {
                    val fr = prevFrames[i]
                    if (fr == null || fr.size != 1024) {
                        valid = false
                        break
                    }
                    bos.write(fr, 0, fr.size)
                }
                if (valid) {
                    outFps = prevFps
                    outCount = prevSamples
                    outB64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                }
            }
        }
        if (outCount > 0 && outB64.isNotEmpty()) {
            notifyOledPreviewData(cleanSlot, outFps, outCount, outB64)
        }
    }

    private fun fetchOledPreviewHttp(cleanSlot: String) {
        var conn: HttpURLConnection? = null
        try {
            val url = URL("$WIFI_CAR_BASE/oled/file?slot=${URLEncoder.encode(cleanSlot, "UTF-8")}")
            conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn.connectTimeout = 2000
            conn.readTimeout = 5000
            conn.requestMethod = "GET"
            if (conn.responseCode != 200) return
            val rawAll = conn.inputStream.use { inp ->
                val bos = ByteArrayOutputStream()
                val buf = ByteArray(2048)
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    bos.write(buf, 0, n)
                }
                bos.toByteArray()
            }
            if (rawAll.size < 23 + 1024) return
            if (rawAll[0] != 0x52.toByte() || rawAll[1] != 0x43.toByte() ||
                rawAll[2] != 0x41.toByte() || rawAll[3] != 0x4E.toByte()
            ) return
            val fps = (rawAll[4].toInt() and 0xFF).coerceIn(1, 15)
            val totalFrames = (rawAll[5].toInt() and 0xFF) or ((rawAll[6].toInt() and 0xFF) shl 8)
            if (totalFrames <= 0 || rawAll.size < 23 + totalFrames * 1024) return

            val samples = minOf(totalFrames, 16)
            val bos = ByteArrayOutputStream(samples * 1024)
            for (i in 0 until samples) {
                val srcIdx = if (samples <= 1) 0 else (i * totalFrames) / samples
                bos.write(rawAll, 23 + srcIdx * 1024, 1024)
            }
            val b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
            notifyOledPreviewData(cleanSlot, fps, samples, b64)
        } catch (_: Throwable) {
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    fun shutdown() {
        disconnect()
        try {
            httpExecutor.shutdownNow()
            uploadExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
    }
}
