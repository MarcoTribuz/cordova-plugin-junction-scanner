import UIKit
import AVFoundation
import CoreText

// CDVPlugin / CDVInvokedUrlCommand / CDVPluginResult resolved via the app's
// Cordova bridging header — do NOT `import Cordova` (project convention).

@objc(JunctionScanner) class JunctionScanner: CDVPlugin {

    private var pendingCallbackId: String?

    // MARK: - isAvailable

    @objc(isAvailable:)
    func isAvailable(command: CDVInvokedUrlCommand) {
        let available = AVCaptureDevice.default(for: .video) != nil
        let result = CDVPluginResult(status: CDVCommandStatus_OK, messageAs: available)
        self.commandDelegate.send(result, callbackId: command.callbackId)
    }

    // MARK: - scan

    @objc(scan:)
    func scan(command: CDVInvokedUrlCommand) {
        self.pendingCallbackId = command.callbackId

        let options = ScannerOptions(command.arguments ?? [])

        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            self.present(options)
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { granted in
                DispatchQueue.main.async {
                    granted ? self.present(options) : self.sendError("camera_permission_denied")
                }
            }
        default:
            self.sendError("camera_permission_denied")
        }
    }

    private func present(_ options: ScannerOptions) {
        DispatchQueue.main.async {
            let vc = ScannerViewController()
            vc.options  = options
            vc.onResult = { [weak self] text, format in self?.sendOk(text: text, format: format, cancelled: false) }
            vc.onCancel = { [weak self] action in self?.sendOk(text: "", format: "", cancelled: true, action: action) }
            vc.onError  = { [weak self] msg in self?.sendError(msg) }
            vc.modalPresentationStyle = .fullScreen
            vc.modalTransitionStyle = .crossDissolve
            self.viewController.present(vc, animated: true, completion: nil)
        }
    }

    // MARK: - Result helpers

    private func sendOk(text: String, format: String, cancelled: Bool, action: String = "") {
        guard let cbId = pendingCallbackId else { return }
        let payload: [String: Any] = ["text": text, "format": format, "cancelled": cancelled, "action": action]
        let result = CDVPluginResult(status: CDVCommandStatus_OK, messageAs: payload)
        self.commandDelegate.send(result, callbackId: cbId)
        pendingCallbackId = nil
    }

    private func sendError(_ message: String) {
        guard let cbId = pendingCallbackId else { return }
        let result = CDVPluginResult(status: CDVCommandStatus_ERROR, messageAs: message)
        self.commandDelegate.send(result, callbackId: cbId)
        pendingCallbackId = nil
    }
}

// MARK: - Options (same order as www/scanner.js)

struct ScannerOptions {
    var formatsCsv   = "QR_CODE,DATA_MATRIX"
    var startTorch   = false
    var useFront     = false
    var title        = ""
    var showScanLine = true
    var nfcLabel     = ""
    var closeLabel   = ""
    var torchLabel   = ""

    init(_ args: [Any] = []) {
        func value<T>(_ index: Int, _ fallback: T) -> T { args.count > index ? (args[index] as? T) ?? fallback : fallback }
        formatsCsv   = value(0, formatsCsv)
        startTorch   = value(1, startTorch)
        useFront     = value(2, useFront)
        title        = value(3, title)
        showScanLine = value(4, showScanLine)
        nfcLabel     = value(5, nfcLabel)
        closeLabel   = value(6, closeLabel)
        torchLabel   = value(7, torchLabel)
    }
}

// MARK: - ScannerViewController

class ScannerViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {

    var options = ScannerOptions()

    var onResult: ((String, String) -> Void)?
    var onCancel: ((String) -> Void)?
    var onError:  ((String) -> Void)?

    private let session = AVCaptureSession()
    private var previewLayer: AVCaptureVideoPreviewLayer!
    private var device: AVCaptureDevice?
    private var delivered = false
    private var rotationCoordinator: AnyObject?  // AVCaptureDevice.RotationCoordinator, iOS 17+
    private var rotationObservation: NSKeyValueObservation?

    /// The frozen picture stays this long, so that the reading is seen.
    private let holdAfterReading: TimeInterval = 0.42

    private let navy = UIColor(red: 11/255, green: 20/255, blue: 34/255, alpha: 1)  // #0B1422
    private let topShade = CAGradientLayer()
    private let bottomShade = CAGradientLayer()
    private let finder = ScannerFinderView()
    private let titleLabel = UILabel()
    private let controls = UIStackView()
    private var closeButton: ScannerButton!
    private var torchButton: ScannerButton!
    private var torchOn = false

    override var preferredStatusBarStyle: UIStatusBarStyle { .lightContent }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = navy
        setupSession()
        setupOverlay()
        setupControls()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        finder.startLine()
        if !session.isRunning {
            DispatchQueue.global(qos: .userInitiated).async { self.session.startRunning() }
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
        rotatePreviewWithInterface()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        view.layoutIfNeeded() // the shade reaches below the title, however long it is
        topShade.frame = CGRect(x: 0, y: 0, width: view.bounds.width, height: max(210, titleLabel.frame.maxY + 90))
        bottomShade.frame = CGRect(x: 0, y: view.bounds.height - 190, width: view.bounds.width, height: 190)
        CATransaction.commit()
        if !delivered { finder.center = finderCenter }
    }

    private var finderCenter: CGPoint { CGPoint(x: view.bounds.midX, y: view.bounds.height * 0.46) }

    // MARK: Session

    private func setupSession() {
        let position: AVCaptureDevice.Position = options.useFront ? .front : .back
        guard let cam = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position)
                ?? AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: cam) else {
            onError?("camera_unavailable"); dismissSelf(); return
        }
        device = cam

        if session.canAddInput(input) { session.addInput(input) }

        let metadataOutput = AVCaptureMetadataOutput()
        if session.canAddOutput(metadataOutput) {
            session.addOutput(metadataOutput)
            metadataOutput.setMetadataObjectsDelegate(self, queue: .main)
            metadataOutput.metadataObjectTypes = mapFormats(options.formatsCsv, available: metadataOutput.availableMetadataObjectTypes)
        } else {
            onError?("metadata_output_unavailable"); dismissSelf(); return
        }

        previewLayer = AVCaptureVideoPreviewLayer(session: session)
        previewLayer.videoGravity = .resizeAspectFill
        previewLayer.frame = view.bounds
        view.layer.addSublayer(previewLayer)
        followRotation(of: cam)

        torchOn = options.startTorch && cam.hasTorch
        if torchOn { setTorch(true) }
    }

    // MARK: Rotation (iPad: the preview is portrait unless told otherwise)

    /// iOS 17+: the system gives the angle, also after a half turn and in a resized iPad window.
    private func followRotation(of camera: AVCaptureDevice) {
        guard #available(iOS 17.0, *) else { return }
        let coordinator = AVCaptureDevice.RotationCoordinator(device: camera, previewLayer: previewLayer)
        rotationCoordinator = coordinator
        rotationObservation = coordinator.observe(\.videoRotationAngleForHorizonLevelPreview, options: [.initial, .new]) { [weak self] coordinator, _ in
            let angle = coordinator.videoRotationAngleForHorizonLevelPreview
            DispatchQueue.main.async {
                guard let connection = self?.previewLayer.connection, connection.isVideoRotationAngleSupported(angle) else { return }
                connection.videoRotationAngle = angle
            }
        }
    }

    /// Before iOS 17: same side as the interface.
    private func rotatePreviewWithInterface() {
        if #available(iOS 17.0, *) { return }
        guard let connection = previewLayer?.connection, connection.isVideoOrientationSupported,
              let side = view.window?.windowScene?.interfaceOrientation,
              let orientation = AVCaptureVideoOrientation(rawValue: side.rawValue) else { return }
        connection.videoOrientation = orientation
    }

    private func mapFormats(_ csv: String, available: [AVMetadataObject.ObjectType]) -> [AVMetadataObject.ObjectType] {
        let lookup: [String: AVMetadataObject.ObjectType] = [
            "QR_CODE": .qr, "DATA_MATRIX": .dataMatrix, "EAN_13": .ean13, "EAN_8": .ean8,
            "CODE_128": .code128, "CODE_39": .code39, "CODE_93": .code93, "ITF": .itf14,
            "UPC_E": .upce, "PDF_417": .pdf417, "AZTEC": .aztec,
            "CODABAR": .init(rawValue: "org.iso.Codabar")
        ]
        var wanted: [AVMetadataObject.ObjectType] = []
        for token in csv.split(separator: ",") {
            let key = token.trimmingCharacters(in: .whitespaces).uppercased()
            if key == "UPC_A" { wanted.append(.ean13); continue }
            if let t = lookup[key] { wanted.append(t) }
        }
        let filtered = wanted.filter { available.contains($0) }
        return filtered.isEmpty ? available : Array(Set(filtered))
    }

    // MARK: Overlay

    /// Darker top and bottom edges keep the title and the buttons readable over a bright picture.
    private func setupOverlay() {
        topShade.colors = [navy.withAlphaComponent(0.72).cgColor, navy.withAlphaComponent(0).cgColor]
        bottomShade.colors = topShade.colors?.reversed()
        view.layer.addSublayer(topShade)
        view.layer.addSublayer(bottomShade)

        finder.hasLine = options.showScanLine
        view.addSubview(finder)
        NotificationCenter.default.addObserver(self, selector: #selector(appIsBack), name: UIApplication.didBecomeActiveNotification, object: nil)
    }

    /// The system drops running animations and the torch while the app is away.
    @objc private func appIsBack() {
        guard !delivered else { return }
        finder.startLine()
        if torchOn { setTorch(true) }
    }

    // MARK: Controls

    private func setupControls() {
        // The app has its own language: the side comes from the text, not from the phone.
        let direction: UISemanticContentAttribute = ScannerText.isRightToLeft(options.title) ? .forceRightToLeft : .forceLeftToRight
        view.semanticContentAttribute = direction

        titleLabel.text = options.title
        titleLabel.font = ScannerText.font(size: 30, max: 42, style: .title1)
        titleLabel.textColor = .white
        titleLabel.layer.addSoftShadow()
        titleLabel.numberOfLines = 3
        titleLabel.adjustsFontSizeToFitWidth = true
        titleLabel.minimumScaleFactor = 0.6
        titleLabel.textAlignment = direction == .forceRightToLeft ? .right : .left
        titleLabel.accessibilityTraits = .header
        titleLabel.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(titleLabel)

        closeButton = ScannerButton(icon: .close, label: options.closeLabel)
        closeButton.addTarget(self, action: #selector(closeTapped), for: .touchUpInside)
        view.addSubview(closeButton)

        torchButton = ScannerButton(icon: .torch, label: options.torchLabel)
        torchButton.addTarget(self, action: #selector(torchTapped), for: .touchUpInside)
        torchButton.isSelected = torchOn
        torchButton.isHidden = !(device?.hasTorch ?? false)
        controls.addArrangedSubview(torchButton)
        if !options.nfcLabel.isEmpty {
            let nfc = ScannerButton(icon: .nfc, label: options.nfcLabel, showsLabel: true)
            nfc.addTarget(self, action: #selector(nfcTapped), for: .touchUpInside)
            controls.addArrangedSubview(nfc)
        }
        controls.spacing = 12
        controls.alignment = .center
        controls.semanticContentAttribute = direction
        controls.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(controls)

        let g = view.safeAreaLayoutGuide
        NSLayoutConstraint.activate([
            titleLabel.topAnchor.constraint(equalTo: g.topAnchor, constant: 14),
            titleLabel.leadingAnchor.constraint(equalTo: g.leadingAnchor, constant: 20),
            titleLabel.trailingAnchor.constraint(lessThanOrEqualTo: closeButton.leadingAnchor, constant: -16),
            titleLabel.widthAnchor.constraint(lessThanOrEqualToConstant: 560),

            closeButton.topAnchor.constraint(equalTo: g.topAnchor, constant: 6),
            closeButton.trailingAnchor.constraint(equalTo: g.trailingAnchor, constant: -14),

            controls.centerXAnchor.constraint(equalTo: g.centerXAnchor),
            controls.leadingAnchor.constraint(greaterThanOrEqualTo: g.leadingAnchor, constant: 16),
            controls.bottomAnchor.constraint(equalTo: g.bottomAnchor, constant: -22),
        ])
    }

    @objc private func closeTapped() { leave(action: "") }

    /// The caller starts the NFC reading once this screen is gone.
    @objc private func nfcTapped() { leave(action: "nfc") }

    private func leave(action: String) {
        guard !delivered else { return }
        delivered = true
        stopSession()
        dismiss(animated: true) { [weak self] in self?.onCancel?(action) }
    }

    override func accessibilityPerformEscape() -> Bool {
        closeTapped()
        return true
    }

    @objc private func torchTapped() {
        guard let d = device, d.hasTorch else { return }
        torchOn.toggle()
        setTorch(torchOn)
        torchButton.isSelected = torchOn
    }

    private func setTorch(_ on: Bool) {
        guard let d = device, d.hasTorch else { return }
        try? d.lockForConfiguration()
        d.torchMode = on ? .on : .off
        d.unlockForConfiguration()
    }

    // MARK: Metadata delegate

    func metadataOutput(_ output: AVCaptureMetadataOutput,
                        didOutput metadataObjects: [AVMetadataObject],
                        from connection: AVCaptureConnection) {
        guard !delivered,
              let obj = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
              let value = obj.stringValue, !value.isEmpty else { return }
        delivered = true
        previewLayer.connection?.isEnabled = false // keeps the last picture on screen
        stopSession()
        let format = formatName(obj.type)
        showReading(at: previewLayer.transformedMetadataObject(for: obj)?.bounds)
        DispatchQueue.main.asyncAfter(deadline: .now() + holdAfterReading) { [weak self] in
            self?.dismiss(animated: true) { self?.onResult?(value, format) }
        }
    }

    /// Read: one tap of the phone, the corners close on the code, everything else leaves.
    private func showReading(at code: CGRect?) {
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        finder.close(on: code ?? finder.frame.insetBy(dx: 52, dy: 52))
        view.isUserInteractionEnabled = false
        UIView.animate(withDuration: 0.15) {
            [self.titleLabel, self.closeButton, self.controls].forEach { $0?.alpha = 0 }
        }
    }

    private func formatName(_ type: AVMetadataObject.ObjectType) -> String {
        switch type {
        case .qr: return "QR_CODE"
        case .dataMatrix: return "DATA_MATRIX"
        case .ean13: return "EAN_13"
        case .ean8: return "EAN_8"
        case .code128: return "CODE_128"
        case .code39: return "CODE_39"
        case .code93: return "CODE_93"
        case .itf14: return "ITF"
        case .upce: return "UPC_E"
        case .pdf417: return "PDF_417"
        case .aztec: return "AZTEC"
        default: return "UNKNOWN"
        }
    }

    // MARK: Teardown

    private func stopSession() {
        if session.isRunning {
            DispatchQueue.global(qos: .userInitiated).async { self.session.stopRunning() }
        }
    }

    private func dismissSelf() {
        DispatchQueue.main.async { self.dismiss(animated: true, completion: nil) }
    }
}

// MARK: - Finder

/// Four white corners and a moving line: same drawing as ScanFinder.vue on the app's Home.
class ScannerFinderView: UIView {

    static let side: CGFloat = 250
    var hasLine = true
    private let line = CALayer()

    init() {
        super.init(frame: CGRect(x: 0, y: 0, width: Self.side, height: Self.side))
        isUserInteractionEnabled = false

        let corners = CAShapeLayer()
        corners.path = Self.cornersPath(in: bounds).cgPath
        corners.strokeColor = UIColor.white.cgColor
        corners.fillColor = UIColor.clear.cgColor
        corners.lineWidth = 4
        layer.addSublayer(corners)

        line.backgroundColor = UIColor.white.cgColor
        line.cornerRadius = 1.5
        line.frame = CGRect(x: 10, y: Self.side * 0.12, width: Self.side - 20, height: 3)
        layer.addSublayer(line)
        layer.addSoftShadow()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    /// With "reduce motion" the line stays still.
    func startLine() {
        line.isHidden = !hasLine
        line.removeAnimation(forKey: "sweep")
        guard hasLine, !UIAccessibility.isReduceMotionEnabled else { return }
        let sweep = CABasicAnimation(keyPath: "position.y")
        sweep.fromValue = Self.side * 0.12
        sweep.toValue = Self.side * 0.87
        sweep.duration = 1.5
        sweep.autoreverses = true
        sweep.repeatCount = .infinity
        sweep.timingFunction = CAMediaTimingFunction(controlPoints: 0.45, 0, 0.55, 1)
        line.add(sweep, forKey: "sweep")
    }

    func close(on code: CGRect) {
        line.isHidden = true
        let scale = min(max((max(code.width, code.height) + 32) / Self.side, 0.35), 1.4)
        let move = {
            self.center = CGPoint(x: code.midX, y: code.midY)
            self.transform = CGAffineTransform(scaleX: scale, y: scale)
        }
        if UIAccessibility.isReduceMotionEnabled { move(); return }
        UIView.animate(withDuration: 0.32, delay: 0, usingSpringWithDamping: 0.7, initialSpringVelocity: 0, animations: move)
    }

    private static func cornersPath(in rect: CGRect) -> UIBezierPath {
        let length: CGFloat = 44, radius: CGFloat = 18
        let r = rect.insetBy(dx: 2, dy: 2)
        let path = UIBezierPath()
        for (x, y, dx, dy) in [(r.minX, r.minY, 1, 1), (r.maxX, r.minY, -1, 1), (r.maxX, r.maxY, -1, -1), (r.minX, r.maxY, 1, -1)] as [(CGFloat, CGFloat, CGFloat, CGFloat)] {
            path.move(to: CGPoint(x: x, y: y + dy * length))
            path.addLine(to: CGPoint(x: x, y: y + dy * radius))
            path.addQuadCurve(to: CGPoint(x: x + dx * radius, y: y), controlPoint: CGPoint(x: x, y: y))
            path.addLine(to: CGPoint(x: x + dx * length, y: y))
        }
        return path
    }
}

// MARK: - Buttons

/// Dark glass, 48 pt high. Selected (torch on): white with a dark icon.
class ScannerButton: UIControl {

    enum Icon { case close, torch, nfc }

    private let glass = UIVisualEffectView(effect: UIBlurEffect(style: .systemThinMaterialDark))
    private let icon: UIImageView
    private let text = UILabel()

    init(icon kind: Icon, label: String, showsLabel: Bool = false) {
        icon = UIImageView(image: Self.draw(kind))
        super.init(frame: .zero)
        translatesAutoresizingMaskIntoConstraints = false
        isAccessibilityElement = true
        accessibilityLabel = label
        accessibilityTraits = .button
        layer.cornerRadius = 24
        layer.borderWidth = 1
        layer.borderColor = UIColor(white: 1, alpha: 0.22).cgColor
        clipsToBounds = true

        text.text = showsLabel ? label : nil
        text.isHidden = !showsLabel
        text.font = ScannerText.font(size: 16, max: 24, style: .body)
        let row = UIStackView(arrangedSubviews: [icon, text])
        row.spacing = 8
        row.alignment = .center
        icon.setContentHuggingPriority(.required, for: .horizontal)
        icon.setContentCompressionResistancePriority(.required, for: .horizontal)
        for part in [glass, row] as [UIView] {
            part.isUserInteractionEnabled = false
            part.translatesAutoresizingMaskIntoConstraints = false
            addSubview(part)
        }
        let side: CGFloat = showsLabel ? 18 : 12
        NSLayoutConstraint.activate([
            heightAnchor.constraint(equalToConstant: 48),
            glass.topAnchor.constraint(equalTo: topAnchor), glass.bottomAnchor.constraint(equalTo: bottomAnchor),
            glass.leadingAnchor.constraint(equalTo: leadingAnchor), glass.trailingAnchor.constraint(equalTo: trailingAnchor),
            row.leadingAnchor.constraint(equalTo: leadingAnchor, constant: side),
            row.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -side),
            row.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
        paint()
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    override var isSelected: Bool { didSet { paint() } }

    override var isHighlighted: Bool {
        didSet {
            UIView.animate(withDuration: 0.1) { self.transform = self.isHighlighted ? CGAffineTransform(scaleX: 1.06, y: 1.06) : .identity }
        }
    }

    private func paint() {
        let ink = isSelected ? UIColor(red: 11/255, green: 20/255, blue: 34/255, alpha: 1) : .white
        backgroundColor = isSelected ? .white : .clear
        glass.isHidden = isSelected
        icon.tintColor = ink
        text.textColor = ink
        accessibilityTraits = isSelected ? [.button, .selected] : .button
    }

    /// Same drawings as components/ui/icons.js in the app, on a 24 pt grid.
    private static func draw(_ kind: Icon) -> UIImage {
        UIGraphicsImageRenderer(size: CGSize(width: 24, height: 24)).image { _ in
            let path = UIBezierPath()
            func line(_ points: [(CGFloat, CGFloat)]) {
                for (i, p) in points.enumerated() {
                    i == 0 ? path.move(to: CGPoint(x: p.0, y: p.1)) : path.addLine(to: CGPoint(x: p.0, y: p.1))
                }
            }
            switch kind {
            case .close:
                line([(6, 6), (18, 18)]); line([(18, 6), (6, 18)])
            case .torch:
                line([(13, 2), (4, 14), (11, 14), (10, 22), (19, 10), (12, 10)]); path.close()
            case .nfc:
                for (x, top, bottom, bulge) in [(6, 8.3, 15.7, 2.1), (9.5, 6.2, 17.8, 3.3), (13, 4.1, 19.9, 4.2), (16.5, 2, 22, 5.1)] as [(CGFloat, CGFloat, CGFloat, CGFloat)] {
                    path.move(to: CGPoint(x: x, y: top))
                    path.addQuadCurve(to: CGPoint(x: x, y: bottom), controlPoint: CGPoint(x: x + bulge, y: 12))
                }
            }
            path.lineWidth = kind == .nfc ? 1.8 : 2
            path.lineCapStyle = .round
            path.lineJoinStyle = .round
            path.stroke()
        }.withRenderingMode(.alwaysTemplate)
    }
}

private extension CALayer {
    /// Keeps white shapes visible over a white product.
    func addSoftShadow() {
        shadowColor = UIColor.black.cgColor
        shadowOpacity = 0.75
        shadowRadius = 4
        shadowOffset = .zero
    }
}

// MARK: - Text

enum ScannerText {

    /// Hanken Grotesk ExtraBold, shipped with the plugin. Letters it lacks come from the system font.
    private static let fontName: String? = {
        guard let url = Bundle.main.url(forResource: "hanken_grotesk_extrabold", withExtension: "ttf") else { return nil }
        CTFontManagerRegisterFontsForURL(url as CFURL, .process, nil)
        let found = CTFontManagerCreateFontDescriptorsFromURL(url as CFURL) as? [CTFontDescriptor]
        return found?.first.flatMap { CTFontDescriptorCopyAttribute($0, kCTFontNameAttribute) as? String }
    }()

    static func font(size: CGFloat, max: CGFloat, style: UIFont.TextStyle) -> UIFont {
        let base = fontName.flatMap { UIFont(name: $0, size: size) } ?? .systemFont(ofSize: size, weight: .heavy)
        return UIFontMetrics(forTextStyle: style).scaledFont(for: base, maximumPointSize: max)
    }

    static func isRightToLeft(_ text: String) -> Bool {
        text.unicodeScalars.first { $0.properties.isAlphabetic }.map { (0x0590...0x08FF).contains($0.value) } ?? false
    }
}
