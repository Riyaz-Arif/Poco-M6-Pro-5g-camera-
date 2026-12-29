package com.pococam

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.common.util.concurrent.ListenableFuture
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

enum class Mode(val label: String) { NIGHT("Super Night"), PORTRAIT("Portrait"), PHOTO("Photo"), HIRES("50MP"), PRO("Pro") }

/** null means automatic. */
data class Manual(val iso: Int? = null, val shutterNs: Long? = null, val focus: Float? = null,
                  val wb: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO, val ev: Int = 0)

data class Limits(val iso: IntRange? = null, val shutter: LongRange? = null, val minFocus: Float = 0f,
                  val ev: IntRange = 0..0, val maxZoom: Float = 1f)

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(private val context: Context) {
    private val executor = ContextCompat.getMainExecutor(context)
    private var camera: Camera? = null
    private var capture: ImageCapture? = null
    var usingExtension = false; private set
    var limits = Limits(); private set
    private var rotation = Surface.ROTATION_0

    private val orientation = object : OrientationEventListener(context) {
        override fun onOrientationChanged(degrees: Int) {
            if (degrees == ORIENTATION_UNKNOWN) return
            rotation = when (degrees) {
                in 45..134 -> Surface.ROTATION_270
                in 135..224 -> Surface.ROTATION_180
                in 225..314 -> Surface.ROTATION_90
                else -> Surface.ROTATION_0
            }
            capture?.targetRotation = rotation
        }
    }

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCoroutine { c ->
        addListener({ try { c.resume(get()) } catch (e: Exception) { c.resumeWithException(e) } }, executor)
    }

    suspend fun bind(owner: LifecycleOwner, view: PreviewView, mode: Mode, front: Boolean) {
        val provider = ProcessCameraProvider.getInstance(context).await()
        val base = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA

        // Use the phone maker's own HDR / Night processing when it is exposed to apps.
        val wanted = when (mode) { Mode.PHOTO -> ExtensionMode.HDR; Mode.NIGHT -> ExtensionMode.NIGHT; else -> null }
        var selector = base
        usingExtension = false
        if (wanted != null) {
            val ext = ExtensionsManager.getInstanceAsync(context, provider).await()
            if (ext.isExtensionAvailable(base, wanted)) {
                selector = ext.getExtensionEnabledCameraSelector(base, wanted)
                usingExtension = true
            }
        }

        val ratio = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        val preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build())
            .build().also { it.surfaceProvider = view.surfaceProvider }

        val size = ResolutionSelector.Builder().setAspectRatioStrategy(ratio)
        if (mode == Mode.HIRES) {
            size.setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            size.setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
        } else {
            size.setResolutionStrategy(ResolutionStrategy(Size(4000, 3000),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
        }
        val shooter = ImageCapture.Builder()
            .setResolutionSelector(size.build())
            .setCaptureMode(if (mode == Mode.NIGHT || mode == Mode.PHOTO) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                            else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setJpegQuality(97)
            .setTargetRotation(rotation)
            .build()

        provider.unbindAll()
        val cam = provider.bindToLifecycle(owner, selector, preview, shooter)
        camera = cam
        capture = shooter
        orientation.enable()

        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val iso = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val time = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val manualOk = caps?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
        val ev = cam.cameraInfo.exposureState.exposureCompensationRange
        limits = Limits(
            iso = if (manualOk && iso != null) iso.lower..iso.upper else null,
            shutter = if (manualOk && time != null) time.lower..minOf(time.upper, 1_000_000_000L) else null,
            minFocus = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            ev = ev.lower..ev.upper,
            maxZoom = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f)
    }

    /** Returns the extra digital crop still needed after the camera's own zoom. */
    fun setZoom(zoom: Float): Float {
        val hardware = zoom.coerceIn(1f, limits.maxZoom.coerceAtLeast(1f))
        camera?.cameraControl?.setZoomRatio(hardware)
        return zoom / hardware
    }

    fun setFlash(flash: Int, torch: Boolean) {
        capture?.flashMode = flash
        camera?.cameraControl?.enableTorch(torch)
    }

    fun focusAt(point: MeteringPoint) {
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    }

    fun setManual(m: Manual) {
        val cam = camera ?: return
        val o = CaptureRequestOptions.Builder()
        if (m.iso != null || m.shutterNs != null) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, m.iso ?: 200)
            o.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, m.shutterNs ?: 16_666_666L)
        }
        if (m.focus != null) {
            o.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            o.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, m.focus)
        }
        o.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, m.wb)
        Camera2CameraControl.from(cam.cameraControl).captureRequestOptions = o.build()
        cam.cameraControl.setExposureCompensationIndex(m.ev)
    }

    suspend fun take(): Shot = suspendCoroutine { c ->
        capture!!.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                try { c.resume(Shot(image.toBitmap(), image.imageInfo.rotationDegrees)) }
                catch (e: Throwable) { c.resumeWithException(e) }
                finally { image.close() }
            }
            override fun onError(e: ImageCaptureException) = c.resumeWithException(e)
        })
    }

    /** Full-resolution capture written straight to the gallery, to avoid running out of memory. */
    suspend fun takeToGallery(): Uri = suspendCoroutine { c ->
        val options = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Photos.values()).build()
        capture!!.takePicture(options, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) = c.resume(r.savedUri!!)
            override fun onError(e: ImageCaptureException) = c.resumeWithException(e)
        })
    }

    fun release() = orientation.disable()
}
