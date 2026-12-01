import AppKit
import Foundation

// wechat-echo · 菜单栏面板
// 参照 wechat-notifier/mac/StatusBarApp 的原生 AppKit 方案：
// NSStatusItem 常驻通知栏，左键弹 NSPopover 主面板；上半是状态检查 + 最近消息，
// 下半是操作按钮。数据全部来自本机的 GET /api/panel（仅回环，不对外暴露）。

// MARK: - 路径与环境

private let fm = FileManager.default
private let appSupportDir = NSHomeDirectory() + "/Library/Application Support/wechat-echo"
private let serverDirConfig = appSupportDir + "/server_dir.txt"

let checkTitles = ["中继服务", "局域网地址", "鉴权 Token", "配置校验", "小号端 weAgent",
                   "安卓设备 adb", "端侧授权", "待发队列", "最近入站"]

/// server/ 目录定位顺序：环境变量 → 用户配置 → App 所在目录推导 → 内置资源。
func findServerDir() -> String? {
    func valid(_ path: String) -> Bool {
        !path.isEmpty && fm.fileExists(atPath: path + "/app.py")
    }
    if let env = ProcessInfo.processInfo.environment["WECHAT_ECHO_SERVER_DIR"], valid(env) {
        return env
    }
    if let saved = try? String(contentsOfFile: serverDirConfig, encoding: .utf8) {
        let path = saved.trimmingCharacters(in: .whitespacesAndNewlines)
        if valid(path) { return path }
    }
    let bundle = Bundle.main.bundleURL
    let parent = bundle.deletingLastPathComponent()          // .../server/dist
    let grand = parent.deletingLastPathComponent()           // .../server
    let root = grand.deletingLastPathComponent()             // 仓库根
    let candidates = [
        grand.path,
        root.appendingPathComponent("server").path,
        Bundle.main.resourceURL?.appendingPathComponent("server").path ?? "",
    ]
    return candidates.first(where: valid)
}

var serverDir: String? = findServerDir()

func envDict() -> [String: String] {
    guard let dir = serverDir,
          let text = try? String(contentsOfFile: dir + "/.env", encoding: .utf8) else { return [:] }
    var out: [String: String] = [:]
    for raw in text.split(separator: "\n") {
        let line = raw.trimmingCharacters(in: .whitespaces)
        if line.isEmpty || line.hasPrefix("#") { continue }
        guard let eq = line.firstIndex(of: "=") else { continue }
        let key = String(line[..<eq]).trimmingCharacters(in: .whitespaces)
        var value = String(line[line.index(after: eq)...]).trimmingCharacters(in: .whitespaces)
        if value.count >= 2, value.hasPrefix("\""), value.hasSuffix("\"") {
            value = String(value.dropFirst().dropLast())
        }
        if !key.isEmpty { out[key] = value }
    }
    return out
}

func serverPort() -> Int { Int(envDict()["PORT"] ?? "") ?? 8000 }
func baseURL() -> String { "http://127.0.0.1:\(serverPort())" }
func relayLogPath() -> String { (serverDir ?? ".") + "/logs/relay.log" }
func serverLogPath() -> String { (serverDir ?? ".") + "/logs/panel-server.log" }

func venvPython() -> String? {
    if let dir = serverDir {
        let p = dir + "/.venv/bin/python"
        if fm.isExecutableFile(atPath: p) { return p }
    }
    for p in ["/opt/homebrew/bin/python3", "/usr/local/bin/python3", "/usr/bin/python3"] {
        if fm.isExecutableFile(atPath: p) { return p }
    }
    return nil
}

func lanIP() -> String {
    let ip = runCommand("/usr/sbin/ipconfig", ["getifaddr", "en0"]).0
        .trimmingCharacters(in: .whitespacesAndNewlines)
    return ip.isEmpty ? "127.0.0.1" : ip
}

func firstLine(_ text: String) -> String {
    text.split(separator: "\n").first?.trimmingCharacters(in: .whitespaces) ?? ""
}

func runCommand(_ path: String, _ args: [String]) -> (String, Int32) {
    let p = Process()
    p.executableURL = URL(fileURLWithPath: path)
    p.arguments = args
    let pipe = Pipe()
    p.standardOutput = pipe
    p.standardError = pipe
    do { try p.run() } catch { return ("", -1) }
    let data = pipe.fileHandleForReading.readDataToEndOfFile()
    p.waitUntilExit()
    return (String(data: data, encoding: .utf8) ?? "", p.terminationStatus)
}

func openInTextEdit(_ path: String) {
    if !fm.fileExists(atPath: path) { fm.createFile(atPath: path, contents: nil, attributes: nil) }
    _ = runCommand("/usr/bin/open", ["-a", "TextEdit", path])
}

func timeNow() -> String {
    let f = DateFormatter()
    f.dateFormat = "HH:mm:ss"
    return f.string(from: Date())
}

// MARK: - 本机 HTTP 客户端（只访问 127.0.0.1）

final class PanelClient {
    static let shared = PanelClient()
    private let header = "weAgentPanel/1.0"

    func fetch(_ done: @escaping ([String: Any]?) -> Void) {
        guard let url = URL(string: baseURL() + "/api/panel") else { done(nil); return }
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 3)
        req.setValue(header, forHTTPHeaderField: "X-Panel-Client")
        URLSession.shared.dataTask(with: req) { data, _, _ in
            var result: [String: Any]? = nil
            if let data = data,
               let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                result = obj
            }
            DispatchQueue.main.async { done(result) }
        }.resume()
    }

    func health(_ done: @escaping (Bool) -> Void) {
        guard let url = URL(string: baseURL() + "/health") else { done(false); return }
        let req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 2)
        URLSession.shared.dataTask(with: req) { data, response, _ in
            let ok = (response as? HTTPURLResponse)?.statusCode == 200 && data != nil
            DispatchQueue.main.async { done(ok) }
        }.resume()
    }

    func action(_ name: String, extra: [String: Any] = [:],
                done: @escaping (Bool, String) -> Void) {
        guard let url = URL(string: baseURL() + "/api/panel/action") else {
            done(false, "服务地址异常"); return
        }
        var req = URLRequest(url: url, timeoutInterval: 5)
        req.httpMethod = "POST"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.setValue(header, forHTTPHeaderField: "X-Panel-Client")
        var body = extra
        body["action"] = name
        req.httpBody = try? JSONSerialization.data(withJSONObject: body)
        URLSession.shared.dataTask(with: req) { data, _, _ in
            var ok = false
            var message = "请求失败：服务未启动或版本过旧"
            if let data = data,
               let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
                ok = (obj["code"] as? Int) == 0
                message = obj["message"] as? String ?? (ok ? "操作完成" : "操作失败")
            }
            DispatchQueue.main.async { done(ok, message) }
        }.resume()
    }
}

// MARK: - 主面板

final class FlippedView: NSView {
    override var isFlipped: Bool { true }
}

class MainViewController: NSViewController {
    let panelWidth: CGFloat = 520
    let panelHeight: CGFloat = 660

    private var statusDots: [NSTextField] = []
    private var statusValues: [NSTextField] = []
    private var messageView: NSTextView!
    private var messageCountLabel: NSTextField!
    private var subtitleLabel: NSTextField!
    private var feedbackLabel: NSTextField!
    private var startButton: NSButton!
    private var stopButton: NSButton!
    private var autoReplyButton: NSButton!
    private var lastPanel: [String: Any]?
    private var serverProcess: Process?
    private var busy = false

    /// 通知 AppDelegate 更新状态栏角标：(服务运行中, 小号端在线, 待发条数)
    var onRender: ((Bool, Bool, Int) -> Void)?

    override func loadView() {
        view = NSView(frame: NSRect(x: 0, y: 0, width: panelWidth, height: panelHeight))
        view.wantsLayer = true
        view.layer?.backgroundColor = NSColor.windowBackgroundColor.cgColor
        buildUI()
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        refresh()
    }

    private func label(_ text: String, x: CGFloat, y: CGFloat, w: CGFloat, h: CGFloat,
                       size: CGFloat = 12, bold: Bool = false,
                       color: NSColor = .labelColor) -> NSTextField {
        let l = NSTextField(labelWithString: text)
        l.frame = NSRect(x: x, y: y, width: w, height: h)
        l.font = bold ? NSFont.systemFont(ofSize: size, weight: .semibold)
                      : NSFont.systemFont(ofSize: size)
        l.textColor = color
        l.lineBreakMode = .byTruncatingTail
        view.addSubview(l)
        return l
    }

    private func separator(_ y: CGFloat) {
        let s = NSView(frame: NSRect(x: 18, y: y, width: panelWidth - 36, height: 1))
        s.wantsLayer = true
        s.layer?.backgroundColor = NSColor.separatorColor.cgColor
        view.addSubview(s)
    }

    private func button(_ title: String, x: CGFloat, y: CGFloat, w: CGFloat,
                        action: Selector) -> NSButton {
        let b = NSButton(title: title, target: self, action: action)
        b.frame = NSRect(x: x, y: y, width: w, height: 34)
        b.bezelStyle = .rounded
        b.font = NSFont.systemFont(ofSize: 12, weight: .medium)
        view.addSubview(b)
        return b
    }

    private func buildUI() {
        let m: CGFloat = 18
        _ = label("wechat-echo · 微回声", x: m, y: 626, w: 300, h: 24, size: 16, bold: true)
        subtitleLabel = label("正在读取本机服务…", x: m, y: 604, w: panelWidth - 2 * m,
                              h: 18, size: 11, color: .secondaryLabelColor)
        separator(596)

        _ = label("状态检查", x: m, y: 572, w: 120, h: 20, size: 12, bold: true)
        _ = label("绿点 = 正常，红点 = 待处理", x: 130, y: 572, w: 240, h: 20,
                  size: 11, color: .secondaryLabelColor)

        for (i, title) in checkTitles.enumerated() {
            let y: CGFloat = 546 - CGFloat(i) * 25
            let dot = label("●", x: m + 2, y: y, w: 14, h: 18, size: 10, color: .systemGray)
            statusDots.append(dot)
            let row = label(title, x: m + 20, y: y, w: 108, h: 18, size: 11,
                            color: .secondaryLabelColor)
            _ = row
            let value = label("—", x: m + 130, y: y, w: panelWidth - 2 * m - 130,
                              h: 18, size: 11)
            statusValues.append(value)
        }

        separator(336)
        _ = label("最近接收到的消息", x: m, y: 312, w: 180, h: 20, size: 12, bold: true)
        messageCountLabel = label("", x: 200, y: 312, w: panelWidth - 200 - m,
                                  h: 20, size: 11, color: .secondaryLabelColor)
        messageCountLabel.alignment = .right

        let scroll = NSScrollView(frame: NSRect(x: m, y: 176, width: panelWidth - 2 * m, height: 132))
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        scroll.borderType = .lineBorder
        scroll.drawsBackground = true
        scroll.backgroundColor = .textBackgroundColor
        let tv = NSTextView(frame: NSRect(x: 0, y: 0, width: scroll.contentSize.width, height: 132))
        tv.isEditable = false
        tv.isSelectable = true
        tv.drawsBackground = false
        tv.textContainerInset = NSSize(width: 4, height: 4)
        tv.textContainer?.lineFragmentPadding = 4
        tv.autoresizingMask = [.width]
        scroll.documentView = tv
        messageView = tv
        view.addSubview(scroll)

        separator(166)
        _ = label("操作", x: m, y: 142, w: 60, h: 20, size: 12, bold: true)
        feedbackLabel = label("就绪", x: 82, y: 142, w: panelWidth - 82 - m, h: 20,
                              size: 11, color: .secondaryLabelColor)
        feedbackLabel.alignment = .right
        feedbackLabel.lineBreakMode = .byTruncatingHead

        let gap: CGFloat = 8
        let bw: CGFloat = (panelWidth - 2 * m - gap * 2) / 3
        let xs = (0..<3).map { m + CGFloat($0) * (bw + gap) }
        startButton = button("启动服务", x: xs[0], y: 104, w: bw, action: #selector(startServer))
        stopButton = button("停止服务", x: xs[1], y: 104, w: bw, action: #selector(stopServer))
        _ = button("刷新状态", x: xs[2], y: 104, w: bw, action: #selector(refresh))

        _ = button("模拟入站", x: xs[0], y: 62, w: bw, action: #selector(simulate))
        _ = button("清空待发", x: xs[1], y: 62, w: bw, action: #selector(clearOutbox))
        autoReplyButton = button("自动回复：—", x: xs[2], y: 62, w: bw,
                                 action: #selector(toggleAutoReply))

        _ = button("打开日志", x: xs[0], y: 20, w: bw, action: #selector(openLog))
        _ = button("复制接入信息", x: xs[1], y: 20, w: bw, action: #selector(copyInfo))
        _ = button("打开 .env", x: xs[2], y: 20, w: bw, action: #selector(openConfig))
    }

    // MARK: 渲染

    @objc func refresh() {
        guard !busy else { return }
        busy = true
        PanelClient.shared.fetch { [weak self] data in
            guard let self = self else { return }
            self.busy = false
            self.lastPanel = data
            self.render(data)
        }
    }

    private func render(_ data: [String: Any]?) {
        // NSPopover 会延迟加载 contentViewController 的 view；第一次网络回调可能
        // 早于 loadView，此时状态行数组还是空的，直接取下标会触发 Swift trap。
        guard isViewLoaded, statusValues.count == checkTitles.count,
              statusDots.count == checkTitles.count else { return }
        let checks = data?["checks"] as? [[String: Any]] ?? []
        let running = data != nil
        for i in 0..<checkTitles.count {
            let item = i < checks.count ? checks[i] : nil
            let value = item?["value"] as? String ?? (i == 0 ? "未启动 · 点「启动服务」" : "—")
            let ok = (item?["ok"] as? Bool) ?? false
            statusValues[i].stringValue = value
            statusValues[i].toolTip = item?["hint"] as? String ?? value
            statusDots[i].textColor = ok ? .systemGreen : .systemRed
        }

        let service = data?["service"] as? [String: Any]
        let config = data?["config"] as? [String: Any]
        let agent = data?["agent"] as? [String: Any]
        let outbox = data?["outbox"] as? [String: Any]
        let lanURL = service?["lan_url"] as? String ?? "http://\(lanIP()):\(serverPort())"
        let big = config?["big_account"] as? String ?? envDict()["BIG_ACCOUNT_NAME"] ?? "未设置"
        let notify = config?["notify_mode"] as? String ?? "—"
        subtitleLabel.stringValue = "\(lanURL)   ·   大号 \(big)   ·   通知 \(notify)"
        subtitleLabel.toolTip = "手机 APP 设置页要填的服务地址；菜单栏图标右键可复制完整接入信息"

        let messages = data?["messages"] as? [[String: Any]] ?? []
        messageCountLabel.stringValue = running ? "共 \(messages.count) 条（最新在上）" : "服务未连接"
        renderMessages(messages)

        let pending = outbox?["pending"] as? Int ?? 0
        let online = agent?["online"] as? Bool ?? false
        startButton.isEnabled = !running
        stopButton.isEnabled = running
        let autoOn = config?["auto_reply_enabled"] as? Bool ?? true
        autoReplyButton.title = "自动回复：\(autoOn ? "开" : "关")"
        autoReplyButton.isEnabled = running
        onRender?(running, online, pending)

        if running, (service?["pid"] as? Int) == nil {
            setFeedback("服务在跑但接口异常，试试「停止服务」→「启动服务」")
        }
    }

    private func renderMessages(_ messages: [[String: Any]]) {
        let text = NSMutableAttributedString()
        let base: [NSAttributedString.Key: Any] = [
            .font: NSFont.systemFont(ofSize: 11), .foregroundColor: NSColor.labelColor,
        ]
        if messages.isEmpty {
            text.append(NSAttributedString(
                string: "暂无消息\n给小号发一条消息，或点下方「模拟入站」验证链路。\n\n"
                      + "每条消息会显示：时间 · 方向 · 发送者 · 内容 · 处理结果",
                attributes: [.font: NSFont.systemFont(ofSize: 11),
                             .foregroundColor: NSColor.secondaryLabelColor]))
        } else {
            for m in messages.prefix(16) {
                let time = m["time"] as? String ?? "--:--:--"
                let kind = m["kind"] as? String ?? "消息"
                let isOut = (m["direction"] as? String) == "out"
                let sender = m["sender"] as? String ?? "?"
                let content = (m["content"] as? String ?? "").replacingOccurrences(of: "\n", with: " ")
                let result = m["result"] as? String ?? ""
                let ok = m["ok"] as? Bool

                text.append(NSAttributedString(string: "\(time)  ",
                    attributes: [.font: NSFont.systemFont(ofSize: 10),
                                 .foregroundColor: NSColor.secondaryLabelColor]))
                text.append(NSAttributedString(string: "[\(kind)] ",
                    attributes: [.font: NSFont.systemFont(ofSize: 10, weight: .medium),
                                 .foregroundColor: isOut ? NSColor.systemPurple : NSColor.systemBlue]))
                text.append(NSAttributedString(string: "\(sender)：",
                    attributes: [.font: NSFont.systemFont(ofSize: 11, weight: .semibold),
                                 .foregroundColor: NSColor.labelColor]))
                text.append(NSAttributedString(string: String(content.prefix(60)), attributes: base))
                let resultColor: NSColor = ok == nil ? .secondaryLabelColor
                    : (ok == true ? .systemGreen : .systemRed)
                text.append(NSAttributedString(string: "  · \(result)",
                    attributes: [.font: NSFont.systemFont(ofSize: 10),
                                 .foregroundColor: resultColor]))
                text.append(NSAttributedString(string: "\n", attributes: base))
            }
        }
        messageView.textStorage?.setAttributedString(text)
        messageView.scrollToBeginningOfDocument(nil)
    }

    private func setFeedback(_ text: String) {
        feedbackLabel.stringValue = "\(timeNow())  \(text)"
        feedbackLabel.toolTip = text
    }

    private func confirm(_ title: String, _ detail: String, _ yes: @escaping () -> Void) {
        let alert = NSAlert()
        alert.messageText = title
        alert.informativeText = detail
        alert.addButton(withTitle: "确定")
        alert.addButton(withTitle: "取消")
        if alert.runModal() == .alertFirstButtonReturn { yes() }
    }

    // MARK: 操作按钮

    @objc func startServer() {
        PanelClient.shared.health { [weak self] running in
            guard let self = self else { return }
            if running { self.setFeedback("服务已在运行，无需重复启动"); self.refresh(); return }
            guard let dir = serverDir else {
                self.setFeedback("找不到 server 目录：右键图标 → 选择服务端目录"); return
            }
            guard let py = venvPython() else {
                self.setFeedback("找不到 Python：请先在 server/ 建 .venv"); return
            }
            try? fm.createDirectory(atPath: dir + "/logs", withIntermediateDirectories: true)
            if !fm.fileExists(atPath: serverLogPath()) {
                fm.createFile(atPath: serverLogPath(), contents: nil, attributes: nil)
            }
            let p = Process()
            p.executableURL = URL(fileURLWithPath: py)
            p.arguments = ["app.py", "serve"]
            p.currentDirectoryURL = URL(fileURLWithPath: dir)
            if let handle = FileHandle(forWritingAtPath: serverLogPath()) {
                p.standardOutput = handle
                p.standardError = handle
            }
            do {
                try p.run()
                self.serverProcess = p
                self.setFeedback("已拉起服务 PID \(p.processIdentifier)，日志 logs/panel-server.log")
            } catch {
                self.setFeedback("启动失败：\(error.localizedDescription)")
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { self.refresh() }
        }
    }

    @objc func stopServer() {
        if let p = serverProcess, p.isRunning {
            p.terminate()
            serverProcess = nil
            setFeedback("已停止本面板启动的服务")
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { self.refresh() }
            return
        }
        let pid = firstLine(runCommand("/usr/sbin/lsof", ["-ti", "tcp:\(serverPort())"]).0)
        guard !pid.isEmpty, pid.allSatisfy({ $0.isNumber }) else {
            setFeedback("没有检测到运行中的服务"); return
        }
        confirm("停止中继服务？", "将向 PID \(pid) 发送 SIGTERM。停止期间手机端无法上报消息、也取不到待发指令；已入队指令不会丢失。") {
            _ = runCommand("/bin/kill", ["-TERM", pid])
            self.setFeedback("已发送停止信号（PID \(pid)）")
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { self.refresh() }
        }
    }

    @objc func simulate() {
        confirm("模拟一条入站消息？",
                "会走完整的「自动回复 + 通知大号」逻辑并生成待发指令；若小号端在线，消息会被真的发出去。测试完可点「清空待发」清理。") {
            PanelClient.shared.action("simulate", extra: [
                "sender": "__面板测试__", "content": "面板测试 \(timeNow())",
            ]) { [weak self] _, message in
                self?.setFeedback(message)
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { self?.refresh() }
            }
        }
    }

    @objc func clearOutbox() {
        confirm("清空待发队列？", "会丢弃所有还没被小号端取走 / ack 的指令，操作不可撤销。") {
            PanelClient.shared.action("clear_outbox") { [weak self] _, message in
                self?.setFeedback(message)
                self?.refresh()
            }
        }
    }

    @objc func toggleAutoReply() {
        PanelClient.shared.action("toggle_auto_reply") { [weak self] _, message in
            self?.setFeedback(message)
            self?.refresh()
        }
    }

    @objc func openLog() {
        openInTextEdit(relayLogPath())
        setFeedback("已用 TextEdit 打开 logs/relay.log")
    }

    @objc func copyInfo() {
        let env = envDict()
        let url = (lastPanel?["service"] as? [String: Any])?["lan_url"] as? String
            ?? "http://\(lanIP()):\(serverPort())"
        let info = "服务地址：\(url)\nToken：\(env["CALLBACK_TOKEN"] ?? "（未设置）")\n"
            + "大号备注名：\(env["BIG_ACCOUNT_NAME"] ?? "（未设置）")\n"
            + "在 weAgent 设置页填前两行即可。"
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(info, forType: .string)
        setFeedback("接入信息（含 token）已复制到剪贴板")
    }

    @objc func openConfig() {
        guard let dir = serverDir else { setFeedback("找不到 server 目录"); return }
        openInTextEdit(dir + "/.env")
        setFeedback("改完 .env 后需重启服务才生效")
    }
}

// MARK: - 状态栏

class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem!
    private var popover: NSPopover!
    private let mainVC = MainViewController()
    private lazy var windowVC = MainViewController()
    private var fallbackWindow: NSWindow?
    private var timer: Timer?

    private var autoStart: Bool {
        get { UserDefaults.standard.object(forKey: "wechatEchoAutoStart") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "wechatEchoAutoStart") }
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)

        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = statusItem.button {
            if let icon = NSImage(systemSymbolName: "bubble.left.and.bubble.right.fill",
                                  accessibilityDescription: "wechat-echo") {
                icon.size = NSSize(width: 18, height: 18)
                icon.isTemplate = true
                button.image = icon
            } else {
                button.title = "微"
            }
            button.font = NSFont.systemFont(ofSize: 12, weight: .medium)
            button.target = self
            button.action = #selector(togglePopover)
            button.sendAction(on: [.leftMouseUp, .rightMouseUp])
            button.toolTip = "wechat-echo（左键主面板 · 右键菜单）"
        }

        popover = NSPopover()
        popover.contentSize = NSSize(width: mainVC.panelWidth, height: mainVC.panelHeight)
        popover.behavior = .transient
        _ = mainVC.view                 // 先加载视图，避免首次刷新时状态行还没建好
        popover.contentViewController = mainVC

        mainVC.onRender = { [weak self] running, online, pending in
            self?.updateBadge(running: running, online: online, pending: pending)
        }
        windowVC.onRender = nil

        mainVC.refresh()
        timer = Timer.scheduledTimer(withTimeInterval: 3.0, repeats: true) { [weak self] _ in
            guard let self = self else { return }
            self.mainVC.refresh()
            if self.fallbackWindow?.isVisible == true { self.windowVC.refresh() }
        }

        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { [weak self] in
            self?.autoStartIfNeeded()
        }
        let forcePanel = ProcessInfo.processInfo.environment["WECHAT_ECHO_SHOW_PANEL"] == "1"
            || CommandLine.arguments.contains("--show-panel")
        if forcePanel {
            popover.behavior = .applicationDefined
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { [weak self] in
                guard let self = self, let button = self.statusItem.button else { return }
                self.popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
                NSApp.activate(ignoringOtherApps: true)
            }
        }

        // 首次启动主动弹一次独立窗口，避免刘海屏挡住状态栏图标时找不到入口；
        // 之后只在左键点击图标时弹面板。
        let key = "wechatEchoDidShowPanel"
        let firstLaunch = !UserDefaults.standard.bool(forKey: key)
        if !forcePanel && (firstLaunch || ProcessInfo.processInfo.environment["WECHAT_ECHO_SHOW_WINDOW"] == "1") {
            UserDefaults.standard.set(true, forKey: key)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { [weak self] in
                self?.showMainWindow()
            }
        }
    }

    private func autoStartIfNeeded() {
        guard autoStart, serverDir != nil else { return }
        PanelClient.shared.health { [weak self] running in
            if !running { self?.mainVC.startServer() }
        }
    }

    private func updateBadge(running: Bool, online: Bool, pending: Int) {
        guard let button = statusItem.button else { return }
        if !running {
            button.title = "·"
        } else if !online {
            button.title = "!"
        } else {
            button.title = pending > 0 ? "\(pending)" : ""
        }
        button.toolTip = "wechat-echo · 服务\(running ? "运行中" : "未启动") · "
            + "小号端\(online ? "在线" : "离线") · 待发 \(pending) 条"
    }

    @objc private func togglePopover() {
        guard let button = statusItem.button else { return }
        if NSApp.currentEvent?.type == .rightMouseUp {
            showMenu(under: button)
            return
        }
        if popover.isShown {
            popover.performClose(nil)
        } else {
            mainVC.refresh()
            popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
            NSApp.activate(ignoringOtherApps: true)
        }
    }

    private func showMenu(under button: NSStatusBarButton) {
        let menu = NSMenu()
        let panel = NSMenuItem(title: "打开独立窗口（刘海屏兜底）",
                               action: #selector(showMainWindow), keyEquivalent: "")
        panel.target = self
        menu.addItem(panel)

        let auto = NSMenuItem(title: "双击 App 自动启动服务：\(autoStart ? "已开启" : "已关闭")",
                              action: #selector(toggleAutoStart), keyEquivalent: "")
        auto.target = self
        menu.addItem(auto)

        let dir = NSMenuItem(title: "选择服务端目录…", action: #selector(selectServerDir),
                             keyEquivalent: "")
        dir.target = self
        menu.addItem(dir)

        let health = NSMenuItem(title: "在浏览器打开 /health", action: #selector(openHealth),
                                keyEquivalent: "")
        health.target = self
        menu.addItem(health)

        menu.addItem(NSMenuItem.separator())
        let quit = NSMenuItem(title: "退出面板（不会停止服务）", action: #selector(quitApp),
                              keyEquivalent: "q")
        quit.target = self
        menu.addItem(quit)
        menu.popUp(positioning: nil, at: NSPoint(x: 0, y: 0), in: button)
    }

    @objc private func showMainWindow() {
        if fallbackWindow == nil {
            let h = min(mainVC.panelHeight, (NSScreen.main?.visibleFrame.height ?? 900) - 80)
            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: mainVC.panelWidth, height: h),
                             styleMask: [.titled, .closable, .miniaturizable],
                             backing: .buffered, defer: false)
            w.title = "wechat-echo · 主面板"
            w.isReleasedWhenClosed = false
            _ = windowVC.view
            let doc = FlippedView(frame: NSRect(x: 0, y: 0, width: mainVC.panelWidth,
                                                height: mainVC.panelHeight))
            doc.addSubview(windowVC.view)
            let scroll = NSScrollView(frame: NSRect(x: 0, y: 0, width: mainVC.panelWidth, height: h))
            scroll.hasVerticalScroller = true
            scroll.drawsBackground = true
            scroll.backgroundColor = .windowBackgroundColor
            scroll.documentView = doc
            scroll.contentView.scroll(to: .zero)
            w.contentView = scroll
            w.center()
            fallbackWindow = w
        }
        windowVC.refresh()
        NSApp.activate(ignoringOtherApps: true)
        fallbackWindow?.makeKeyAndOrderFront(nil)
    }

    @objc private func toggleAutoStart() { autoStart = !autoStart }

    @objc private func selectServerDir() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.message = "选择 wechat-echo 的 server 目录（里面要有 app.py 和 .env）"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        guard fm.fileExists(atPath: url.path + "/app.py") else {
            let alert = NSAlert()
            alert.messageText = "这个目录里没有 app.py"
            alert.runModal()
            return
        }
        try? fm.createDirectory(atPath: appSupportDir, withIntermediateDirectories: true)
        try? url.path.write(toFile: serverDirConfig, atomically: true, encoding: .utf8)
        serverDir = url.path
        mainVC.refresh()
        windowVC.refresh()
    }

    @objc private func openHealth() {
        if let url = URL(string: baseURL() + "/health") { NSWorkspace.shared.open(url) }
    }

    @objc private func quitApp() { NSApp.terminate(nil) }

    func applicationShouldHandleReopen(_ sender: NSApplication,
                                       hasVisibleWindows flag: Bool) -> Bool {
        showMainWindow()
        return true
    }
}

let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.run()
