package com.streamapp.mobile.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraManager as Camera2Manager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Manages the CameraX pipeline.
 *
 * The encoder's input Surface is passed as the sole output target so frames
 * go camera → encoder with zero CPU copies.
 */
class CameraManager(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner
) {

    companion object {
        private const val TAG = "CameraManager"
    }

    // CameraX (preview-only mode)
    private var cameraProvider: ProcessCameraProvider? = null
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    // Camera2 (dual-surface streaming mode: encoder + preview simultaneously)
    private var camera2Device: CameraDevice? = null
    private var camera2Session: CameraCaptureSession? = null
    private var camera2PreviewSurface: Surface? = null   // wraps Flutter SurfaceTexture

    /**
     * Bind the camera to the encoder's input surface.
     *
     * @param surface        The input Surface from H264Encoder.prepare()
     * @param resolution     "480p" | "720p" | "1080p"
     * @param fps            Target FPS
     * @param useBackCamera  true for LENS_FACING_BACK
     */
    @SuppressLint("UnsafeOptInUsageError")
    fun startCapture(
        surface: Surface,
        resolution: String,
        fps: Int,
        useBackCamera: Boolean,
        onReady: () -> Unit,
        onError: (String) -> Unit
    ) {
        val providerFuture = ProcessCameraProvider.getInstance(context)

        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val targetSize = resolutionToSize(resolution)
                val lensFacing = if (useBackCamera)
                    CameraSelector.LENS_FACING_BACK
                else
                    CameraSelector.LENS_FACING_FRONT

                val cameraSelector = CameraSelector.Builder()
                    .requireLensFacing(lensFacing)
                    .build()

                val preview = buildPreview(surface, targetSize, fps)

                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, cameraSelector, preview)

                Log.d(TAG, "Camera bound: $resolution @ ${fps}fps  back=$useBackCamera")
                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "Camera bind failed: ${e.message}")
                onError("Camera error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun buildPreview(
        encoderSurface: Surface,
        targetSize: Size,
        fps: Int
    ): Preview {
        // Build Preview.Builder first, then attach Camera2Interop extender to it
        val builder = Preview.Builder().setTargetResolution(targetSize)

        // Lock FPS range via Camera2 interop for consistent encoding
        Camera2Interop.Extender(builder).setCaptureRequestOption(
            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            Range(fps, fps)
        )

        val preview = builder.build()

        // Provide the encoder's input surface directly — zero CPU copy
        preview.setSurfaceProvider { request: SurfaceRequest ->
            Log.d(TAG, "Surface requested: ${request.resolution.width}x${request.resolution.height}")
            request.provideSurface(encoderSurface, cameraExecutor) { result: SurfaceRequest.Result ->
                Log.d(TAG, "Surface result code: ${result.resultCode}")
            }
        }

        return preview
    }

    /**
     * Start a lightweight preview bound to a [SurfaceTexture] (Flutter Texture widget).
     * Uses a fixed 30fps target so the preview is smooth regardless of stream FPS setting.
     */
    @SuppressLint("UnsafeOptInUsageError")
    fun startPreviewCapture(
        surfaceTexture: SurfaceTexture,
        resolution: String,
        useBackCamera: Boolean,
        onReady: () -> Unit = {},
        onFrameSize: (width: Int, height: Int, sensorOrientation: Int) -> Unit = { _, _, _ -> },
        onError: (String) -> Unit = {}
    ) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val targetSize = resolutionToSize(resolution)
                val lensFacing = if (useBackCamera)
                    CameraSelector.LENS_FACING_BACK
                else
                    CameraSelector.LENS_FACING_FRONT

                val cameraSelector = CameraSelector.Builder()
                    .requireLensFacing(lensFacing).build()

                val builder = Preview.Builder().setTargetResolution(targetSize)
                Camera2Interop.Extender(builder).setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, 30)
                )
                val preview = builder.build()

                // Query sensor orientation once so Flutter can rotate the Texture correctly
                val cm2 = context.getSystemService(android.content.Context.CAMERA_SERVICE)
                        as android.hardware.camera2.CameraManager
                val facing = if (useBackCamera)
                    CameraCharacteristics.LENS_FACING_BACK
                else
                    CameraCharacteristics.LENS_FACING_FRONT
                val cameraId = cm2.cameraIdList.firstOrNull { id ->
                    cm2.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING) == facing
                }
                val sensorOri = cameraId?.let {
                    cm2.getCameraCharacteristics(it)
                        .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                } ?: 90

                preview.setSurfaceProvider { request: SurfaceRequest ->
                    val w = request.resolution.width
                    val h = request.resolution.height
                    surfaceTexture.setDefaultBufferSize(w, h)
                    val surface = Surface(surfaceTexture)
                    request.provideSurface(surface, cameraExecutor) {
                        surface.release()
                    }
                    // Report actual frame dimensions + sensor orientation so Flutter can rotate
                    Log.d(TAG, "Preview frame size: ${w}x${h}  sensorOri=$sensorOri")
                    onFrameSize(w, h, sensorOri)
                }

                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, cameraSelector, preview)
                Log.d(TAG, "Preview bound: $resolution  back=$useBackCamera")
                onReady()
            } catch (e: Exception) {
                Log.e(TAG, "Preview bind failed: ${e.message}")
                onError("Preview error: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Camera2-based capture that feeds two surfaces simultaneously:
     *  - [encoderSurface]  → H264Encoder input (zero-copy, hardware path)
     *  - [previewSurfaceTexture] → Flutter Texture widget (live viewfinder during streaming)
     *
     * Calls [onFrameSize] with the actual frame dimensions once the session is
     * configured, so Flutter can set the correct aspect ratio.
     */
    @SuppressLint("MissingPermission")
    fun startCaptureDual(
        encoderSurface: Surface,
        previewSurfaceTexture: SurfaceTexture,
        resolution: String,
        fps: Int,
        useBackCamera: Boolean,
        onReady: () -> Unit,
        onFrameSize: (width: Int, height: Int, sensorOrientation: Int) -> Unit,
        onError: (String) -> Unit
    ) {
        val (w, h) = resolutionToDimensions(resolution)
        previewSurfaceTexture.setDefaultBufferSize(w, h)

        val pvSurface = Surface(previewSurfaceTexture)
        camera2PreviewSurface = pvSurface

        val cm2 = context.getSystemService(Context.CAMERA_SERVICE) as Camera2Manager
        val facing = if (useBackCamera)
            CameraCharacteristics.LENS_FACING_BACK
        else
            CameraCharacteristics.LENS_FACING_FRONT

        val cameraId = cm2.cameraIdList.firstOrNull { id ->
            cm2.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == facing
        } ?: run {
            onError("No ${if (useBackCamera) "back" else "front"} camera found")
            return
        }

        val sensorOri = cm2.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val mainHandler = Handler(Looper.getMainLooper())
        val surfaces   = listOf(encoderSurface, pvSurface)

        cm2.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera2Device = device
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(encoderSurface)
                    addTarget(pvSurface)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fps, fps))
                    set(CaptureRequest.CONTROL_MODE,   CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    // Disable video stabilization — it crops the sensor FOV
                    set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                }

                val sessionCb = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        camera2Session = session
                        try {
                            session.setRepeatingRequest(req.build(), null, mainHandler)
                            Log.d(TAG, "Dual capture ready: ${w}x${h} fps=$fps sensorOri=$sensorOri")
                            onFrameSize(w, h, sensorOri)
                            onReady()
                        } catch (e: Exception) {
                            onError("Camera2 repeating request failed: ${e.message}")
                        }
                    }
                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("Camera2 session configure failed")
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val configs = surfaces.map {
                        android.hardware.camera2.params.OutputConfiguration(it)
                    }
                    device.createCaptureSession(
                        android.hardware.camera2.params.SessionConfiguration(
                            android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                            configs,
                            ContextCompat.getMainExecutor(context),
                            sessionCb
                        )
                    )
                } else {
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(surfaces, sessionCb, mainHandler)
                }
            }

            override fun onDisconnected(device: CameraDevice) {
                Log.w(TAG, "Camera2 disconnected")
                device.close(); camera2Device = null
            }

            override fun onError(device: CameraDevice, error: Int) {
                Log.e(TAG, "Camera2 error $error")
                device.close(); camera2Device = null
                onError("Camera2 error code: $error")
            }
        }, mainHandler)
    }

    fun stopCapture() {
        // CameraX path
        cameraProvider?.unbindAll()
        cameraProvider = null
        // Camera2 dual-surface path
        try { camera2Session?.close() } catch (_: Exception) {}
        camera2Session = null
        try { camera2Device?.close() } catch (_: Exception) {}
        camera2Device = null
        // Release the Surface wrapper (NOT the SurfaceTexture — Flutter owns that)
        try { camera2PreviewSurface?.release() } catch (_: Exception) {}
        camera2PreviewSurface = null
        Log.d(TAG, "Camera unbound")
    }

    fun release() {
        stopCapture()
        cameraExecutor.shutdown()
    }

    private fun resolutionToSize(resolution: String): Size = when (resolution) {
        "480p"  -> Size(640, 480)
        "1080p" -> Size(1920, 1080)
        "2K"    -> Size(2560, 1440)
        "4K"    -> Size(3840, 2160)
        else    -> Size(1280, 720)
    }

    fun resolutionToDimensions(resolution: String): Pair<Int, Int> {
        val size = resolutionToSize(resolution)
        return Pair(size.width, size.height)
    }
}
