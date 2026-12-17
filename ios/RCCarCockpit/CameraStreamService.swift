import Foundation
import Darwin

final class CameraStreamService {

    static let camIP = "192.168.18.1"
    static let camPort: UInt16 = 7070
    static let httpHost = "127.0.0.1"
    static let httpPort: UInt16 = 8088

    private static let cmdStart: [UInt8] = [0x20, 0x36, 0x01]
    private static let cmdStop: [UInt8] = [0x20, 0x37]
    private static let scrambleKey: UInt8 = 0xEB
    private static let scrambleCycle: [Int] = [
        241, 247, 259, 283, 331, 427, 619, 1003,
        303, 371, 507, 779, 1323, 943, 183, 238
    ]

    private final class PendingFrame {
        var slices: [Int: Data] = [:]
        var endSlice: Int?
    }

    private final class FrameReassembler {
        private let maxPending: Int
        private let lock = NSLock()
        private var frames: [Int: PendingFrame] = [:]
        private var order: [Int] = []

        init(maxPending: Int = 4) {
            self.maxPending = maxPending
        }

        func reset() {
            lock.lock()
            frames.removeAll()
            order.removeAll()
            lock.unlock()
        }

        func feed(buffer: UnsafePointer<UInt8>, length: Int) -> Data? {
            guard length >= 5 else { return nil }

            let frameId = Int(buffer[0])
            let endFlag = Int(buffer[1])
            let sliceIdx = Int(buffer[2]) | (Int(buffer[3]) << 8)
            if sliceIdx == 0 { return nil }

            let chunk = Data(bytes: buffer.advanced(by: 4), count: length - 4)

            lock.lock()
            defer { lock.unlock() }

            let entry: PendingFrame
            if let existing = frames[frameId] {
                entry = existing
            } else {
                entry = PendingFrame()
                frames[frameId] = entry
                order.append(frameId)
                while order.count > maxPending {
                    let oldId = order.removeFirst()
                    frames.removeValue(forKey: oldId)
                }
            }

            entry.slices[sliceIdx] = chunk
            if endFlag == 1 {
                entry.endSlice = sliceIdx
            }

            guard let endSlice = entry.endSlice, entry.slices.count == endSlice else {
                return nil
            }

            var raw = Data()
            raw.reserveCapacity(endSlice * 1468)
            for idx in 1...endSlice {
                guard let part = entry.slices[idx] else { return nil }
                raw.append(part)
            }

            while !order.isEmpty {
                let fid = order.removeFirst()
                frames.removeValue(forKey: fid)
                if fid == frameId { break }
            }

            guard raw.count >= 4, raw[0] == 0xFF, raw[1] == 0xD8 else {
                return nil
            }

            var eoi = -1
            var i = raw.count - 2
            while i >= 2 {
                if raw[i] == 0xFF && raw[i + 1] == 0xD9 {
                    eoi = i
                    break
                }
                i -= 1
            }
            if eoi == -1 { return nil }

            var jpeg = Data(raw.prefix(eoi + 2))
            var s = 0
            while true {
                let off = s * 1468 + CameraStreamService.scrambleCycle[s & 15]
                if off >= jpeg.count - 2 { break }
                jpeg[off] ^= CameraStreamService.scrambleKey
                s += 1
            }
            return jpeg
        }
    }

    private let cockpitHtmlData: Data
    private let stateLock = NSLock()
    private let frameCond = NSCondition()
    private let reassembler = FrameReassembler(maxPending: 4)

    private(set) var boundHttpPort: UInt16 = CameraStreamService.httpPort
    private var localWifiIp: String = "0.0.0.0"
    private var running = false
    private var udpRunning = false
    private var camEnabled = false

    private var httpListenFd: Int32 = -1
    private var udpSocketFd: Int32 = -1
    private var udpBoundIp: String = ""

    private var latestJpeg: Data?
    private var frameSeq: Int = 0
    private var lastFrameAtMs: Int64 = 0
    private var packetCount: Int64 = 0
    private var activeClients: Int = 0
    private var fpsTimes: [Int64] = []

    private let httpQueue = DispatchQueue(label: "com.bibek.rccarcockpit.http", attributes: .concurrent)

    init(cockpitHtmlData: Data) {
        self.cockpitHtmlData = cockpitHtmlData
    }

    private static func nowMs() -> Int64 {
        return Int64(Date().timeIntervalSince1970 * 1000.0)
    }

    static func detectLocalWifiIP() -> String {
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else {
            return "0.0.0.0"
        }
        defer { freeifaddrs(ifaddr) }

        var en0Ip: String?
        var otherIp: String?
        var ptr: UnsafeMutablePointer<ifaddrs>? = first

        while let current = ptr {
            let flags = UInt32(current.pointee.ifa_flags)
            let isUp = (flags & UInt32(IFF_UP)) != 0
            let isLoopback = (flags & UInt32(IFF_LOOPBACK)) != 0
            if isUp && !isLoopback, let sa = current.pointee.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) {
                var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                let rc = getnameinfo(
                    sa,
                    socklen_t(sa.pointee.sa_len),
                    &hostBuf,
                    socklen_t(hostBuf.count),
                    nil,
                    0,
                    NI_NUMERICHOST
                )
                if rc == 0 {
                    let host = String(cString: hostBuf)
                    if host.hasPrefix("192.168.18.") {
                        return host
                    }
                    if let namePtr = current.pointee.ifa_name {
                        let ifName = String(cString: namePtr)
                        if ifName == "en0" && en0Ip == nil {
                            en0Ip = host
                        }
                    }
                    if otherIp == nil {
                        otherIp = host
                    }
                }
            }
            ptr = current.pointee.ifa_next
        }
        return en0Ip ?? otherIp ?? "0.0.0.0"
    }

    func start() {
        stateLock.lock()
        if running {
            stateLock.unlock()
            return
        }
        running = true
        localWifiIp = CameraStreamService.detectLocalWifiIP()
        stateLock.unlock()

        startHttpServer()
    }

    func stop() {
        stateLock.lock()
        if !running {
            stateLock.unlock()
            return
        }
        running = false
        camEnabled = false
        stateLock.unlock()

        sendStop()
        stopUdpLoop()

        stateLock.lock()
        let fd = httpListenFd
        httpListenFd = -1
        stateLock.unlock()
        if fd >= 0 {
            close(fd)
        }

        frameCond.lock()
        latestJpeg = nil
        frameCond.broadcast()
        frameCond.unlock()
    }

    func setCamEnabled(_ enabled: Bool) -> Bool {
        stateLock.lock()
        camEnabled = enabled
        let isRunning = running
        stateLock.unlock()

        if enabled {
            if isRunning {
                startUdpLoop()
                httpQueue.async { [weak self] in
                    self?.sendWake()
                }
            }
        } else {
            sendStop()
            stopUdpLoop()
            reassembler.reset()
            frameCond.lock()
            latestJpeg = nil
            fpsTimes.removeAll()
            frameCond.broadcast()
            frameCond.unlock()
        }
        return enabled
    }

    @discardableResult
    func sendWake() -> Bool {
        return sendUdpCommand(CameraStreamService.cmdStart)
    }

    @discardableResult
    func sendStop() -> Bool {
        return sendUdpCommand(CameraStreamService.cmdStop)
    }

    private func openBoundUdpSocket(preferredIp: String) -> Int32 {
        let fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { return -1 }

        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))

        var tv = timeval(tv_sec: 0, tv_usec: 500_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var rcvBuf: Int32 = 256 * 1024
        setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvBuf, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr.s_addr = in_addr_t(INADDR_ANY)

        if !preferredIp.isEmpty && preferredIp != "0.0.0.0" {
            var ipIn = in_addr()
            if inet_pton(AF_INET, preferredIp, &ipIn) == 1 {
                addr.sin_addr = ipIn
                let bindSpecific = withUnsafePointer(to: &addr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
                if bindSpecific == 0 {
                    return fd
                }
            }
        }

        addr.sin_addr.s_addr = in_addr_t(INADDR_ANY)
        let bindAny = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if bindAny != 0 {
            close(fd)
            return -1
        }
        return fd
    }

    private func sendUdpCommand(_ bytes: [UInt8]) -> Bool {
        let detected = CameraStreamService.detectLocalWifiIP()
        stateLock.lock()
        if !detected.isEmpty && detected != "0.0.0.0" {
            localWifiIp = detected
        }
        let existingFd = udpSocketFd
        stateLock.unlock()

        var target = sockaddr_in()
        target.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        target.sin_family = sa_family_t(AF_INET)
        target.sin_port = CameraStreamService.camPort.bigEndian
        guard inet_pton(AF_INET, CameraStreamService.camIP, &target.sin_addr) == 1 else {
            return false
        }

        if existingFd >= 0 {
            let sent = bytes.withUnsafeBytes { rawBuf -> ssize_t in
                guard let base = rawBuf.baseAddress else { return -1 }
                return withUnsafePointer(to: &target) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        sendto(existingFd, base, bytes.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
            if sent == bytes.count { return true }
        }

        let tempFd = openBoundUdpSocket(preferredIp: detected)
        guard tempFd >= 0 else { return false }
        defer { close(tempFd) }

        let sent = bytes.withUnsafeBytes { rawBuf -> ssize_t in
            guard let base = rawBuf.baseAddress else { return -1 }
            return withUnsafePointer(to: &target) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                    sendto(tempFd, base, bytes.count, 0, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
        return sent == bytes.count
    }

    private func startUdpLoop() {
        stateLock.lock()
        if !running || udpRunning {
            stateLock.unlock()
            return
        }
        udpRunning = true
        stateLock.unlock()

        let thr = Thread { [weak self] in
            self?.runUdpReceiver()
        }
        thr.name = "CameraUDP"
        thr.start()
    }

    private func stopUdpLoop() {
        stateLock.lock()
        udpRunning = false
        let fd = udpSocketFd
        udpSocketFd = -1
        udpBoundIp = ""
        stateLock.unlock()

        if fd >= 0 {
            close(fd)
        }
    }

    private func runUdpReceiver() {
        let initialIp = CameraStreamService.detectLocalWifiIP()
        let sock = openBoundUdpSocket(preferredIp: initialIp)
        guard sock >= 0 else {
            stateLock.lock()
            udpRunning = false
            stateLock.unlock()
            return
        }

        stateLock.lock()
        udpSocketFd = sock
        udpBoundIp = initialIp
        if initialIp != "0.0.0.0" {
            localWifiIp = initialIp
        }
        let enabledAtStart = camEnabled
        stateLock.unlock()

        if enabledAtStart {
            _ = sendWake()
        }

        var camAddrIn = in_addr()
        inet_pton(AF_INET, CameraStreamService.camIP, &camAddrIn)
        let expectedCamAddr = camAddrIn.s_addr

        var buf = [UInt8](repeating: 0, count: 4096)
        var lastPacketAtMs: Int64 = CameraStreamService.nowMs()
        var lastWakeMs: Int64 = 0

        while true {
            stateLock.lock()
            let keepRunning = running && udpRunning
            let isEnabled = camEnabled
            let activeSock = udpSocketFd
            stateLock.unlock()

            if !keepRunning || activeSock < 0 { break }

            let now = CameraStreamService.nowMs()
            if isEnabled && (now - lastPacketAtMs) > 2000 && (now - lastWakeMs) >= 2000 {
                let latestIp = CameraStreamService.detectLocalWifiIP()
                stateLock.lock()
                if !latestIp.isEmpty && latestIp != "0.0.0.0" {
                    localWifiIp = latestIp
                }
                let boundIp = udpBoundIp
                stateLock.unlock()

                if latestIp.hasPrefix("192.168.18.") && boundIp != latestIp {
                    let newSock = openBoundUdpSocket(preferredIp: latestIp)
                    if newSock >= 0 {
                        stateLock.lock()
                        let oldFd = udpSocketFd
                        udpSocketFd = newSock
                        udpBoundIp = latestIp
                        stateLock.unlock()
                        if oldFd >= 0 { close(oldFd) }
                    }
                }
                _ = sendWake()
                lastWakeMs = now
            }

            stateLock.lock()
            let curSock = udpSocketFd
            stateLock.unlock()
            if curSock < 0 { break }

            var srcAddr = sockaddr_in()
            var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let recvCount = buf.withUnsafeMutableBytes { rawBuf -> ssize_t in
                guard let base = rawBuf.baseAddress else { return -1 }
                return withUnsafeMutablePointer(to: &srcAddr) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                        recvfrom(curSock, base, rawBuf.count, 0, sa, &srcLen)
                    }
                }
            }

            if recvCount <= 0 {
                continue
            }

            stateLock.lock()
            let camActive = camEnabled
            stateLock.unlock()

            if !camActive || srcAddr.sin_addr.s_addr != expectedCamAddr {
                continue
            }

            lastPacketAtMs = CameraStreamService.nowMs()
            stateLock.lock()
            packetCount += 1
            stateLock.unlock()

            let jpeg = buf.withUnsafeBufferPointer { ptr -> Data? in
                guard let base = ptr.baseAddress else { return nil }
                return reassembler.feed(buffer: base, length: Int(recvCount))
            }

            if let frameData = jpeg {
                let ts = CameraStreamService.nowMs()
                frameCond.lock()
                stateLock.lock()
                let stillEnabled = camEnabled
                stateLock.unlock()
                if stillEnabled {
                    latestJpeg = frameData
                    frameSeq += 1
                    lastFrameAtMs = ts
                    if fpsTimes.count >= 30 {
                        fpsTimes.removeFirst()
                    }
                    fpsTimes.append(ts)
                    frameCond.broadcast()
                }
                frameCond.unlock()
            }
        }

        stateLock.lock()
        udpRunning = false
        let fd = udpSocketFd
        udpSocketFd = -1
        udpBoundIp = ""
        stateLock.unlock()
        if fd >= 0 {
            close(fd)
        }
    }

    private func startHttpServer() {
        let fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
        guard fd >= 0 else { return }

        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = CameraStreamService.httpPort.bigEndian
        inet_pton(AF_INET, CameraStreamService.httpHost, &addr.sin_addr)

        var bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }

        if bound != 0 {
            addr.sin_port = 0
            bound = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }

        guard bound == 0, listen(fd, 32) == 0 else {
            close(fd)
            return
        }

        var sin = sockaddr_in()
        var sinLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let gotName = withUnsafeMutablePointer(to: &sin) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getsockname(fd, $0, &sinLen)
            }
        }
        let actualPort = gotName == 0 ? UInt16(bigEndian: sin.sin_port) : CameraStreamService.httpPort

        stateLock.lock()
        httpListenFd = fd
        boundHttpPort = actualPort
        stateLock.unlock()

        let thr = Thread { [weak self] in
            self?.runHttpAcceptLoop(listenFd: fd)
        }
        thr.name = "CockpitHTTP"
        thr.start()
    }

    private func runHttpAcceptLoop(listenFd: Int32) {
        while true {
            stateLock.lock()
            let keepRunning = running
            stateLock.unlock()
            if !keepRunning { break }

            var clientAddr = sockaddr_in()
            var clientLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let clientFd = withUnsafeMutablePointer(to: &clientAddr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    accept(listenFd, $0, &clientLen)
                }
            }

            if clientFd < 0 {
                stateLock.lock()
                let stillRunning = running
                stateLock.unlock()
                if !stillRunning { break }
                continue
            }

            httpQueue.async { [weak self] in
                self?.handleHttpClient(clientFd: clientFd)
            }
        }
    }

    private func handleHttpClient(clientFd: Int32) {
        var one: Int32 = 1
        setsockopt(clientFd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        var tv = timeval(tv_sec: 10, tv_usec: 0)
        setsockopt(clientFd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        defer { close(clientFd) }

        guard let requestHeader = readHttpHeaders(fd: clientFd) else { return }
        let firstLine = requestHeader.components(separatedBy: "\r\n").first ?? ""
        let parts = firstLine.split(separator: " ")
        guard parts.count >= 2 else { return }

        let method = String(parts[0]).uppercased()
        let rawTarget = String(parts[1])
        let targetParts = rawTarget.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        let path = String(targetParts[0])
        let query = targetParts.count > 1 ? String(targetParts[1]) : ""

        if method == "OPTIONS" {
            writeHttpResponse(fd: clientFd, status: "204 No Content", contentType: "text/plain", body: Data())
            return
        }

        switch path {
        case "/", "/index.html", "/cockpit.html":
            writeHttpResponse(fd: clientFd, status: "200 OK", contentType: "text/html; charset=utf-8", body: cockpitHtmlData)

        case "/status":
            let json = buildStatusJson()
            writeHttpResponse(fd: clientFd, status: "200 OK", contentType: "application/json", body: Data(json.utf8))

        case "/wake":
            let ok = sendWake()
            let json = "{\"ok\":\(ok ? "true" : "false")}"
            writeHttpResponse(fd: clientFd, status: "200 OK", contentType: "application/json", body: Data(json.utf8))

        case "/cam":
            let onParam = parseQueryParam(query: query, key: "on") ?? "1"
            let enabled = setCamEnabled(onParam != "0")
            let json = "{\"cam_enabled\":\(enabled ? "true" : "false")}"
            writeHttpResponse(fd: clientFd, status: "200 OK", contentType: "application/json", body: Data(json.utf8))

        case "/frame.jpg":
            frameCond.lock()
            let jpeg = latestJpeg
            frameCond.unlock()
            if let data = jpeg {
                writeHttpResponse(fd: clientFd, status: "200 OK", contentType: "image/jpeg", body: data)
            } else {
                writeHttpResponse(fd: clientFd, status: "503 Service Unavailable", contentType: "text/plain", body: Data("No frame available".utf8))
            }

        case "/stream":
            streamMjpeg(clientFd: clientFd)

        default:
            writeHttpResponse(fd: clientFd, status: "404 Not Found", contentType: "text/plain", body: Data("Not Found".utf8))
        }
    }

    private func readHttpHeaders(fd: Int32) -> String? {
        var collected = Data()
        var buf = [UInt8](repeating: 0, count: 1024)
        let delimiter = Data([0x0D, 0x0A, 0x0D, 0x0A])

        while collected.count < 16384 {
            let n = recv(fd, &buf, buf.count, 0)
            if n <= 0 { break }
            collected.append(buf, count: n)
            if collected.range(of: delimiter) != nil {
                break
            }
        }
        guard !collected.isEmpty else { return nil }
        return String(data: collected, encoding: .utf8)
    }

    private func writeAll(fd: Int32, data: Data) -> Bool {
        var sentTotal = 0
        let total = data.count
        return data.withUnsafeBytes { rawBuf -> Bool in
            guard let base = rawBuf.baseAddress else { return true }
            while sentTotal < total {
                let n = Darwin.send(fd, base.advanced(by: sentTotal), total - sentTotal, 0)
                if n <= 0 { return false }
                sentTotal += n
            }
            return true
        }
    }

    private func writeHttpResponse(fd: Int32, status: String, contentType: String, body: Data) {
        let headers =
            "HTTP/1.1 \(status)\r\n" +
            "Content-Type: \(contentType)\r\n" +
            "Content-Length: \(body.count)\r\n" +
            "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        guard writeAll(fd: fd, data: Data(headers.utf8)) else { return }
        if !body.isEmpty {
            _ = writeAll(fd: fd, data: body)
        }
    }

    private func streamMjpeg(clientFd: Int32) {
        stateLock.lock()
        activeClients += 1
        stateLock.unlock()
        defer {
            stateLock.lock()
            activeClients = max(0, activeClients - 1)
            stateLock.unlock()
        }

        let header =
            "HTTP/1.1 200 OK\r\n" +
            "Connection: close\r\n" +
            "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
            "Pragma: no-cache\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
        guard writeAll(fd: clientFd, data: Data(header.utf8)) else { return }

        var lastSeq = -1
        while true {
            stateLock.lock()
            let isRunning = running
            let isCamEnabled = camEnabled
            stateLock.unlock()
            if !isRunning || !isCamEnabled { break }

            frameCond.lock()
            if frameSeq == lastSeq {
                frameCond.wait(until: Date().addingTimeInterval(1.0))
            }
            let seqSnap = frameSeq
            let jpegSnap = latestJpeg
            frameCond.unlock()

            stateLock.lock()
            let stillRunning = running && camEnabled
            stateLock.unlock()
            if !stillRunning { break }

            guard let jpeg = jpegSnap, seqSnap != lastSeq else { continue }
            lastSeq = seqSnap

            let partHeader =
                "--frame\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: \(jpeg.count)\r\n\r\n"
            guard writeAll(fd: clientFd, data: Data(partHeader.utf8)) else { break }
            guard writeAll(fd: clientFd, data: jpeg) else { break }
            guard writeAll(fd: clientFd, data: Data("\r\n".utf8)) else { break }
        }
    }

    private func buildStatusJson() -> String {
        let detected = CameraStreamService.detectLocalWifiIP()
        stateLock.lock()
        if !detected.isEmpty && detected != "0.0.0.0" {
            localWifiIp = detected
        }
        let ip = localWifiIp
        let isRunning = running
        let enabled = camEnabled
        let pkts = packetCount
        let clients = activeClients
        let port = boundHttpPort
        stateLock.unlock()

        frameCond.lock()
        let seq = frameSeq
        let lastMs = lastFrameAtMs
        var fps = 0.0
        if fpsTimes.count >= 2, let firstTs = fpsTimes.first, let lastTs = fpsTimes.last, lastTs > firstTs {
            fps = Double(fpsTimes.count - 1) / (Double(lastTs - firstTs) / 1000.0)
        }
        frameCond.unlock()

        let ageMs = lastMs > 0 ? max(0, CameraStreamService.nowMs() - lastMs) : -1
        let fpsStr = String(format: "%.1f", fps)
        return "{\"ok\":true,\"running\":\(isRunning),\"cam_enabled\":\(enabled),\"local_ip\":\"\(ip)\",\"cam_ip\":\"\(CameraStreamService.camIP)\",\"port\":\(port),\"fps\":\(fpsStr),\"frames\":\(seq),\"seq\":\(seq),\"age_ms\":\(ageMs),\"packets\":\(pkts),\"clients\":\(clients),\"protocol\":\"GX_W3666-iOS\"}"
    }

    private func parseQueryParam(query: String, key: String) -> String? {
        guard !query.isEmpty else { return nil }
        for pair in query.split(separator: "&") {
            let kv = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
            if kv.count == 2 && String(kv[0]) == key {
                return String(kv[1]).removingPercentEncoding ?? String(kv[1])
            }
        }
        return nil
    }
}
