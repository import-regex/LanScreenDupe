package com.example.lanscreendupe

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import java.net.InetAddress
import java.net.Inet4Address
import java.net.NetworkInterface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlin.text.toLongOrNull

class MainActivity : AppCompatActivity() {
    var statusTextView: TextView? = null
    var bitrateEdit: EditText? = null
    var bitrateToggleGroup: MaterialButtonToggleGroup? = null
    var fpsEdit: EditText? = null
    var fpsToggleGroup: MaterialButtonToggleGroup? = null
    var qualityText: TextView? = null
    var videoMode: String = "OFF"
    private var pendingVideoMode: String = "OFF"
    var audioMode: String = "OFF"
    private var pendingAudioMode: String = "OFF"
    var durationEdit: EditText? = null
    var durationToggleGroup: MaterialButtonToggleGroup? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val isReady = intent.getBooleanExtra("is_ready", false)
            val btn = findViewById<MaterialButton>(R.id.btnAccessibility) ?: return
            btn.strokeColor = ColorStateList.valueOf(if (isReady) 0xFF50FF50.toInt() else 0xFFFF3055.toInt())
            btn.text = if (isReady) "Remote Control Active" else "Grant Remote Control Permission"
            MediaCaptureService.rcsOn=isReady
        }
    }

    private val audioPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissions ->
        if (permissions[Manifest.permission.RECORD_AUDIO] == true) {
            audioMode = pendingAudioMode
            MediaCaptureService.activeAudioMode = pendingAudioMode
            ensureServerStarted()
        } else {
            statusTextView?.text = "Microphone permission required for audio!"
            findViewById<MaterialButtonToggleGroup>(R.id.audioToggleGroup)?.check(R.id.btnAudioOff)
        }
    }
/*Dev notes on camera capture. Most devices severely limit the settings you can apply on the camera capture.
 Theoretically there are APIs to pick sensors, adjust camera settings during capture and so on, but you're lucky to even get digital camera zoom working on most devices.
This is why even though this app's purpose was for photography it was first made for screen sharing and direct camera capture was added on last.*/
    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            videoMode = pendingVideoMode
            MediaCaptureService.useCameraCapture = true
            MediaCaptureService.activeVideoMode = pendingVideoMode
            MediaCaptureService.projectionData = null
            findViewById<android.view.View>(R.id.cameraZoomContainer)?.visibility = android.view.View.VISIBLE
            ensureServerStarted()
        } else {
            statusTextView?.text = "Camera permission denied!"
            findViewById<MaterialButtonToggleGroup>(R.id.videoToggleGroup)?.check(R.id.btnVideoOff)
        }
    }

    private val screenCapturePermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            videoMode = "SCR"
            MediaCaptureService.useCameraCapture = false
            MediaCaptureService.activeVideoMode = "SCR"
            MediaCaptureService.projectionData = result.data
            findViewById<android.view.View>(R.id.cameraZoomContainer)?.visibility = android.view.View.GONE
            startCaptureService()
        } else {
            statusTextView?.text = "Screen capture permission denied!"
            findViewById<MaterialButtonToggleGroup>(R.id.videoToggleGroup)?.check(R.id.btnVideoOff)
        }
    }

    private fun ensureServerStarted() {
        if (MediaCaptureService.instance == null) {
            startCaptureService()
        }
    }

    private fun startCaptureService() {
        val serviceIntent = Intent(this, MediaCaptureService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }

        val ip = getLocalIpAddress()
        if (ip == null) {
            statusTextView?.text = "You need a valid wireless connection! http://localhost:8080/info for details."
        } else {
            statusTextView?.text = "Ready! Visit http://${ip}:8080\nOr http://${ip}:8080/info for more info"
        }
    }

    private fun getLocalIpAddress(): String? = try {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val cellularAddrs = mutableSetOf<InetAddress>()

        // 1. Identify Cellular IPs in case the user forgot 4g ON - prevents accidental use of cell towers as a router.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            cm.activeNetwork?.let { network ->
                if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) {
                    cm.getLinkProperties(network)?.linkAddresses?.forEach { cellularAddrs.add(it.address) }
                }
            }
        } else {
            cm.allNetworks.forEach { network ->
                if (cm.getNetworkInfo(network)?.type == ConnectivityManager.TYPE_MOBILE) {
                    cm.getLinkProperties(network)?.linkAddresses?.forEach { cellularAddrs.add(it.address) }
                }
            }
        }

        // 2. Hardware Scan: Return first non-cellular, non-loopback IPv4
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .filterNot { addr -> cellularAddrs.any { it == addr } }
            .mapNotNull { it.hostAddress }
            .firstOrNull()
    } catch (_: Exception) { null }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setupSettingsListeners()

        ContextCompat.registerReceiver(
            this, statusReceiver, IntentFilter("com.example.lanscreendupe.FROM_RCS"),
            "com.example.lanscreendupe.RCS_CONTROL", null,
            ContextCompat.RECEIVER_EXPORTED
        )

        updateAccessibilityButton()

        if (savedInstanceState == null) {
            statusTextView?.text = "Select a video or audio mode to start..."

            //The swipe duration field is a workaround for older API levels, where detailed swipe motions only execute fully pre-defined paths and time durations.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.N) {
                findViewById<android.view.View>(R.id.SwipeDurationContainer)?.visibility = android.view.View.GONE
            }
            //There were plans to implement system audio capture, but I couldn't make it work. The existing option for microphone capture with no echo cancellation is close enough
            //if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) { findViewById<android.view.View>(R.id.btnAudioSpk)?.visibility = android.view.View.GONE }
        }
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityButton()
    }

    override fun onPause() {
        super.onPause()
    }
    private fun setSwipeDuration(value: Long){
        // According to the IDE you can "RemoteControlService.swipeDuration = value", but it doesn't actually work for a service that is a separate process
        MediaCaptureService.sendRCSCommand(this, "set_swipe_duration", value.toFloat(), 0f)
    }
    private fun updateAccessibilityButton() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            MediaCaptureService.sendRCSCommand(this, "get_status")
        } else {
            findViewById<MaterialButton>(R.id.btnAccessibility)?.apply {
                text = "Remote taps require Android 7+"
                isEnabled = false
            }
        }
    }

    private fun setupSettingsListeners() {
        statusTextView = findViewById(R.id.statusText)
        bitrateEdit = findViewById(R.id.customBitrate)
        bitrateToggleGroup = findViewById(R.id.bitrateToggleGroup)
        qualityText = findViewById(R.id.qualityDenominator)
        fpsEdit = findViewById(R.id.customFps)
        fpsToggleGroup = findViewById(R.id.fpsToggleGroup)
        durationEdit = findViewById(R.id.SwipeDurationInput)
        durationToggleGroup = findViewById(R.id.SwipeDurationToggleGroup)

        bitrateEdit?.doAfterTextChanged {
            val value = it?.toString()?.toIntOrNull() ?: 5
            MediaCaptureService.activeBitrateMbps = value
        }
        fpsEdit?.doAfterTextChanged {
            val value = it?.toString()?.toIntOrNull() ?: 16
            MediaCaptureService.activeFps = value
        }

        durationEdit?.doAfterTextChanged {
            val value = it?.toString()?.toLongOrNull() ?: 300L
            // According to the IDE you can "RemoteControlService.swipeDuration = value", but it doesn't actually work for a service that is a separate process
            setSwipeDuration(value)
        }

        bitrateToggleGroup?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val value = when (checkedId) {
                    R.id.btnBitrate1 -> "1"
                    R.id.btnBitrate2 -> "2"
                    R.id.btnBitrate5 -> "5"
                    R.id.btnBitrate16 -> "16"
                    R.id.btnBitrate32 -> "32"
                    else -> "" //intentionally invalid value
                }
                if (value.isNotEmpty()) { //only apply if value is valid
                    //the "" + isNotEmpty() procedure affirms values are set if ui is properly functioning
                    bitrateEdit?.setText(value)
                    MediaCaptureService.activeBitrateMbps = value.toIntOrNull() ?: 5
                }
            }
        }

        fpsToggleGroup?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val value = when (checkedId) {
                    R.id.btnFps8 -> "8"
                    R.id.btnFps16 -> "16"
                    R.id.btnFps20 -> "20"
                    R.id.btnFps30 -> "30"
                    R.id.btnFps60 -> "60"
                    else -> ""
                }
                if (value.isNotEmpty()) {
                    fpsEdit?.setText(value)
                    MediaCaptureService.activeFps = value.toIntOrNull() ?: 16
                }
            }
        }

        findViewById<MaterialButtonToggleGroup>(R.id.qualityToggleGroup).addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val value = when (checkedId) {
                    R.id.btnQual100 -> "1"
                    R.id.btnQual67 -> "1.5"
                    R.id.btnQual50 -> "2"
                    R.id.btnQual25 -> "4"
                    R.id.btnQual13 -> "8"
                    else -> ""
                }
                if (value.isNotEmpty()) {
                    qualityText?.text = value
                    MediaCaptureService.activeQuality = value.toFloatOrNull() ?: 1.0f
                }
            }
        }

        findViewById<MaterialButtonToggleGroup>(R.id.videoToggleGroup).addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val value = when (checkedId) {
                    R.id.btnVideoOff -> "OFF"
                    R.id.btnVideoScr -> "SCR"
                    R.id.btnVideoEnv -> "ENV"
                    R.id.btnVideoSlf -> "SLF"
                    else -> ""
                }
                if (value.isNotEmpty()) {
                    when (value) {
                        "OFF" -> {
                            videoMode = "OFF"
                            MediaCaptureService.activeVideoMode = "OFF"
                            MediaCaptureService.useCameraCapture = false
                            findViewById<android.view.View>(R.id.cameraZoomContainer)?.visibility = android.view.View.GONE
                        }
                        "SCR" -> {
                            if (MediaCaptureService.projectionData != null) {
                                videoMode = "SCR"
                                MediaCaptureService.useCameraCapture = false
                                MediaCaptureService.activeVideoMode = "SCR"
                                findViewById<android.view.View>(R.id.cameraZoomContainer)?.visibility = android.view.View.GONE
                                startCaptureService()
                            } else {
                                screenCapturePermissionLauncher.launch((getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager).createScreenCaptureIntent())
                            }
                        }
                        "ENV", "SLF" -> {
                            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                videoMode = value
                                MediaCaptureService.useCameraCapture = true
                                MediaCaptureService.activeVideoMode = value
                                findViewById<android.view.View>(R.id.cameraZoomContainer)?.visibility = android.view.View.VISIBLE
                                ensureServerStarted()
                            } else {
                                pendingVideoMode = value
                                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                            }
                        }
                    }
                }
            }
        }

        findViewById<MaterialButtonToggleGroup>(R.id.audioToggleGroup).addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val value = when (checkedId) {
                    R.id.btnAudioMic -> "MIC"
                    R.id.btnAudioMicRaw -> "MIC_RAW"
                    R.id.btnAudioOff -> "OFF"
                    //R.id.btnAudioSpk -> "SPK" //Couldn't make system audio capture work (yet)
                    else -> ""
                }
                if (value.isNotEmpty()) {
                    if (value == "OFF") {
                        audioMode = "OFF"
                        MediaCaptureService.activeAudioMode = "OFF"
                    } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        audioMode = value
                        MediaCaptureService.activeAudioMode = value
                        ensureServerStarted()
                    } else {
                        pendingAudioMode = value
                        audioPermissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    }
                }
            }
        }

        val zoomEdit = findViewById<EditText>(R.id.customCameraZoom)
        MediaCaptureService.onZoomReset = { zoomEdit?.setText("1.0") }
        val adjustZoom: (Float) -> Unit = { delta ->
            val applied = MediaCaptureService.applyCameraZoom(MediaCaptureService.activeCameraZoom + delta)
            zoomEdit?.setText(String.format(java.util.Locale.US, "%.1f", applied))
        }
        findViewById<MaterialButton>(R.id.btnZoomMinus1)?.setOnClickListener { adjustZoom(-1f) }
        findViewById<MaterialButton>(R.id.btnZoomMinus01)?.setOnClickListener { adjustZoom(-0.1f) }
        findViewById<MaterialButton>(R.id.btnZoomPlus01)?.setOnClickListener { adjustZoom(0.1f) }
        findViewById<MaterialButton>(R.id.btnZoomPlus1)?.setOnClickListener { adjustZoom(1f) }

        findViewById<MaterialButton>(R.id.btnAccessibility).setOnClickListener {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            startActivity(intent)
        }

        findViewById<MaterialButtonToggleGroup>(R.id.coordinateLocking).addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val locked = (checkedId == R.id.btnYes)
                MediaCaptureService.isCoordinateLocked = locked
            }
        }

        durationToggleGroup?.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val value = when (checkedId) {
                    R.id.Btn50 -> "50"
                    R.id.Btn300 -> "300"
                    R.id.Btn800 -> "800"
                    else -> ""
                }
                if (value.isNotEmpty()){
                    durationEdit?.setText(value)
                    setSwipeDuration(value.toLong())
                }

            }
        }

    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        statusTextView = null
        bitrateEdit = null
        bitrateToggleGroup = null
        fpsEdit = null
        fpsToggleGroup = null
        qualityText = null
        durationEdit = null
        durationToggleGroup = null
    }
}

