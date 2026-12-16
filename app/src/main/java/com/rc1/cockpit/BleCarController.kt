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

/**
 * Native Android BLE scanner + GATT client for "RC-1-CAR" using the exact 6-byte
 * command packet [int8 x, int8 y, uint8 speedPct, uint8 flags, uint8 panDeg, uint8 tiltDeg],
 * with automatic HTTP fallback to http://192.168.4.1/cmd when connected to RC-Car-ESP32 Wi-Fi.
 */
class BleCarController(
    private val context: Context,
    private val wifiNetworkProvider: () -> Network?,
    private val listener: Listener
) {

    interface Listener {
        fun onTransportChanged(connected: Boolean, mode: String, label: String)
        fun onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean)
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

    private fun notifyToast(msg: String) {
        try {
            listener.onToast(msg)
        } catch (_: Throwable) {
        }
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
                    try {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                        g.discoverServices()
                    } catch (_: Throwable) {
                        notifyToast("Bluetooth permission denied")
                        disconnect()
                    }
                } else {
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

    private fun handleTelemetryBytes(data: ByteArray) {
        if (data.size < 3) return
        val leftPct = data[0].toInt()
        val rightPct = data[1].toInt()
        val smokeOn = (data[2].toInt() and 0xFF) == 1
        listener.onTelemetry(leftPct, rightPct, smokeOn)
    }

    @SuppressLint("MissingPermission")
    fun connect() {
        if (transport != Transport.NONE) {
            disconnect()
            return
        }

        val adapter = bluetoothAdapter
        if (adapter == null || !adapter.isEnabled) {
            listener.onToast("Bluetooth off - checking Wi-Fi 192.168.4.1...")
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
        listener.onTransportChanged(false, "scan", "SCANNING...")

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
            try {
                val url = URL("$WIFI_CAR_BASE/status")
                val conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 900
                conn.readTimeout = 900
                conn.requestMethod = "GET"
                val code = conn.responseCode
                val body = if (code == 200) {
                    BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                } else ""
                conn.disconnect()

                if (code == 200 && body.contains("\"ok\"")) {
                    transport = Transport.WIFI
                    notifyTransport(true, "wifi", "WIFI AP")
                    notifyToast("Connected to RC-Car-ESP32 (192.168.4.1)")
                    parseWifiJsonTelemetry(body)
                    return@execute
                }
            } catch (_: Throwable) {
            }

            if (transport == Transport.NONE) {
                notifyTransport(false, "none", "CONNECT CAR")
                notifyToast(
                    if (fallbackFromBle) "RC-1-CAR BLE & 192.168.4.1 Wi-Fi not found"
                    else "192.168.4.1 Wi-Fi not reachable"
                )
            }
        }
    }

    fun stopDriveOnly() {
        sendCommand(0, 0, lastSpeedPct, lastFlags and 0x01, lastPanDeg, lastTiltDeg)
    }

    @SuppressLint("MissingPermission")
    fun sendWifiConfig(ssid: String, pass: String, carId: String, pin: String) {
        val jsonObj = org.json.JSONObject().apply {
            put("ssid", ssid)
            put("pass", pass)
            put("carId", carId.ifBlank { "rc1-car" })
            put("pin", pin.ifBlank { "1234" })
        }
        val jsonStr = jsonObj.toString()

        val g = gatt
        val ch = cfgChar
        if (transport == Transport.BLE && g != null && ch != null) {
            val payload = jsonStr.toByteArray(Charsets.UTF_8)
            val ok = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                        BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    @Suppress("DEPRECATION")
                    ch.value = payload
                    @Suppress("DEPRECATION")
                    g.writeCharacteristic(ch)
                }
            } catch (_: Throwable) {
                false
            }
            if (ok) {
                listener.onToast("Home Wi-Fi saved via BLE - ESP32 connecting...")
                return
            }
        }

        // HTTP fallback via 192.168.4.1/wifi-config
        httpExecutor.execute {
            try {
                val url = URL("$WIFI_CAR_BASE/wifi-config")
                val conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json")
                conn.doOutput = true
                conn.outputStream.use { it.write(jsonStr.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                conn.disconnect()
                if (code in 200..299) {
                    listener.onToast("Home Wi-Fi saved via 192.168.4.1 - ESP32 connecting...")
                } else {
                    listener.onToast("Wi-Fi config failed (HTTP $code)")
                }
            } catch (e: Throwable) {
                listener.onToast("Connect BLE or RC-Car-ESP32 Wi-Fi first to push Wi-Fi setup")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun sendCommand(
        x: Int,
        y: Int,
        speedPct: Int,
        flags: Int,
        panDeg: Int,
        tiltDeg: Int
    ) {
        try {
            val cx = x.coerceIn(-100, 100)
            val cy = y.coerceIn(-100, 100)
            val cSpd = speedPct.coerceIn(30, 100)
            val cFlags = flags and 0xFF
            val cPan = panDeg.coerceIn(15, 165)
            val cTilt = tiltDeg.coerceIn(15, 165)

            lastSpeedPct = cSpd
            lastFlags = cFlags
            lastPanDeg = cPan
            lastTiltDeg = cTilt

            when (transport) {
                Transport.BLE -> {
                    val packet = byteArrayOf(
                        cx.toByte(),
                        cy.toByte(),
                        cSpd.toByte(),
                        cFlags.toByte(),
                        cPan.toByte(),
                        cTilt.toByte()
                    )
                    writeBleBytes(packet)
                }
                Transport.WIFI -> {
                    sendWifiCommand(cx, cy, cSpd, cFlags, cPan, cTilt)
                }
                Transport.NONE -> Unit
            }
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeBleBytes(packet: ByteArray) {
        val g = gatt ?: return
        val ch = cmdChar ?: return
        if (!bleWriting.compareAndSet(false, true)) {
            synchronized(packetLock) {
                pendingPacket = packet
            }
            return
        }

        val started: Boolean = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val res = g.writeCharacteristic(
                    ch,
                    packet,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                )
                res == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                ch.value = packet
                @Suppress("DEPRECATION")
                g.writeCharacteristic(ch)
            }
        } catch (_: Throwable) {
            false
        }

        if (!started) {
            bleWriting.set(false)
        }
    }

    private fun sendWifiCommand(
        x: Int,
        y: Int,
        speedPct: Int,
        flags: Int,
        panDeg: Int,
        tiltDeg: Int
    ) {
        val stopAll = (flags and 0x02) != 0
        val centerCam = (flags and 0x04) != 0
        val smoke = if ((flags and 0x01) != 0 && !stopAll) 1 else 0
        val now = System.currentTimeMillis()
        if (!stopAll && !centerCam && (now - lastHttpTxMs) < 45L && httpSending.get()) {
            return
        }
        if (!httpSending.compareAndSet(false, true) && !stopAll) {
            return
        }

        lastHttpTxMs = now
        httpExecutor.execute {
            try {
                val xf = String.format(Locale.US, "%.2f", x / 100.0f)
                val yf = String.format(Locale.US, "%.2f", y / 100.0f)
                val sf = String.format(Locale.US, "%.2f", speedPct / 100.0f)
                val urlStr = if (stopAll) {
                    "$WIFI_CAR_BASE/stop"
                } else {
                    val ctrParam = if (centerCam) "&center=1" else ""
                    "$WIFI_CAR_BASE/cmd?x=$xf&y=$yf&spd=$sf&smoke=$smoke&pan=$panDeg&tilt=$tiltDeg$ctrParam"
                }

                val url = URL(urlStr)
                val conn = (wifiNetworkProvider()?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn.connectTimeout = 700
                conn.readTimeout = 700
                conn.requestMethod = "GET"
                if (conn.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                    parseWifiJsonTelemetry(body)
                }
                conn.disconnect()
            } catch (_: Throwable) {
            } finally {
                httpSending.set(false)
            }
        }
    }

    private fun parseWifiJsonTelemetry(json: String) {
        val l = extractJsonInt(json, "\"l\":") ?: return
        val r = extractJsonInt(json, "\"r\":") ?: return
        val s = (extractJsonInt(json, "\"smoke\":") ?: 0) != 0
        listener.onTelemetry(l, r, s)
    }

    private fun extractJsonInt(json: String, key: String): Int? {
        val idx = json.indexOf(key)
        if (idx < 0) return null
        var pos = idx + key.length
        while (pos < json.length && json[pos] == ' ') pos++
        val start = pos
        if (pos < json.length && (json[pos] == '-' || json[pos] == '+')) pos++
        while (pos < json.length && json[pos].isDigit()) pos++
        return if (pos > start) json.substring(start, pos).toIntOrNull() else null
    }

    fun shutdown() {
        disconnect()
        httpExecutor.shutdownNow()
    }
}
