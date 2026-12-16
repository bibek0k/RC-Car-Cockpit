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
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

class BleCarController(
    private val context: Context,
    private val wifiNetworkProvider: () -> Network?,
    private val listener: Listener
) {

    interface Listener {
        fun onTransportChanged(connected: Boolean, mode: String, label: String)
        fun onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean)
        fun onWifiStatus(json: String)
        fun onToast(message: String)
    }

    companion object {
        const val TARGET_NAME = "RC-1-CAR"
        const val WIFI_CAR_BASE = "http://192.168.4.1"

        val SERVICE_UUID: UUID = UUID.fromString("4fafc201-1fb5-459e-8fcc-c5c9c331914b")
        val CMD_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a8")
        val TEL_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26a9")
        val CFG_CHAR_UUID: UUID = UUID.fromString("beb5483e-36e1-4688-b7f5-ea07361b26aa")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_TIMEOUT_MS = 8000L
        private const val MTU_FALLBACK_MS = 1200L
    }

    private enum class Transport { NONE, BLE, WIFI }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpExecutor = Executors.newSingleThreadExecutor()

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

    private fun notifyTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean) {
        try {
            listener.onTelemetry(leftPct, rightPct, smokeOn)
        } catch (_: Throwable) {
        }
    }

    private fun notifyWifiStatus(json: String) {
        try {
            listener.onWifiStatus(json)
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
                            g.requestMtu(256)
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

                try {
                    g.setCharacteristicNotification(tChar, true)
                    val cccd = tChar.getDescriptor(CCCD_UUID)
                    if (cccd != null) {
                        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            g.writeDescriptor(cccd, enable)
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = enable
                            @Suppress("DEPRECATION")
                            g.writeDescriptor(cccd)
                        }
                    }
                } catch (_: Throwable) {
                }

                transport = Transport.BLE
                notifyTransport(true, "ble", "BLE ON")
                notifyToast("Connected to RC-1-CAR over BLE")
                sendCommand(0, 0, 75, 0, 90, 90)
            } catch (_: Throwable) {
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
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
                handleTelemetryBytes(data)
            }
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            handleTelemetryBytes(value)
        }
    }

    private fun handleCharacteristicRead(characteristic: BluetoothGattCharacteristic, data: ByteArray) {
        if (characteristic.uuid == CFG_CHAR_UUID) {
            val text = String(data, Charsets.UTF_8)
            notifyWifiStatus(text)
        }
    }

    private fun handleTelemetryBytes(data: ByteArray) {
        if (data.size < 3) return
        val leftPct = data[0].toInt()
        val rightPct = data[1].toInt()
        val smokeOn = (data[2].toInt() and 0xFF) == 1
        notifyTelemetry(leftPct, rightPct, smokeOn)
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
                        "%s/cmd?x=%.2f&y=%.2f&spd=%d&smoke=%d&pan=%d&tilt=%d%s",
                        WIFI_CAR_BASE,
                        x / 100.0,
                        y / 100.0,
                        speedPct,
                        if (smoke) 1 else 0,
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
            notifyTelemetry(l, r, s)
        } catch (_: Throwable) {
        }
    }

    fun shutdown() {
        disconnect()
        try {
            httpExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
    }
}
