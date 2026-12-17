package com.camapp.webcam.webrtc

import android.content.Context
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer

/**
 * Custom WebRTC VideoCapturer backed by CameraX Preview + SurfaceTextureHelper.
 * Zero-copy GPU surface texture feeds directly into MediaCodec H.264 hardware encoder.
 */
class CameraXVideoCapturer(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    initialLens: String = "rear"
) : VideoCapturer {

    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var capturerObserver: CapturerObserver? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var previewSurface: Surface? = null

    @Volatile
    var currentLens: String = initialLens
        private set

    private var targetWidth = 1280
    private var targetHeight = 720
    private var targetFps = 30
    private var isRunning = false

    override fun initialize(
        surfaceTextureHelper: SurfaceTextureHelper,
        applicationContext: Context,
        capturerObserver: CapturerObserver
    ) {
        this.surfaceTextureHelper = surfaceTextureHelper
        this.capturerObserver = capturerObserver
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        targetWidth = width
        targetHeight = height
        targetFps = framerate
        isRunning = true

        val mainExecutor = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
                bindCameraOnMainThread()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to get CameraX ProcessCameraProvider", e)
                capturerObserver?.onCapturerStarted(false)
            }
        }, mainExecutor)
    }

    override fun stopCapture() {
        isRunning = false
        val mainExecutor = ContextCompat.getMainExecutor(context)
        mainExecutor.execute {
            try {
                cameraProvider?.unbindAll()
                surfaceTextureHelper?.stopListening()
                previewSurface?.release()
                previewSurface = null
                capturerObserver?.onCapturerStopped()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping CameraX capture", e)
            }
        }
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        targetWidth = width
        targetHeight = height
        targetFps = framerate
        if (isRunning) {
            ContextCompat.getMainExecutor(context).execute { bindCameraOnMainThread() }
        }
    }

    override fun dispose() {
        stopCapture()
    }

    override fun isScreencast(): Boolean = false

    fun switchLens(requested: String, onSwitched: (String) -> Unit) {
        currentLens = when (requested) {
            "front" -> "front"
            "rear" -> "rear"
            else -> if (currentLens == "rear") "front" else "rear"
        }
        if (isRunning) {
            ContextCompat.getMainExecutor(context).execute {
                bindCameraOnMainThread()
                onSwitched(currentLens)
            }
        } else {
            onSwitched(currentLens)
        }
    }

    private fun bindCameraOnMainThread() {
        val provider = cameraProvider ?: return
        val helper = surfaceTextureHelper ?: return
        if (!isRunning) return

        provider.unbindAll()

        val selector = if (currentLens == "front") {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }

        val resSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(targetWidth, targetHeight),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val preview = Preview.Builder()
            .setResolutionSelector(resSelector)
            .build()

        preview.setSurfaceProvider { request ->
            val resolution = request.resolution
            helper.setTextureSize(resolution.width, resolution.height)
            helper.stopListening()
            helper.startListening { frame ->
                capturerObserver?.onFrameCaptured(frame)
            }

            previewSurface?.release()
            val surface = Surface(helper.surfaceTexture)
            previewSurface = surface
            request.provideSurface(surface, ContextCompat.getMainExecutor(context)) {
                surface.release()
            }
        }

        try {
            provider.bindToLifecycle(lifecycleOwner, selector, preview)
            capturerObserver?.onCapturerStarted(true)
        } catch (e: Exception) {
            Log.e(TAG, "CameraX bindToLifecycle failed", e)
            capturerObserver?.onCapturerStarted(false)
        }
    }

    companion object {
        private const val TAG = "CamAppCameraX"
    }
}
