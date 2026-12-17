import UIKit
import Darwin

private func rc1UncaughtExceptionHandler(_ exception: NSException) {
    let reason = exception.reason ?? "Unknown exception"
    let trace = exception.callStackSymbols.joined(separator: "\n")
    let log = "[\(ISO8601DateFormatter().string(from: Date()))] \(exception.name.rawValue): \(reason)\n\(trace)"
    UserDefaults.standard.set(log, forKey: "rc1_last_crash_log")
    UserDefaults.standard.synchronize()
}

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {

    var window: UIWindow?

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        signal(SIGPIPE, SIG_IGN)
        NSSetUncaughtExceptionHandler(rc1UncaughtExceptionHandler)

        let win = UIWindow(frame: UIScreen.main.bounds)
        win.backgroundColor = UIColor(red: 11.0 / 255.0, green: 14.0 / 255.0, blue: 20.0 / 255.0, alpha: 1.0)
        win.rootViewController = ViewController()
        win.makeKeyAndVisible()
        self.window = win
        return true
    }

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        return .landscape
    }
}
