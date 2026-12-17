package com.camapp.webcam.ui

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.camapp.webcam.databinding.ActivityMainBinding
import com.camapp.webcam.service.CameraStreamService
import com.camapp.webcam.service.PendingStreamPrompt
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var streamService: CameraStreamService? = null
    private var bound = false
    private var activePromptDialog: AlertDialog? = null
    private var lastPromptId: String? = null
    private var idlePreviewProvider: ProcessCameraProvider? = null

    private val qrLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val raw = result.data?.getStringExtra(QrScanActivity.EXTRA_QR_JSON) ?: return@registerForActivityResult
        streamService?.pairWithQr(raw)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) {
            startAndBindCameraService()
            bindIdlePreview("rear")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as CameraStreamService.LocalBinder).getService()
            streamService = svc
            bound = true
            observeService(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            streamService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.switchAllowLaptop.setOnCheckedChangeListener { _, isChecked ->
            streamService?.setAllowLaptopAccess(isChecked)
        }

        binding.btnSwitchCamera.setOnClickListener {
            streamService?.switchCamera("toggle")
        }

        binding.btnStopStream.setOnClickListener {
            streamService?.stopStreaming()
        }

        binding.btnScanQr.setOnClickListener {
            qrLauncher.launch(Intent(this, QrScanActivity::class.java))
        }

        ensurePermissionsAndStart()
    }

    override fun onDestroy() {
        activePromptDialog?.dismiss()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startAndBindCameraService()
            bindIdlePreview("rear")
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startAndBindCameraService() {
        val intent = Intent(this, CameraStreamService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    private fun observeService(svc: CameraStreamService) {
        lifecycleScope.launch {
            svc.uiState.collect { state ->
                binding.tvStatus.text = state.statusText
                binding.tvPreviewOverlay.text =
                    "${state.lens.replaceFirstChar { it.uppercase() }} Camera · ${if (state.streaming) "Streaming H.264" else "Standby"}"

                if (binding.switchAllowLaptop.isChecked != state.allowLaptopAccess) {
                    binding.switchAllowLaptop.isChecked = state.allowLaptopAccess
                }

                binding.btnStopStream.isEnabled = state.streaming

                // Release local CameraX PreviewView when WebRTC CameraXVideoCapturer takes the camera
                if (state.streaming) {
                    idlePreviewProvider?.unbindAll()
                } else {
                    bindIdlePreview(state.lens)
                }

                if (state.pairedDesktops.isEmpty()) {
                    binding.tvPairedDesktops.text =
                        "No desktop paired yet. Scan the QR code shown in CamApp Desktop."
                } else {
                    binding.tvPairedDesktops.text = state.pairedDesktops.joinToString("\n") {
                        "• ${it.desktopName} (FP ${it.fingerprint.take(12)})"
                    }
                }

                if (state.pendingPrompt != null && state.pendingPrompt.requestId != lastPromptId) {
                    showAccessPromptDialog(state.pendingPrompt)
                }
            }
        }
    }

    private fun showAccessPromptDialog(prompt: PendingStreamPrompt) {
        lastPromptId = prompt.requestId
        activePromptDialog?.dismiss()
        activePromptDialog = AlertDialog.Builder(this)
            .setTitle("Allow Laptop Camera Access?")
            .setMessage(
                "${prompt.desktopName} (Key ${prompt.fingerprint.take(12)}) is requesting to stream your camera.\n\nNo video frames have been sent."
            )
            .setCancelable(false)
            .setPositiveButton("Allow") { _, _ ->
                streamService?.resolveAccessPrompt(true)
            }
            .setNegativeButton("Deny") { _, _ ->
                streamService?.resolveAccessPrompt(false)
            }
            .show()
    }

    private fun bindIdlePreview(lens: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            if (streamService?.uiState?.value?.streaming == true) return@addListener
            val provider = future.get()
            idlePreviewProvider = provider
            provider.unbindAll()
            val selector = if (lens == "front") {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }
            val preview = Preview.Builder().build().apply {
                surfaceProvider = binding.localPreviewView.surfaceProvider
            }
            try {
                provider.bindToLifecycle(this, selector, preview)
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }
}
