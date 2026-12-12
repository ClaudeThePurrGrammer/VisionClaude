package com.visionclaude.android

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.util.Log
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class GlassesStreamer(
    private val onStatus: (String) -> Unit,
) {
    private val tag = "GlassesStreamer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var session: DeviceSession? = null
    private var camera: Camera? = null
    private var captureJob: Job? = null
    private var lastError = ""

    @Volatile var isReady: Boolean = false
        private set

    fun initialize(context: Context) {
        Wearables.initialize(context).onFailure { error, _ ->
            Log.w(tag, "Wearables.initialize: ${error.description}")
        }
        scope.launch {
            try {
                Wearables.registrationState.collect { onStatus("Glasses registration: $it") }
            } catch (e: Exception) {
                onStatus("Registration status unavailable: ${e.message}")
            }
        }
    }

    fun requestRegistration(activity: Activity) {
        try {
            Wearables.startRegistration(activity)
        } catch (e: Exception) {
            onStatus("Registration failed: ${e.message}")
        }
    }

    fun start() {
        if (session != null) return
        try {
            Wearables.createSession(AutoDeviceSelector())
                .onSuccess { created ->
                    session = created
                    scope.launch { created.errors.collect { lastError = it.description; onStatus("Glasses error: ${it.description}") } }
                    scope.launch {
                        created.state.collect { state ->
                            when (state) {
                                DeviceSessionState.STARTED -> attachCamera(created)
                                DeviceSessionState.STOPPED -> {
                                    onStatus("Glasses disconnected. Last error: ${lastError.ifEmpty { "none" }}")
                                    cleanup()
                                }
                                else -> {}
                            }
                        }
                    }
                    onStatus("Connecting to glasses...")
                    created.start()
                }
                .onFailure { error, _ -> onStatus("Glasses session failed: ${error.description}") }
        } catch (e: Exception) {
            onStatus("Glasses session failed: ${e.message}")
        }
    }

    private fun attachCamera(created: DeviceSession) {
        if (camera != null) return
        created.addCamera(StreamConfiguration(videoQuality = VideoQuality.MEDIUM, frameRate = 24))
            .onSuccess { added ->
                camera = added
                val stream = added.stream
                stream.start().onFailure { error, _ -> onStatus("Stream start failed: ${error.description}") }
                captureJob = scope.launch {
                    stream.state.first { it == StreamState.STREAMING }
                    isReady = true
                    onStatus("Glasses ready")
                }
            }
            .onFailure { error, _ -> onStatus("Camera setup failed: ${error.description}") }
    }

    fun capture(onJpeg: (ByteArray?) -> Unit) {
        val stream = camera?.stream
        if (stream == null || !isReady) {
            onJpeg(null)
            return
        }
        scope.launch {
            stream.capturePhoto()
                .onSuccess { photo ->
                    scope.launch { onJpeg(withContext(Dispatchers.Default) { toJpeg(photo) }) }
                }
                .onFailure { error, _ ->
                    Log.w(tag, "capturePhoto: ${error.description}")
                    onJpeg(null)
                }
        }
    }

    fun stop() {
        captureJob?.cancel()
        try {
            camera?.stop()
            session?.stop()
        } catch (e: Exception) {
            Log.w(tag, "stop: ${e.message}")
        }
        cleanup()
        scope.cancel()
    }

    private fun cleanup() {
        isReady = false
        captureJob?.cancel()
        captureJob = null
        camera = null
        session = null
    }

    private fun toJpeg(photo: PhotoData): ByteArray? {
        val bitmap: Bitmap = when (photo) {
            is PhotoData.Bitmap -> photo.bitmap
            is PhotoData.HEIC -> decodeHeic(photo)
        } ?: return null
        return ByteArrayOutputStream().use { out ->
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)) out.toByteArray() else null
        }
    }

    private fun decodeHeic(photo: PhotoData.HEIC): Bitmap? {
        val buffer = photo.data.duplicate().apply { rewind() }
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val orientation = try {
            ByteArrayInputStream(bytes).use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bitmap
        }
        return try {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        } catch (e: OutOfMemoryError) {
            bitmap
        }
    }
}