import Foundation
import Combine
import UIKit
import MWDATCore
import MWDATCamera

/// Ray-Ban Meta frame source, written for Meta Wearables DAT SDK 1.x.
///
/// SDK 1.x lifecycle (from Meta's CameraAccess sample):
/// 1. create a `DeviceSession` with `Wearables.shared.createSession(deviceSelector:)` and `start()` it
/// 2. when the session reaches `.started`, call `session.addCamera(config:)`
/// 3. listen to `camera.stream` (state, frames, errors) and call `stream.start()`
@MainActor
class RayBanManager: NSObject, ObservableObject, FrameSource {

    // MARK: - FrameSource Protocol

    @Published var latestFrame: Data?
    @Published var latestImage: UIImage?
    @Published private(set) var isRunning: Bool = false
    @Published private(set) var connectionStatus: FrameSourceStatus = .disconnected
    @Published var frameCount: Int = 0

    let sourceType: FrameSourceType = .rayBan

    // MARK: - State

    @Published var glassesName: String = "Not Connected"
    @Published var hasActiveDevice: Bool = false
    @Published var registrationState: String = "unregistered"
    @Published var isRegistered: Bool = false

    // DAT SDK 1.x
    private var deviceSession: DeviceSession?
    private var camera: MWDATCamera.Camera?
    private var deviceSelector: AutoDeviceSelector?
    private var sessionStateToken: AnyListenerToken?
    private var sessionErrorToken: AnyListenerToken?
    private var stateToken: AnyListenerToken?
    private var frameToken: AnyListenerToken?
    private var errorToken: AnyListenerToken?
    private var deviceMonitorTask: Task<Void, Never>?
    private var registrationTask: Task<Void, Never>?
    private var startTask: Task<Void, Never>?

    private var frameInterval: TimeInterval = 1.0
    private var jpegQuality: CGFloat = 0.5
    private var lastCaptureTime: Date = .distantPast

    // MARK: - Configuration

    func configure(frameInterval: TimeInterval = 1.0, jpegQuality: CGFloat = 0.5) {
        self.frameInterval = frameInterval
        self.jpegQuality = jpegQuality
    }

    // MARK: - Registration (MUST complete before streaming)

    func startMonitoringRegistration() {
        let wearables = Wearables.shared
        registrationTask = Task { @MainActor in
            for await state in wearables.registrationStateStream() {
                self.applyRegistrationState(state)
            }
        }
        applyRegistrationState(wearables.registrationState)
    }

    private func applyRegistrationState(_ state: RegistrationState) {
        switch state {
        case .registered:
            registrationState = "registered"
            isRegistered = true
            print("[RayBan] Registration complete")
        case .registering:
            registrationState = "registering"
            print("[RayBan] Registration in progress...")
        case .available, .unavailable:
            registrationState = "unregistered"
            isRegistered = false
            print("[RayBan] Not registered")
        @unknown default:
            break
        }
    }

    func register() async {
        guard !isRegistered else {
            print("[RayBan] Already registered")
            return
        }

        do {
            print("[RayBan] Starting registration with Meta AI...")
            connectionStatus = .connecting
            try await Wearables.shared.startRegistration()
        } catch {
            print("[RayBan] Registration error: \(error)")
            connectionStatus = .error("Registration failed: \(error.localizedDescription)")
        }
    }

    // MARK: - FrameSource Implementation

    func start() throws {
        guard !isRunning, deviceSession == nil, startTask == nil else { return }

        // Re-check registration state directly from SDK
        let currentState = Wearables.shared.registrationState
        if currentState == .registered {
            isRegistered = true
            registrationState = "registered"
        }

        guard isRegistered else {
            print("[RayBan] Not registered (state: \(currentState)) — starting registration first")
            connectionStatus = .error("Tap 'Connect Glasses' in Settings to register with Meta AI first")
            Task { await register() }
            return
        }

        connectionStatus = .connecting
        print("[RayBan] Starting device session...")

        let wearables = Wearables.shared
        let selector = AutoDeviceSelector(wearables: wearables)
        self.deviceSelector = selector

        // Monitor device availability
        deviceMonitorTask = Task { @MainActor in
            for await device in selector.activeDeviceStream() {
                self.hasActiveDevice = device != nil
                if device != nil {
                    self.glassesName = "Ray-Ban Meta"
                    print("[RayBan] Device active")
                } else {
                    self.glassesName = "No Device"
                    print("[RayBan] No active device")
                }
            }
        }

        // Camera permission first, then session (session -> camera -> stream)
        startTask = Task { @MainActor in
            defer { self.startTask = nil }
            guard await self.ensureCameraPermission() else { return }
            self.startDeviceSession(selector: selector)
        }
    }

    /// Checks camera permission; if missing, asks for it (this opens the Meta AI app).
    private func ensureCameraPermission() async -> Bool {
        let wearables = Wearables.shared
        do {
            print("[RayBan] Checking camera permission...")
            let status = try await wearables.checkPermissionStatus(.camera)
            print("[RayBan] Camera permission status: \(status)")
            if status == .granted { return true }

            print("[RayBan] Requesting camera permission (will open Meta AI)...")
            let result = try await wearables.requestPermission(.camera)
            print("[RayBan] Permission result: \(result)")
            if result == .granted { return true }

            print("[RayBan] Camera permission denied by user")
            connectionStatus = .error("Camera permission denied. Grant in Meta AI app.")
            return false
        } catch {
            // Same fallback as the original code: try anyway (Developer Mode may bypass it)
            print("[RayBan] Permission error: \(error) — trying to start anyway")
            return true
        }
    }

    /// Step 1: create and start the DeviceSession. The camera is added when it reaches `.started`.
    private func startDeviceSession(selector: AutoDeviceSelector) {
        do {
            let session = try Wearables.shared.createSession(deviceSelector: selector)
            deviceSession = session

            // Subscribe before start() so no state transition is missed
            sessionStateToken = session.statePublisher.listen { [weak self] (state: DeviceSessionState) in
                Task { @MainActor [weak self] in
                    self?.handleSessionState(state)
                }
            }
            sessionErrorToken = session.errorPublisher.listen { [weak self] (error: DeviceSessionError) in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let msg = error.localizedDescription
                    print("[RayBan] Session error: \(msg)")
                    self.connectionStatus = .error(msg)
                }
            }

            try session.start()
            print("[RayBan] Session start() called, state: \(session.state)")
        } catch {
            print("[RayBan] Could not start session: \(error)")
            connectionStatus = .error("Glasses session failed: \(error.localizedDescription)")
            clearSession()
        }
    }

    private func handleSessionState(_ state: DeviceSessionState) {
        print("[RayBan] Session state: \(state)")
        switch state {
        case .started:
            beginStream()
        case .starting, .paused, .stopping:
            if !isRunning { connectionStatus = .connecting }
        case .stopped:
            clearSession()
            isRunning = false
            connectionStatus = .disconnected
        case .idle:
            break
        }
    }

    /// Step 2: add the camera to the started session and start its stream.
    private func beginStream() {
        guard camera == nil, let session = deviceSession, session.state == .started else { return }

        // Stream at 30fps, high resolution, raw frames (decoded with makeUIImage)
        let config = StreamConfiguration(
            videoCodec: .raw,
            resolution: .high,
            frameRate: 30
        )

        do {
            guard let newCamera = try session.addCamera(config: config) else {
                connectionStatus = .error("Couldn't create the glasses camera. Try again.")
                return
            }
            camera = newCamera
            let stream = newCamera.stream

            // State changes
            stateToken = stream.statePublisher.listen { [weak self] (state: StreamState) in
                Task { @MainActor [weak self] in
                    self?.handleStreamState(state)
                }
            }

            // Video frames
            frameToken = stream.videoFramePublisher.listen { [weak self] (videoFrame: VideoFrame) in
                Task { @MainActor [weak self] in
                    guard let self else { return }

                    guard let uiImage = videoFrame.makeUIImage() else { return }

                    // Always update preview
                    self.latestImage = uiImage
                    self.frameCount += 1

                    // Throttle JPEG for Claude
                    let now = Date()
                    if now.timeIntervalSince(self.lastCaptureTime) >= self.frameInterval {
                        self.lastCaptureTime = now
                        if let jpegData = uiImage.jpegData(compressionQuality: self.jpegQuality) {
                            self.latestFrame = jpegData
                            print("[RayBan] Captured JPEG frame (\(jpegData.count) bytes)")
                        }
                    }
                }
            }

            // Errors (SDK 1.x errors carry their own description)
            errorToken = stream.errorPublisher.listen { [weak self] (error: StreamError) in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let msg = error.localizedDescription
                    print("[RayBan] Stream error: \(msg)")
                    self.connectionStatus = .error(msg)
                }
            }

            stream.start()
            print("[RayBan] Stream start() called")
        } catch {
            camera = nil
            print("[RayBan] addCamera error: \(error)")
            connectionStatus = .error("Glasses camera failed: \(error.localizedDescription)")
        }
    }

    private func handleStreamState(_ state: StreamState) {
        print("[RayBan] Stream state: \(state)")
        switch state {
        case .streaming:
            isRunning = true
            connectionStatus = .connected
        case .stopped:
            isRunning = false
            clearStream()
            if deviceSession == nil { connectionStatus = .disconnected }
        case .waitingForDevice, .starting, .stopping, .paused:
            connectionStatus = .connecting
        }
    }

    func stop() {
        startTask?.cancel()
        startTask = nil
        camera?.stop()
        deviceSession?.stop()
        clearStream()
        clearSession()
        deviceMonitorTask?.cancel()
        deviceMonitorTask = nil
        deviceSelector = nil
        isRunning = false
        connectionStatus = .disconnected
        latestFrame = nil
        latestImage = nil
        glassesName = "Not Connected"
        hasActiveDevice = false
    }

    func consumeFrame() -> Data? {
        return latestFrame
    }

    func cleanup() {
        stop()
        registrationTask?.cancel()
        registrationTask = nil
    }

    // MARK: - Teardown helpers

    private func clearStream() {
        stateToken = nil
        frameToken = nil
        errorToken = nil
        camera = nil
    }

    private func clearSession() {
        sessionStateToken = nil
        sessionErrorToken = nil
        deviceSession = nil
    }
}
