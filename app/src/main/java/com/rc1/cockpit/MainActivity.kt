package com.rc1.cockpit

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class MainActivity : AppCompatActivity(), BleCarController.Listener {

    private lateinit var webView: WebView
    private lateinit var cameraService: CameraStreamService
    private lateinit var carController: BleCarController

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Permissions handled; user can connect BLE immediately
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode()

        webView = WebView(this)
        webView.setBackgroundColor(0xFF090A0D.toInt())
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        setContentView(webView)

        cameraService = CameraStreamService(this)
        cameraService.start()

        carController = BleCarController(
            context = this,
            wifiNetworkProvider = { cameraService.activeWifiNetwork },
            listener = this
        )

        requestRequiredPermissions()
        webView.loadUrl("http://${CameraStreamService.HTTP_HOST}:${CameraStreamService.HTTP_PORT}/")
    }

    private fun applyImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    private fun requestRequiredPermissions() {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_CONNECT
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        } else {
            needed += Manifest.permission.ACCESS_FINE_LOCATION
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
            }
        }

        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    override fun onTransportChanged(connected: Boolean, mode: String, label: String) {
        runOnUiThread {
            val safeMode = JSONObject.quote(mode)
            val safeLabel = JSONObject.quote(label)
            webView.evaluateJavascript(
                "window.onNativeTransport && window.onNativeTransport($connected,$safeMode,$safeLabel);",
                null
            )
        }
    }

    override fun onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean) {
        runOnUiThread {
            webView.evaluateJavascript(
                "window.onNativeTelemetry && window.onNativeTelemetry($leftPct,$rightPct,$smokeOn);",
                null
            )
        }
    }

    override fun onToast(message: String) {
        runOnUiThread {
            val safeMsg = JSONObject.quote(message)
            webView.evaluateJavascript("window.showToast && window.showToast($safeMsg);", null)
        }
    }

    override fun onPause() {
        super.onPause()
        // Zero drive motors cleanly if backgrounded without moving camera servos
        carController.stopDriveOnly()
    }

    override fun onDestroy() {
        super.onDestroy()
        carController.shutdown()
        cameraService.stop()
        webView.destroy()
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun connect() {
            carController.connect()
        }

        @JavascriptInterface
        fun disconnect() {
            carController.disconnect()
        }

        @JavascriptInterface
        fun probeWifi() {
            carController.probeWifiCar(fallbackFromBle = false)
        }

        @JavascriptInterface
        fun sendCommand(x: Int, y: Int, speedPct: Int, flags: Int, panDeg: Int, tiltDeg: Int) {
            carController.sendCommand(x, y, speedPct, flags, panDeg, tiltDeg)
        }

        @JavascriptInterface
        fun setAppMode(mode: String) {
            when (mode) {
                "online" -> {
                    cameraService.setProcessWifiBindingEnabled(false)
                    cameraService.setCamEnabled(false)
                    carController.disconnect()
                }
                "wifi_lr" -> {
                    cameraService.setProcessWifiBindingEnabled(true)
                    cameraService.setCamEnabled(false)
                    carController.probeWifiCar(fallbackFromBle = false)
                }
                else -> {
                    cameraService.setProcessWifiBindingEnabled(true)
                    cameraService.setCamEnabled(true)
                }
            }
        }

        @JavascriptInterface
        fun sendWifiConfig(ssid: String, pass: String, carId: String, pin: String) {
            carController.sendWifiConfig(ssid, pass, carId, pin)
        }

        @JavascriptInterface
        fun setImmersive() {
            runOnUiThread { applyImmersiveMode() }
        }

        @JavascriptInterface
        fun saveMedia(base64Data: String, fileName: String, mimeType: String) {
            try {
                val pureBase64 = base64Data.substringAfter("base64,", base64Data)
                val bytes = Base64.decode(pureBase64, Base64.DEFAULT)
                val isVideo = mimeType.startsWith("video/")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val collection = if (isVideo) {
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    } else {
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    }
                    val subDir = if (isVideo) {
                        Environment.DIRECTORY_MOVIES + "/RC-1 Cockpit"
                    } else {
                        Environment.DIRECTORY_PICTURES + "/RC-1 Cockpit"
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, subDir)
                    }
                    val uri = contentResolver.insert(collection, values) ?: return
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                } else {
                    @Suppress("DEPRECATION")
                    val root = Environment.getExternalStoragePublicDirectory(
                        if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                    )
                    val dir = File(root, "RC-1 Cockpit").apply { mkdirs() }
                    FileOutputStream(File(dir, fileName)).use { it.write(bytes) }
                }
                runOnUiThread {
                    Toast.makeText(
                        this@MainActivity,
                        "Saved $fileName",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Throwable) {
                onToast("Save failed: ${e.message}")
            }
        }
    }
}
