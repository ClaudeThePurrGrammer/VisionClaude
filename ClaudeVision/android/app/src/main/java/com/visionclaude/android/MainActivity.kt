package com.visionclaude.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.RecognitionListener
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

/**
 * VisionClaude for Android. Talks to the channel server's /ws endpoint,
 * the same protocol the iOS app uses:
 *   client -> server: {"id","text","source","image"?: base64 JPEG}
 *   server -> client: {"type":"status"|"reply"|"thinking", ...}
 */
class MainActivity : AppCompatActivity() {

    private val http = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private var socket: WebSocket? = null
    private var connected = false
    private var reconnectAttempts = 0
    private var manualDisconnect = false

    private var imageCapture: ImageCapture? = null
    private var tts: TextToSpeech? = null
    private var recognizer: SpeechRecognizer? = null
    private lateinit var glasses: GlassesStreamer

    // The Meta SDK needs BLUETOOTH_CONNECT granted at runtime before it is initialised.
    private var glassesSdkReady = false
    private var afterBluetoothGranted: (() -> Unit)? = null
    private val bluetoothPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            initGlassesSdk()
            afterBluetoothGranted?.invoke()
        } else {
            setStatus("Bluetooth permission is needed to talk to the glasses.")
        }
        afterBluetoothGranted = null
    }

    private fun initGlassesSdk() {
        if (glassesSdkReady) return
        glasses.initialize(applicationContext)
        glassesSdkReady = true
    }

    private fun withBluetooth(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        if (granted) {
            initGlassesSdk()
            action()
        } else {
            afterBluetoothGranted = action
            bluetoothPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private val glassesPermission = registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        result.onSuccess { status ->
            if (status == PermissionStatus.Granted) glasses.start()
            else setStatus("Glasses camera permission denied in Meta AI app.")
        }.onFailure { error, _ -> setStatus("Glasses permission error: ${error.description}") }
    }

    private lateinit var hostInput: EditText
    private lateinit var portInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var connectButton: Button
    private lateinit var statusText: TextView
    private lateinit var previewView: PreviewView
    private lateinit var transcript: TextView
    private lateinit var transcriptScroll: ScrollView
    private lateinit var messageInput: EditText
    private lateinit var autoFrameCheck: CheckBox

    private val autoFrameTick = object : Runnable {
        override fun run() {
            if (autoFrameCheck.isChecked && connected) captureFrame { jpeg ->
                if (jpeg != null) sendPayload("", jpeg)
            }
            mainHandler.postDelayed(this, 1000)
        }
    }

    private val cameraPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        if (result[Manifest.permission.CAMERA] == true) startCamera()
        else toast("Camera permission is needed to send frames.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(R.id.root)) { v, insets ->
            val i = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }
        bindViews()

        glasses = GlassesStreamer(onStatus = { runOnUiThread { setStatus(it) } })
        findViewById<Button>(R.id.registerGlassesButton).setOnClickListener {
            withBluetooth { glasses.requestRegistration(this) }
        }
        findViewById<Button>(R.id.startGlassesButton).setOnClickListener { startGlasses() }

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.language = Locale.getDefault()
            else toast("Text-to-speech is unavailable on this device.")
        }

        connectButton.setOnClickListener {
            if (connected || socket != null) disconnect() else connect()
        }
        findViewById<Button>(R.id.sendButton).setOnClickListener { send(withFrame = false) }
        findViewById<Button>(R.id.sendFrameButton).setOnClickListener { send(withFrame = true) }
        findViewById<Button>(R.id.speakButton).setOnClickListener { startListening() }
        messageInput.setOnEditorActionListener { _, _, _ ->
            send(withFrame = false)
            true
        }

        ensureCameraAndStart()
    }

    private fun startGlasses() {
        if (!connected) {
            toast("Connect to the channel first.")
            return
        }
        withBluetooth { checkGlassesPermissionAndStart() }
    }

    private fun checkGlassesPermissionAndStart() {
        lifecycleScope.launch {
            Wearables.checkPermissionStatus(Permission.CAMERA)
                .onSuccess { status ->
                    if (status == PermissionStatus.Granted) glasses.start()
                    else glassesPermission.launch(Permission.CAMERA)
                }
                .onFailure { error, _ -> setStatus("Glasses permission check failed: ${error.description}") }
        }
    }

    override fun onDestroy() {
        glasses.stop()
        disconnect()
        mainHandler.removeCallbacks(autoFrameTick)
        recognizer?.destroy()
        tts?.shutdown()
        cameraExecutor.shutdown()
        super.onDestroy()
    }

    private fun bindViews() {
        hostInput = findViewById(R.id.hostInput)
        portInput = findViewById(R.id.portInput)
        tokenInput = findViewById(R.id.tokenInput)
        connectButton = findViewById(R.id.connectButton)
        statusText = findViewById(R.id.statusText)
        previewView = findViewById(R.id.previewView)
        transcript = findViewById(R.id.transcript)
        transcriptScroll = findViewById(R.id.mainScroll)
        messageInput = findViewById(R.id.messageInput)
        autoFrameCheck = findViewById(R.id.autoFrameCheck)
    }

    // MARK: - Connection

    private fun connect() {
        val host = hostInput.text.toString().trim()
        val port = portInput.text.toString().trim().toIntOrNull()
        val token = tokenInput.text.toString().trim()
        if (host.isEmpty() || port == null) {
            toast("Enter the host and a numeric port.")
            return
        }
        manualDisconnect = false
        reconnectAttempts = 0
        openSocket(host, port, token)
        connectButton.text = "Disconnect"
        setStatus("Connecting to $host:$port...")
    }

    private fun openSocket(host: String, port: Int, token: String) {
        val builder = Request.Builder().url("ws://$host:$port/ws")
        if (token.isNotEmpty()) builder.header("Authorization", "Bearer $token")
        socket = http.newWebSocket(builder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                runOnUiThread { setStatus("Waiting for channel status...") }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runOnUiThread { handleServerMessage(text) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runOnUiThread { onSocketLost("Connection error: ${t.message}") }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                runOnUiThread { onSocketLost("Closed ($code)") }
            }
        })
        // Keep the host/port/token so reconnects reuse them.
        lastHost = host
        lastPort = port
        lastToken = token
    }

    private var lastHost = ""
    private var lastPort = 18790
    private var lastToken = ""

    private fun onSocketLost(reason: String) {
        socket = null
        connected = false
        if (manualDisconnect) return
        if (reconnectAttempts < 5) {
            reconnectAttempts++
            val delay = minOf(reconnectAttempts * 2000L, 10_000L)
            setStatus("$reason. Reconnecting in ${delay / 1000}s...")
            mainHandler.postDelayed({
                if (!manualDisconnect) openSocket(lastHost, lastPort, lastToken)
            }, delay)
        } else {
            setStatus("$reason. Giving up. Press Connect to retry.")
            connectButton.text = "Connect"
        }
    }

    private fun disconnect() {
        manualDisconnect = true
        socket?.close(1000, "bye")
        socket = null
        connected = false
        connectButton.text = "Connect"
        setStatus("Disconnected")
        autoFrameCheck.isChecked = false
        mainHandler.removeCallbacks(autoFrameTick)
    }

    private fun handleServerMessage(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (e: Exception) {
            return // ignore malformed frames rather than crash
        }
        when (json.optString("type")) {
            "status" -> if (json.optString("status") == "connected") {
                connected = true
                reconnectAttempts = 0
                setStatus("Connected")
                mainHandler.removeCallbacks(autoFrameTick)
                mainHandler.post(autoFrameTick)
            }
            "reply" -> {
                val text = json.optString("text")
                appendTranscript("Claude", text)
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply-${System.currentTimeMillis()}")
            }
            "thinking" -> setStatus("Thinking: ${json.optString("text").take(80)}")
        }
    }

    // MARK: - Sending

    private fun send(withFrame: Boolean) {
        val text = messageInput.text.toString().trim()
        if (withFrame) {
            captureFrame { jpeg ->
                if (jpeg == null) toast("Could not capture a frame.")
                else sendOrWarn(text.ifEmpty { "What do you see?" }, jpeg)
            }
        } else {
            if (text.isEmpty()) return
            sendOrWarn(text, null)
        }
        messageInput.setText("")
    }

    private fun sendOrWarn(text: String, jpeg: ByteArray?) {
        if (!connected) {
            toast("Not connected.")
            return
        }
        sendPayload(text, jpeg)
        appendTranscript("You", if (text.isEmpty()) "(frame)" else text)
    }

    private fun sendPayload(text: String, jpeg: ByteArray?) {
        val payload = JSONObject()
            .put("id", "android-${System.currentTimeMillis()}")
            .put("text", text)
            .put("source", "android")
        if (jpeg != null) payload.put("image", Base64.encodeToString(jpeg, Base64.NO_WRAP))
        val ok = socket?.send(payload.toString()) ?: false
        if (!ok) toast("Send failed.")
    }

    // MARK: - Camera

    private fun ensureCameraAndStart() {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        if (granted) startCamera()
        else cameraPermission.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setJpegQuality(85)
                    .build()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
                imageCapture = capture
            } catch (e: Exception) {
                toast("Camera failed to start: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun captureFrame(onJpeg: (ByteArray?) -> Unit) {
        // Prefer the glasses when they are streaming; otherwise use the phone camera.
        if (glasses.isReady) {
            glasses.capture { jpeg ->
                if (jpeg != null) {
                    val bmp = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                    val img = findViewById<android.widget.ImageView>(R.id.glassesPreview)
                    img.setImageBitmap(bmp)
                    img.visibility = View.VISIBLE
                    previewView.visibility = View.INVISIBLE
                }
                onJpeg(jpeg)
            }
            return
        }
        val capture = imageCapture
        if (capture == null) {
            onJpeg(null)
            return
        }
        capture.takePicture(cameraExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bytes = try {
                    val buffer = image.planes[0].buffer
                    ByteArray(buffer.remaining()).also { buffer.get(it) }
                } catch (e: Exception) {
                    null
                } finally {
                    image.close()
                }
                runOnUiThread { onJpeg(bytes) }
            }

            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { onJpeg(null) }
            }
        })
    }

    // MARK: - Voice input

    private fun startListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Speech recognition is not available on this device.")
            return
        }
        val sr = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { recognizer = it }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: android.os.Bundle?) {
                val spoken = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull().orEmpty()
                if (spoken.isNotEmpty()) {
                    // Voice requests usually refer to what the camera sees, so attach a frame.
                    captureFrame { jpeg -> sendOrWarn(spoken, jpeg) }
                }
            }

            override fun onError(error: Int) {
                setStatus("Voice input error ($error)")
            }

            override fun onReadyForSpeech(params: android.os.Bundle?) = setStatus("Listening...")
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(partialResults: android.os.Bundle?) {}
            override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
        })
        val intent = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            toast("Could not start listening: ${e.message}")
        }
    }

    // MARK: - UI helpers

    private fun appendTranscript(who: String, text: String) {
        transcript.append("$who: $text\n\n")
        transcriptScroll.post { transcriptScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun setStatus(text: String) {
        statusText.text = text
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }
}
