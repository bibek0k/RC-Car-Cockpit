package com.rc1.cockpit

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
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

    companion object {
        private const val CRASH_PREFS = "rc1_crash"
        private const val CRASH_KEY = "last_crash"
        @Volatile private var crashHookInstalled = false
    }

    private var webView: WebView? = null
    @Volatile private var activityDestroyed = false
    private lateinit var cameraService: CameraStreamService
    private lateinit var carController: BleCarController
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        val uris = if (result.resultCode == RESULT_OK) {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
                ?: result.data?.data?.let { arrayOf(it) }
        } else {
            null
        }
        try {
            cb.onReceiveValue(uris)
        } catch (_: Throwable) {
        }
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        installCrashHandler()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        applyImmersiveMode()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv == null || activityDestroyed || isFinishing || isDestroyed) {
                    finish()
                    return
                }
                try {
                    wv.evaluateJavascript(
                        "(function(){ return (window.goBackToMenu && window.goBackToMenu()) ? 'handled' : 'exit'; })()"
                    ) { result ->
                        if (result == null || !result.contains("handled")) {
                            finish()
                        }
                    }
                } catch (_: Throwable) {
                    finish()
                }
            }
        })

        initWebView()

        cameraService = CameraStreamService(this)
        cameraService.start()

        carController = BleCarController(
            context = this,
            wifiNetworkProvider = { cameraService.activeWifiNetwork },
            listener = this
        )

        requestRequiredPermissions()
        loadCockpitPage()
    }

    private fun loadCockpitPage() {
        val port = cameraService.httpPort
        webView?.loadUrl("http://${CameraStreamService.HTTP_HOST}:$port/")
    }

    private fun installCrashHandler() {
        if (crashHookInstalled) return
        crashHookInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        val appCtx = applicationContext
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val trace = Log.getStackTraceString(throwable).take(8000)
                appCtx.getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(CRASH_KEY, "[Thread ${thread.name}]\n$trace")
                    .commit()
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, throwable)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun initWebView() {
        val old = webView
        if (old != null) {
            try {
                (old.parent as? ViewGroup)?.removeView(old)
                old.stopLoading()
                old.destroy()
            } catch (_: Throwable) {
            }
        }
        val wv = WebView(this)
        wv.setBackgroundColor(0xFF090A0D.toInt())
        wv.isFocusableInTouchMode = true
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "image/gif", "image/*"))
                    }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Throwable) {
                    this@MainActivity.filePathCallback = null
                    filePathCallback?.onReceiveValue(null)
                    false
                }
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                runOnUiThread {
                    if (!activityDestroyed && !isFinishing && !isDestroyed) {
                        try {
                            initWebView()
                            loadCockpitPage()
                            Toast.makeText(
                                this@MainActivity,
                                "Video renderer recovered",
                                Toast.LENGTH_SHORT
                            ).show()
                        } catch (_: Throwable) {
                        }
                    }
                }
                return true
            }
        }
        wv.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView = wv
        setContentView(wv)
    }

    private fun evalJsSafe(script: String) {
        if (activityDestroyed || isFinishing || isDestroyed) return
        runOnUiThread {
            if (activityDestroyed || isFinishing || isDestroyed) return@runOnUiThread
            try {
                webView?.evaluateJavascript(script, null)
            } catch (_: Throwable) {
            }
        }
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
        val safeMode = JSONObject.quote(mode)
        val safeLabel = JSONObject.quote(label)
        evalJsSafe("window.onNativeTransport && window.onNativeTransport($connected,$safeMode,$safeLabel);")
    }

    override fun onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Boolean, batPct: Int, batV: Float, camLedOn: Boolean?) {
        val vFmt = String.format(java.util.Locale.US, "%.2f", batV)
        val camLit = when (camLedOn) {
            true -> "true"
            false -> "false"
            null -> "undefined"
        }
        evalJsSafe("window.onNativeTelemetry && window.onNativeTelemetry($leftPct,$rightPct,$smokeOn,$batPct,$vFmt,$camLit);")
    }

    override fun onWifiStatus(json: String) {
        val safeJson = JSONObject.quote(json)
        evalJsSafe("window.onNativeWifiStatus && window.onNativeWifiStatus($safeJson);")
    }

    override fun onOledStatus(json: String) {
        val safeJson = JSONObject.quote(json)
        evalJsSafe("window.onNativeOledStatus && window.onNativeOledStatus($safeJson);")
    }

    override fun onOledUploadProgress(pct: Int, msg: String) {
        val safeMsg = JSONObject.quote(msg)
        evalJsSafe("window.onOledUploadProgress && window.onOledUploadProgress($pct,$safeMsg);")
    }

    override fun onOledPreviewData(slotName: String, fps: Int, frameCount: Int, base64Frames: String) {
        val safeSlot = JSONObject.quote(slotName)
        val safeB64 = JSONObject.quote(base64Frames)
        evalJsSafe("window.onOledPreviewData && window.onOledPreviewData($safeSlot,$fps,$frameCount,$safeB64);")
    }

    override fun onToast(message: String) {
        val safeMsg = JSONObject.quote(message)
        evalJsSafe("window.showToast && window.showToast($safeMsg);")
    }

    override fun onPause() {
        super.onPause()
        try {
            carController.stopDriveOnly()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        activityDestroyed = true
        super.onDestroy()
        try {
            carController.shutdown()
        } catch (_: Throwable) {
        }
        try {
            cameraService.stop()
        } catch (_: Throwable) {
        }
        try {
            webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.destroy()
            }
        } catch (_: Throwable) {
        }
        webView = null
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
            try {
                when (mode) {
                    "menu" -> {
                        cameraService.setCamEnabled(false)
                        cameraService.setProcessWifiBindingEnabled(false)
                        carController.stopDriveOnly()
                        carController.disconnect()
                    }
                    "online" -> {
                        cameraService.setCamEnabled(false)
                        cameraService.setProcessWifiBindingEnabled(false)
                        carController.disconnect()
                    }
                    "wifi_lr" -> {
                        cameraService.setCamEnabled(false)
                        cameraService.setProcessWifiBindingEnabled(true)
                        carController.disconnect()
                        carController.probeWifiCar(fallbackFromBle = false)
                    }
                    "fpv" -> {
                        cameraService.setProcessWifiBindingEnabled(true)
                        cameraService.setCamEnabled(true)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun getLastCrashLog(): String {
            return try {
                getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .getString(CRASH_KEY, "") ?: ""
            } catch (_: Throwable) {
                ""
            }
        }

        @JavascriptInterface
        fun clearLastCrashLog() {
            try {
                getSharedPreferences(CRASH_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .remove(CRASH_KEY)
                    .apply()
            } catch (_: Throwable) {
            }
        }

        @JavascriptInterface
        fun sendWifiConfig(ssid: String, pass: String, carId: String, pin: String) {
            carController.sendWifiConfig(ssid, pass, carId, pin)
        }

        @JavascriptInterface
        fun readWifiStatus() {
            carController.readWifiStatus()
        }

        @JavascriptInterface
        fun sendOledCommand(jsonStr: String) {
            carController.sendOledCommand(jsonStr)
        }

        @JavascriptInterface
        fun listOledAnims() {
            carController.listOledAnims()
        }

        @JavascriptInterface
        fun uploadOledAnimation(slotName: String, fps: Int, base64Frames: String) {
            carController.uploadOledAnimation(slotName, fps, base64Frames)
        }

        @JavascriptInterface
        fun fetchOledPreview(slotName: String) {
            carController.fetchOledPreview(slotName)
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