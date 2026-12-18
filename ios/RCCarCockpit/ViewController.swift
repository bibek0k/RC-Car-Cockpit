import UIKit
import WebKit
import Photos

final class ViewController: UIViewController, WKScriptMessageHandler, WKNavigationDelegate, WKUIDelegate, BleCarControllerListener {

    private static let crashLogKey = "rc1_last_crash_log"

    private var webView: WKWebView!
    private var cameraService: CameraStreamService!
    private var carController: BleCarController!
    private var bundledCockpitUrl: URL?

    override var prefersStatusBarHidden: Bool { true }
    override var prefersHomeIndicatorAutoHidden: Bool { true }
    override var supportedInterfaceOrientations: UIInterfaceOrientationMask { .landscape }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 11.0 / 255.0, green: 14.0 / 255.0, blue: 20.0 / 255.0, alpha: 1.0)

        let foundUrl =
            Bundle.main.url(forResource: "cockpit", withExtension: "html") ??
            Bundle.main.url(forResource: "cockpit", withExtension: "html", subdirectory: "Resources")
        bundledCockpitUrl = foundUrl

        let htmlData: Data
        if let url = foundUrl, let loaded = try? Data(contentsOf: url), !loaded.isEmpty {
            htmlData = loaded
        } else {
            let bundleFiles = listBundleContents()
            let escapedList = bundleFiles
                .replacingOccurrences(of: "&", with: "&amp;")
                .replacingOccurrences(of: "<", with: "&lt;")
                .replacingOccurrences(of: ">", with: "&gt;")
            let diagHtml = """
            <html><body style="background:#0d0e11;color:#fff;font-family:-apple-system,sans-serif;padding:24px">
            <h2 style="color:#f59e0b">Missing cockpit.html</h2>
            <p style="color:#9ca3af">Bundle path: \(Bundle.main.bundleURL.path)</p>
            <pre style="background:#161922;padding:12px;border-radius:8px;overflow:auto;font-size:12px;color:#e5e7eb">\(escapedList)</pre>
            </body></html>
            """
            htmlData = Data(diagHtml.utf8)
        }

        cameraService = CameraStreamService(cockpitHtmlData: htmlData)
        cameraService.start()
        carController = BleCarController(listener: self)

        setupWebView()
        observeAppLifecycle()
        loadCockpit()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        setNeedsStatusBarAppearanceUpdate()
        setNeedsUpdateOfHomeIndicatorAutoHidden()
    }

    deinit {
        NotificationCenter.default.removeObserver(self)
        carController?.shutdown()
        cameraService?.stop()
    }

    private func setupWebView() {
        let cfg = WKWebViewConfiguration()
        cfg.allowsInlineMediaPlayback = true
        cfg.mediaTypesRequiringUserActionForPlayback = []

        let ucc = WKUserContentController()
        ucc.add(self, name: "iosBridge")

        let initialCrashLog = UserDefaults.standard.string(forKey: ViewController.crashLogKey) ?? ""
        let quotedCrash = jsQuote(initialCrashLog)

        let bridgeScript = """
        (function(){
          window.__rc1LastCrashLog = \(quotedCrash);
          function callNative(fn, args){
            try {
              if (window.webkit && window.webkit.messageHandlers && window.webkit.messageHandlers.iosBridge) {
                window.webkit.messageHandlers.iosBridge.postMessage({ fn: fn, args: args || [] });
              }
            } catch (e) {}
          }
          window.AndroidBridge = {
            connect: function(){ callNative('connect', []); },
            disconnect: function(){ callNative('disconnect', []); },
            probeWifi: function(){ callNative('probeWifi', []); },
            sendCommand: function(x, y, speedPct, flags, panDeg, tiltDeg){
              callNative('sendCommand', [x|0, y|0, speedPct|0, flags|0, panDeg|0, tiltDeg|0]);
            },
            setAppMode: function(mode){ callNative('setAppMode', [String(mode || '')]); },
            getLastCrashLog: function(){ return window.__rc1LastCrashLog || ''; },
            clearLastCrashLog: function(){
              window.__rc1LastCrashLog = '';
              callNative('clearLastCrashLog', []);
            },
            sendWifiConfig: function(ssid, pass, carId, pin){
              callNative('sendWifiConfig', [String(ssid || ''), String(pass || ''), String(carId || ''), String(pin || '')]);
            },
            readWifiStatus: function(){ callNative('readWifiStatus', []); },
            sendOledCommand: function(jsonStr){ callNative('sendOledCommand', [String(jsonStr || '')]); },
            listOledAnims: function(){ callNative('listOledAnims', []); },
            uploadOledAnimation: function(slotName, fps, base64Frames){
              callNative('uploadOledAnimation', [String(slotName || ''), fps|0, String(base64Frames || '')]);
            },
            fetchOledPreview: function(slotName){
              callNative('fetchOledPreview', [String(slotName || '')]);
            },
            setImmersive: function(){ callNative('setImmersive', []); },
            saveMedia: function(base64Data, fileName, mimeType){
              callNative('saveMedia', [String(base64Data || ''), String(fileName || ''), String(mimeType || '')]);
            }
          };
        })();
        """

        let userScript = WKUserScript(source: bridgeScript, injectionTime: .atDocumentStart, forMainFrameOnly: false)
        ucc.addUserScript(userScript)
        cfg.userContentController = ucc

        let wv = WKWebView(frame: view.bounds, configuration: cfg)
        wv.translatesAutoresizingMaskIntoConstraints = false
        wv.isOpaque = false
        wv.backgroundColor = view.backgroundColor
        wv.scrollView.backgroundColor = view.backgroundColor
        wv.scrollView.bounces = false
        wv.scrollView.contentInsetAdjustmentBehavior = .never
        wv.navigationDelegate = self
        wv.uiDelegate = self
        view.addSubview(wv)

        NSLayoutConstraint.activate([
            wv.topAnchor.constraint(equalTo: view.topAnchor),
            wv.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            wv.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            wv.trailingAnchor.constraint(equalTo: view.trailingAnchor)
        ])

        webView = wv
    }

    private func observeAppLifecycle() {
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleWillResignActive),
            name: UIApplication.willResignActiveNotification,
            object: nil
        )
        NotificationCenter.default.addObserver(
            self,
            selector: #selector(handleKeyboardHide),
            name: UIResponder.keyboardWillHideNotification,
            object: nil
        )
    }

    @objc private func handleWillResignActive() {
        carController?.stopDriveOnly()
    }

    @objc private func handleKeyboardHide() {
        webView?.scrollView.setContentOffset(.zero, animated: false)
    }

    private func listBundleContents() -> String {
        let base = Bundle.main.bundleURL
        let fm = FileManager.default
        guard let items = fm.enumerator(at: base, includingPropertiesForKeys: [.fileSizeKey, .isDirectoryKey]) else {
            return "(unable to enumerate bundle directory)"
        }
        var lines: [String] = []
        let prefix = base.path.hasSuffix("/") ? base.path : base.path + "/"
        for case let itemUrl as URL in items {
            let rel = itemUrl.path.replacingOccurrences(of: prefix, with: "")
            let size = (try? itemUrl.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
            lines.append("\(rel) (\(size) bytes)")
        }
        return lines.isEmpty ? "(bundle empty)" : lines.sorted().joined(separator: "\n")
    }

    private func loadCockpit() {
        if cameraService.boundHttpPort > 0,
           let url = URL(string: "http://\(CameraStreamService.httpHost):\(cameraService.boundHttpPort)/") {
            webView.load(URLRequest(url: url))
        } else if let fileUrl = bundledCockpitUrl {
            webView.loadFileURL(fileUrl, allowingReadAccessTo: fileUrl.deletingLastPathComponent())
        }
    }

    // MARK: - WKScriptMessageHandler

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any],
              let fn = body["fn"] as? String else { return }
        let args = body["args"] as? [Any] ?? []

        switch fn {
        case "connect":
            carController.connect()
        case "disconnect":
            carController.disconnect()
        case "probeWifi":
            carController.probeWifiCar(fallbackFromBle: false)
        case "sendCommand":
            let x = asInt(args, 0, defaultVal: 0)
            let y = asInt(args, 1, defaultVal: 0)
            let spd = asInt(args, 2, defaultVal: 75)
            let flags = asInt(args, 3, defaultVal: 0)
            let pan = asInt(args, 4, defaultVal: 90)
            let tilt = asInt(args, 5, defaultVal: 90)
            carController.sendCommand(x: x, y: y, speedPct: spd, flags: flags, panDeg: pan, tiltDeg: tilt)
        case "setAppMode":
            let mode = asString(args, 0)
            handleSetAppMode(mode)
        case "clearLastCrashLog":
            UserDefaults.standard.removeObject(forKey: ViewController.crashLogKey)
        case "sendWifiConfig":
            let ssid = asString(args, 0)
            let pass = asString(args, 1)
            let carId = asString(args, 2)
            let pin = asString(args, 3)
            carController.sendWifiConfig(ssid: ssid, pass: pass, carId: carId, pin: pin)
        case "readWifiStatus":
            carController.readWifiStatus()
        case "sendOledCommand":
            carController.sendOledCommand(asString(args, 0))
        case "listOledAnims":
            carController.listOledAnims()
        case "uploadOledAnimation":
            let slot = asString(args, 0)
            let fps = asInt(args, 1, defaultVal: 8)
            let b64 = asString(args, 2)
            carController.uploadOledAnimation(slotName: slot, fps: fps, base64Frames: b64)
        case "fetchOledPreview":
            carController.fetchOledPreview(slotName: asString(args, 0))
        case "setImmersive":
            setNeedsUpdateOfHomeIndicatorAutoHidden()
        case "saveMedia":
            let b64 = asString(args, 0)
            let fileName = asString(args, 1)
            let mimeType = asString(args, 2)
            saveMedia(base64Data: b64, fileName: fileName, mimeType: mimeType)
        default:
            break
        }
    }

    private func handleSetAppMode(_ mode: String) {
        switch mode {
        case "menu":
            _ = cameraService.setCamEnabled(false)
            carController.stopDriveOnly()
            carController.disconnect()
        case "online":
            _ = cameraService.setCamEnabled(false)
            carController.disconnect()
        case "wifi_lr":
            _ = cameraService.setCamEnabled(false)
            carController.disconnect()
            carController.probeWifiCar(fallbackFromBle: false)
        case "fpv":
            _ = cameraService.setCamEnabled(true)
        default:
            break
        }
    }

    private func saveMedia(base64Data: String, fileName: String, mimeType: String) {
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self = self else { return }
            let cleanB64: String
            if let comma = base64Data.firstIndex(of: ","), base64Data[..<comma].contains("base64") {
                cleanB64 = String(base64Data[base64Data.index(after: comma)...])
            } else {
                cleanB64 = base64Data
            }
            guard let data = Data(base64Encoded: cleanB64, options: .ignoreUnknownCharacters), !data.isEmpty else {
                self.onToast(message: "Failed to decode media data")
                return
            }

            let safeName = fileName.isEmpty ? (mimeType.contains("video") ? "rc1_clip.mp4" : "rc1_snap.jpg") : fileName
            let isImage = mimeType.lowercased().hasPrefix("image/")

            if isImage, let img = UIImage(data: data) {
                PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
                    if status == .authorized || status == .limited {
                        PHPhotoLibrary.shared().performChanges({
                            PHAssetChangeRequest.creationRequestForAsset(from: img)
                        }) { ok, _ in
                            if ok {
                                self.onToast(message: "Saved photo to Photos")
                            } else {
                                self.shareFileData(data: data, fileName: safeName)
                            }
                        }
                    } else {
                        self.shareFileData(data: data, fileName: safeName)
                    }
                }
            } else {
                let tmpUrl = FileManager.default.temporaryDirectory.appendingPathComponent(safeName)
                do {
                    try data.write(to: tmpUrl, options: .atomic)
                } catch {
                    self.onToast(message: "Failed to write temporary clip")
                    return
                }
                if mimeType.lowercased().hasPrefix("video/") && (safeName.lowercased().hasSuffix(".mp4") || safeName.lowercased().hasSuffix(".mov")) {
                    PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
                        if status == .authorized || status == .limited {
                            PHPhotoLibrary.shared().performChanges({
                                PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: tmpUrl)
                            }) { ok, _ in
                                if ok {
                                    self.onToast(message: "Saved video to Photos")
                                } else {
                                    self.presentShareSheet(fileUrl: tmpUrl)
                                }
                            }
                        } else {
                            self.presentShareSheet(fileUrl: tmpUrl)
                        }
                    }
                } else {
                    self.presentShareSheet(fileUrl: tmpUrl)
                }
            }
        }
    }

    private func shareFileData(data: Data, fileName: String) {
        let tmpUrl = FileManager.default.temporaryDirectory.appendingPathComponent(fileName)
        try? data.write(to: tmpUrl, options: .atomic)
        presentShareSheet(fileUrl: tmpUrl)
    }

    private func presentShareSheet(fileUrl: URL) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            let vc = UIActivityViewController(activityItems: [fileUrl], applicationActivities: nil)
            if let pop = vc.popoverPresentationController {
                pop.sourceView = self.view
                pop.sourceRect = CGRect(x: self.view.bounds.midX, y: self.view.bounds.midY, width: 1, height: 1)
            }
            self.present(vc, animated: true)
        }
    }

    // MARK: - WKNavigationDelegate

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        loadCockpit()
    }

    // MARK: - BleCarControllerListener

    func onTransportChanged(connected: Bool, mode: String, label: String) {
        let safeMode = jsQuote(mode)
        let safeLabel = jsQuote(label)
        evalJsSafe("window.onNativeTransport && window.onNativeTransport(\(connected ? "true" : "false"),\(safeMode),\(safeLabel));")
    }

    func onTelemetry(leftPct: Int, rightPct: Int, smokeOn: Bool, batPct: Int, batV: Float, camLedOn: Bool?) {
        let vFmt = String(format: "%.2f", batV)
        let camLit = camLedOn.map { $0 ? "true" : "false" } ?? "undefined"
        evalJsSafe("window.onNativeTelemetry && window.onNativeTelemetry(\(leftPct),\(rightPct),\(smokeOn ? "true" : "false"),\(batPct),\(vFmt),\(camLit));")
    }

    func onWifiStatus(json: String) {
        let safeJson = jsQuote(json)
        evalJsSafe("window.onNativeWifiStatus && window.onNativeWifiStatus(\(safeJson));")
    }

    func onOledStatus(json: String) {
        let safeJson = jsQuote(json)
        evalJsSafe("window.onNativeOledStatus && window.onNativeOledStatus(\(safeJson));")
    }

    func onOledUploadProgress(pct: Int, msg: String) {
        let safeMsg = jsQuote(msg)
        evalJsSafe("window.onOledUploadProgress && window.onOledUploadProgress(\(pct),\(safeMsg));")
    }

    func onOledPreviewData(slotName: String, fps: Int, frameCount: Int, base64Frames: String) {
        let safeSlot = jsQuote(slotName)
        let safeB64 = jsQuote(base64Frames)
        evalJsSafe("window.onOledPreviewData && window.onOledPreviewData(\(safeSlot),\(fps),\(frameCount),\(safeB64));")
    }

    func onToast(message: String) {
        let safeMsg = jsQuote(message)
        evalJsSafe("window.showToast && window.showToast(\(safeMsg));")
    }

    // MARK: - Helpers

    private func evalJsSafe(_ script: String) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, let wv = self.webView else { return }
            wv.evaluateJavaScript(script, completionHandler: nil)
        }
    }

    private func jsQuote(_ s: String) -> String {
        if let d = try? JSONSerialization.data(withJSONObject: [s]),
           let arr = String(data: d, encoding: .utf8),
           arr.count >= 2 {
            let inner = arr.dropFirst().dropLast()
            return String(inner)
        }
        return "\"\""
    }

    private func asInt(_ args: [Any], _ idx: Int, defaultVal: Int) -> Int {
        guard idx < args.count else { return defaultVal }
        if let n = args[idx] as? NSNumber { return n.intValue }
        if let s = args[idx] as? String, let v = Int(s) { return v }
        return defaultVal
    }

    private func asString(_ args: [Any], _ idx: Int) -> String {
        guard idx < args.count else { return "" }
        if let s = args[idx] as? String { return s }
        if let n = args[idx] as? NSNumber { return n.stringValue }
        return ""
    }
}
