package com.example.lanscreendupe

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import livekit.org.webrtc.*
import livekit.org.webrtc.audio.AudioDeviceModule
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MediaCaptureService : Service() {

    override fun onCreate() {
        super.onCreate()
        instance = this

    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { //kill if falsely triggered
            android.os.Process.killProcess(android.os.Process.myPid())
            return START_NOT_STICKY
        }

        // Boost priority to the level standard for video processing
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_VIDEO)
        }

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this)
                .createInitializationOptions()
        )

        HttpServer.startServer(this)
        startForegroundNotification()
        return START_NOT_STICKY
    }

    fun startForegroundNotification() {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LanScreenDupe running")
            .setContentText(
                when {
                    activeVideoMode == "OFF" -> "Capturing audio..."
                    useCameraCapture -> "Capturing camera..."
                    else -> "Capturing screen..."
                }
            )
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = when {
                activeVideoMode == "OFF" -> 0
                useCameraCapture -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0
                else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }

            if (type != 0) {
                startForeground(1, notification, type)
            } else {
                startForeground(1, notification)
            }
        } else {
            startForeground(1, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "ScreenCaptureChannel"
        private var peerConnection: PeerConnection? = null
        private var factory: PeerConnectionFactory? = null
        private var videoTrack: VideoTrack? = null
        private var videoSource: VideoSource? = null
        private var audioTrack: AudioTrack? = null
        private var audioSource: AudioSource? = null
        private var audioDeviceModule: AudioDeviceModule? = null
        private var dataChannel: DataChannel? = null
        private var surfaceTextureHelper: SurfaceTextureHelper? = null
        private var screenCapturer: VideoCapturer? = null
        private var eglBase: EglBase? = null
        private var firstTap: Boolean = false
        private var tapX: Float = 0.5f
        private var tapY: Float = 0.5f
        @Volatile var rcsOn: Boolean=false
        var instance: MediaCaptureService? = null
        var projectionData: Intent? = null
        var useCameraCapture: Boolean = false
        var activeBitrateMbps: Int = 5
        var activeFps: Int = 16
        var activeQuality: Float = 1.0f
        var activeVideoMode: String = "OFF" // "OFF", "SCR", "ENV", "SLF"
        var activeAudioMode: String = "OFF" // "OFF", "MIC", "MIC_RAW"
        var activeCameraZoom: Float = 1.0f
        var onZoomReset: (() -> Unit)? = null
        var isCoordinateLocked: Boolean = false

        fun getOffer(): String {
            stopScreenCapture(keepForeground = true)

            val srv = instance ?: return "Error: Service not running"
            activeCameraZoom = 1.0f
            android.os.Handler(android.os.Looper.getMainLooper()).post { onZoomReset?.invoke() }
            val cameraCapturer: CameraVideoCapturer?
            val cameraFormats: List<CameraEnumerationAndroid.CaptureFormat>

            if (activeVideoMode == "OFF") {
                cameraCapturer = null
                cameraFormats = emptyList()
            } else if (useCameraCapture) {
                if (ContextCompat.checkSelfPermission(srv, android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    return "Error: No camera permission"
                }
                val enumerator: CameraEnumerator = if (Camera2Enumerator.isSupported(srv)) {
                    Camera2Enumerator(srv)
                } else {
                    Camera1Enumerator(true)
                }
                val deviceNames = enumerator.deviceNames
                for ((index, name) in deviceNames.withIndex()) {
                    val facing = when {
                        enumerator.isFrontFacing(name) -> "Front"
                        enumerator.isBackFacing(name) -> "Back"
                        else -> "External/Other"
                    }
                    android.util.Log.i("cameras list", "CameraEnumerator [$index]: name=$name, facing=$facing")
                }

                val cameraManager = srv.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                try {
                    for (id in cameraManager.cameraIdList) {
                        val characteristics = cameraManager.getCameraCharacteristics(id)
                        val facing = characteristics.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                        val facingStr = when (facing) {
                            android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT -> "Front"
                            android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK -> "Back"
                            android.hardware.camera2.CameraCharacteristics.LENS_FACING_EXTERNAL -> "External"
                            else -> "Unknown"
                        }
                        val focalLengths = characteristics.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.joinToString() ?: "N/A"
                        val physicalIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            characteristics.physicalCameraIds.joinToString()
                        } else {
                            "N/A"
                        }
                        android.util.Log.i("cameras list", "CameraManager ID: $id | Facing: $facingStr | Focal Lengths: [$focalLengths] | Physical IDs: [$physicalIds]")
                    }
                } catch (e: Exception) {
                    android.util.Log.e("cameras list", "Error querying CameraManager", e)
                }

                val cameraName = if (activeVideoMode == "SLF") {
                    deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                } else {
                    deviceNames.firstOrNull { enumerator.isBackFacing(it) }
                } ?: deviceNames.firstOrNull()
                    ?: return "Error: No camera available"
                cameraFormats = enumerator.getSupportedFormats(cameraName) ?: emptyList()
                cameraCapturer = enumerator.createCapturer(cameraName, null)
                    ?: return "Error: Failed to create camera capturer"
            } else {
                if (projectionData == null) return "Error: No projection permission"
                cameraCapturer = null
                cameraFormats = emptyList()
            }

            val offerLatch = CountDownLatch(1) //the offer gathering process needs to be forced synchronous
            var generatedSdp: String? = null

            val options = PeerConnectionFactory.Options().apply {
                disableNetworkMonitor = true
                networkIgnoreMask = 0
            }

            val eb = EglBase.create()
            eglBase = eb

            val factoryBuilder = PeerConnectionFactory.builder()
                .setOptions(options)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eb.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eb.eglBaseContext))

            if (activeAudioMode != "OFF") {
                val adm = JavaAudioDeviceModule.builder(srv)
                    //echo cancellation and noise suppression stop speaker audio from being captured into the microphone audio stream
                    .setUseHardwareAcousticEchoCanceler(activeAudioMode == "MIC")
                    .setUseHardwareNoiseSuppressor(activeAudioMode == "MIC")
                    .setUseStereoInput(true)
                    .setUseStereoOutput(true)
                    .createAudioDeviceModule()
                audioDeviceModule = adm
                factoryBuilder.setAudioDeviceModule(adm)
            }

            val f = factoryBuilder.createPeerConnectionFactory()
            factory = f

            if (activeAudioMode != "OFF") {
                val asrc = f.createAudioSource(MediaConstraints())
                audioSource = asrc
                val at = f.createAudioTrack("AUDIO_TRACK", asrc)
                audioTrack = at
            }

            factory = f
            val wm = srv.getSystemService(WINDOW_SERVICE) as WindowManager
            val width: Int
            val height: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                width = bounds.width()
                height = bounds.height()
            } else {
                val metrics = DisplayMetrics()
                wm.defaultDisplay.getRealMetrics(metrics)
                width = metrics.widthPixels
                height = metrics.heightPixels
            }

            val vt: VideoTrack? = if (activeVideoMode != "OFF") {
                val vs = f.createVideoSource(false)
                videoSource = vs

                val sth = SurfaceTextureHelper.create("CaptureThread", eb.eglBaseContext)
                surfaceTextureHelper = sth

                if (cameraCapturer != null) {
                    val maxFormat = cameraFormats.maxByOrNull { it.width * it.height }
                    val baseWidth = maxFormat?.width ?: 1280
                    val baseHeight = maxFormat?.height ?: 720
                    val captureWidth = (baseWidth / activeQuality).toInt().let { if (it % 2 != 0) it - 1 else it }.coerceAtLeast(2)
                    val captureHeight = (baseHeight / activeQuality).toInt().let { if (it % 2 != 0) it - 1 else it }.coerceAtLeast(2)

                    screenCapturer = cameraCapturer
                    cameraCapturer.initialize(sth, srv, vs.capturerObserver)
                    // Requests closest hardware stream size directly at Camera2/Camera1 HAL level
                    cameraCapturer.startCapture(captureWidth, captureHeight, activeFps)

                    if (cameraFormats.isNotEmpty()) {
                        val closestSize = CameraEnumerationAndroid.getClosestSupportedSize(
                            cameraFormats.map { Size(it.width, it.height) },
                            captureWidth,
                            captureHeight
                        )
                        if (closestSize.width > captureWidth * 1.25f && closestSize.height > captureHeight * 1.25f) {
                            vs.adaptOutputFormat(captureWidth, captureHeight, captureHeight, captureWidth, activeFps)
                        }
                    }
                } else {
                    val data = projectionData ?: return "Error: No projection permission"
                    val capturer = ScreenCapturerAndroid(data, object : MediaProjection.Callback() {})
                    screenCapturer = capturer
                    capturer.initialize(sth, srv, vs.capturerObserver)

                    val captureWidth = (width / activeQuality).toInt().let { if (it % 2 != 0) it - 1 else it } //round to even number
                    val captureHeight = (height / activeQuality).toInt().let { if (it % 2 != 0) it - 1 else it }
                    capturer.startCapture(captureWidth, captureHeight, activeFps)
                }

                f.createVideoTrack("VIDEO_TRACK", vs).also { videoTrack = it }
            } else {
                null
            }

            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                iceCandidatePoolSize = 2  //this setting somehow allows the use of hotspot and bluetooth tethering networks started from the host device such as 10.107.x.x and 10.196.x.x
            }

            val pc = f.createPeerConnection(rtcConfig, object : SimplePeerConnectionObserver() {
                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                    if (newState == PeerConnection.IceConnectionState.CONNECTED || newState == PeerConnection.IceConnectionState.COMPLETED) {
                        applyBitrateSettings() //the stream will continue using the correct settings
                    }
                }
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {
                    if (newState == PeerConnection.IceGatheringState.COMPLETE) {
                        generatedSdp = instance?.let { peerConnection?.localDescription?.description }
                        offerLatch.countDown()
                    }
                }
            }) ?: return "Error: Failed to create PeerConnection"

            peerConnection = pc

            val dc = pc.createDataChannel("tapChannel", DataChannel.Init())
            dataChannel = dc

            val observer = if (useCameraCapture && !isCoordinateLocked) {
                object : DataChannel.Observer {
                    //private var startX: Float? = null
                    private var startY: Float? = null
                    private var baseZoom: Float = 1.0f

                    override fun onBufferedAmountChange(l: Long) {}
                    override fun onStateChange() {}
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        val msg = String(bytes)
                        val parts = msg.split(",")

                        val type = parts[0]
//                        val x = if (parts.size >= 2) parts[1].toFloatOrNull() ?: return else return
                        val y = if (parts.size >= 2) parts[2].toFloatOrNull() ?: return else return

                        when (type) {
                            "d" -> {
                                //startX = x
                                startY = y
                                baseZoom = activeCameraZoom
                            }
                            "m" -> {
                                val sY = startY ?: y.also { startY = it; baseZoom = activeCameraZoom }
                                val diffY = sY - y

                                /* for additional camera operations like saving a picture locally and recording videos.
                                val sX = startX ?: x.also { startX = it}
                                val diffX = x - sX

                                if ( diffX > 0.4 ) {android.util.Log.i("Xswipe","saved picture");startX = null }
                                if ( diffX < -0.4 ) { android.util.Log.i("Xswipe","recording video");startX = null }
                                */
                                val steps = Math.round(diffY * 100)

                                val newZoom = (baseZoom + steps * 0.05f).coerceAtLeast(1.0f)
                                applyCameraZoom(newZoom)
                            }
                            "u" -> {
                                //startX = null
                                startY = null
                            }
                            "t" -> {
                                // tap unused for camera zoom
                            }
                        }
                    }
                }
            } else {
                object : DataChannel.Observer {
                    override fun onBufferedAmountChange(l: Long) {}
                    override fun onStateChange() {}
                    override fun onMessage(buffer: DataChannel.Buffer) {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        val msg = String(bytes)

                        val parts = msg.split(",")
                        val type = if (parts.size == 3) parts[0] else "t"
                        val x = ((if (parts.size == 3) parts[1] else parts[0]).toFloatOrNull() ?: return) * width
                        val y = ((if (parts.size == 3) parts[2] else parts[1]).toFloatOrNull() ?: return) * height

                        if (isCoordinateLocked) {
                            if (!firstTap) {
                                tapX = x
                                tapY = y
                                firstTap = true
                            }
                            sendRCSCommand(srv, type, tapX, tapY)
                        } else {
                            sendRCSCommand(srv, type, x, y)
                        }
                    }
                }
            }
            dc.registerObserver(observer)

            vt?.let {
                pc.addTransceiver(
                    it,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("webRTCStream"))
                )
            }

            audioTrack?.let {
                pc.addTransceiver(
                    it,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("webRTCStream"))
                )
            }

            pc.createOffer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    val sdpDescription = sdp.description
                        .replace("a=rtcp-fb:.*nack\r\n".toRegex(), "") //disable NACK to skip dropped frames for lower stream latency
                        .replace("(a=fmtp:\\d+ \\S+)".toRegex(), "$1;x-google-max-keyframe-interval-ms=3000")
                    pc.setLocalDescription(SimpleSdpObserver(), SessionDescription(sdp.type, sdpDescription))
                }
            }, MediaConstraints())

            //release the latch that was coercing offer gathering to be synchronous
            if (!offerLatch.await(10, TimeUnit.SECONDS)) return "Error: ICE Gathering Timeout"
            return generatedSdp ?: "Error: SDP Generation Failed"
        }

        fun setAnswer(sdpAnswer: String) {
            val pc = peerConnection ?: return
            pc.setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() {
                    applyBitrateSettings() //start the stream with the correct settings
                }
            }, SessionDescription(SessionDescription.Type.ANSWER, sdpAnswer))
        }

        fun applyCameraZoom(zoom: Float): Float {
            activeCameraZoom = zoom
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return activeCameraZoom
            val capturer = screenCapturer as? Camera2Capturer ?: return activeCameraZoom
            try {
                val superClass = capturer.javaClass.superclass ?: return activeCameraZoom
                val sessionField = superClass.getDeclaredField("currentSession").apply { isAccessible = true }
                val session = sessionField.get(capturer) ?: return activeCameraZoom
                val sessionClass = session.javaClass

                val captureSession = sessionClass.getDeclaredField("captureSession").apply { isAccessible = true }.get(session) as? android.hardware.camera2.CameraCaptureSession ?: return activeCameraZoom
                val cameraDevice = sessionClass.getDeclaredField("cameraDevice").apply { isAccessible = true }.get(session) as? android.hardware.camera2.CameraDevice ?: return activeCameraZoom
                val characteristics = sessionClass.getDeclaredField("cameraCharacteristics").apply { isAccessible = true }.get(session) as? android.hardware.camera2.CameraCharacteristics ?: return activeCameraZoom
                val surface = sessionClass.getDeclaredField("surface").apply { isAccessible = true }.get(session) as? android.view.Surface ?: return activeCameraZoom
                val handler = sessionClass.getDeclaredField("cameraThreadHandler").apply { isAccessible = true }.get(session) as? android.os.Handler

                val range = characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                val clampedZoom = range?.clamp(zoom) ?: zoom.coerceAtLeast(1.0f)
                activeCameraZoom = clampedZoom

                val builder = cameraDevice.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(surface)
                    set(android.hardware.camera2.CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
                    set(android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE, android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    set(android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, android.util.Range(activeFps, activeFps))
                }
                captureSession.setRepeatingRequest(builder.build(), null, handler)
            } catch (_: Exception) {
            }
            return activeCameraZoom
        }

        fun sendRCSCommand(context: Context, type: String, x: Float = 0f, y: Float = 0f){
            context.sendBroadcast(Intent("com.example.lanscreendupe.TO_RCS").apply {
                putExtra("type", type)
                putExtra("x", x)
                putExtra("y", y)
                setPackage(context.packageName)
            })
        }

        private fun applyBitrateSettings() {
            val pc = peerConnection ?: return
            for (sender in pc.senders) {
                val track = sender.track()
                if (track != null && track.kind() == "video") {
                    val parameters = sender.parameters
                    for (encoding in parameters.encodings) {
                        encoding.maxBitrateBps = (activeBitrateMbps.coerceAtLeast(1) * 1_000_000)
                        encoding.minBitrateBps = 100_000
                        encoding.maxFramerate = activeFps.coerceAtLeast(1)
                        encoding.scaleResolutionDownBy = 1.0 //ensure no upscaling
                        encoding.networkPriority = 3
                        encoding.numTemporalLayers = 1 //use a single stream for the frames data
                    }
                    parameters.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                    sender.parameters = parameters
                }
            }
        }

        private fun stopScreenCapture(keepForeground: Boolean = false) {
            dataChannel?.unregisterObserver()
            dataChannel?.dispose()
            dataChannel = null
            screenCapturer?.dispose()
            screenCapturer = null
            videoTrack?.dispose()
            videoTrack = null
            videoSource?.dispose()
            videoSource = null
            audioTrack?.dispose()
            audioTrack = null
            audioSource?.dispose()
            audioSource = null
            audioDeviceModule?.release()
            audioDeviceModule = null
            surfaceTextureHelper?.dispose()
            surfaceTextureHelper = null
            peerConnection?.dispose()
            peerConnection = null
            factory?.dispose()
            factory = null
            eglBase?.release()
            eglBase = null
            firstTap = false
            if (!keepForeground) {
                instance?.let { srv ->
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        srv.stopForeground(STOP_FOREGROUND_REMOVE)
                    } else {
                        srv.stopForeground(true)
                    }
                }
            }
        }

    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Set to the absolute lowest priority (19) so the kernel ignores this process if anything else needs CPU
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_LOWEST)
        // 2. Stop WebRTC and cleanup ScreenCapture resources
        stopScreenCapture()
        HttpServer.stopServer()
        // 3. Stop the service
        stopSelf()

        // Null out static references and suggest GC to the system
        instance = null
        projectionData = null
        //System.gc()
        //Runtime.getRuntime().gc()

        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onDestroy() {
        super.onDestroy()
        stopScreenCapture()
        HttpServer.stopServer()
        instance = null
    }
}
//without "private" these open classes make the service a top class and impossible to properly wipe out on task removal
private open class SimpleSdpObserver : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String) {}
    override fun onSetFailure(error: String) {}
}

private open class SimplePeerConnectionObserver : PeerConnection.Observer {
    override fun onIceCandidate(candidate: IceCandidate) {}
    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
    override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {}
    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
    override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
    override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
    override fun onAddStream(stream: MediaStream) {}
    override fun onRemoveStream(stream: MediaStream) {}
    override fun onDataChannel(dataChannel: DataChannel) {}
    override fun onRenegotiationNeeded() {}
    override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {}
    override fun onTrack(transceiver: RtpTransceiver) {}
}
