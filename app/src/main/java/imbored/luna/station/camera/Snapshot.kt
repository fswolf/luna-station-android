package imbored.luna.station.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * One picture from the front camera, for Luna (station API: POST /look): no preview, the
 * camera open only for the shot. Upright, at most [WIDTH] pixels wide, a JPEG well under the
 * station's 4 MB. A device with no front camera uses its back one.
 *
 * The caller shows the on-screen camera mark while this runs and holds the camera permission.
 */
object Snapshot {
    const val WIDTH = 640

    suspend fun take(context: Context): ByteArray = withContext(Dispatchers.Main) {
        val provider = suspendCancellableCoroutine<ProcessCameraProvider> { cont ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try { cont.resume(future.get()) } catch (e: Exception) { cont.resumeWithException(e) }
            }, ContextCompat.getMainExecutor(context))
        }
        val which = when {
            provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
            provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
            else -> throw IllegalStateException("this device has no camera")
        }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .build()
            )
            .build()
        val owner = OneShot()
        try {
            owner.open()
            provider.bindToLifecycle(owner, which, capture)
            val image = suspendCancellableCoroutine<ImageProxy> { cont ->
                capture.takePicture(ContextCompat.getMainExecutor(context), object : ImageCapture.OnImageCapturedCallback() {
                    // gone past the PC's wait (cancelled): the frame is closed, or CameraX stalls
                    override fun onCaptureSuccess(image: ImageProxy) = if (cont.isActive) cont.resume(image) else image.close()
                    override fun onError(e: ImageCaptureException) = cont.resumeWithException(e)
                })
            }
            withContext(Dispatchers.Default) { image.use { jpeg(it) } }
        } finally {
            provider.unbind(capture)
            owner.close()
        }
    }

    /** Upright, scaled down to [WIDTH] wide, saved as JPEG. */
    private fun jpeg(image: ImageProxy): ByteArray {
        val raw = image.toBitmap()
        val turn = image.imageInfo.rotationDegrees
        val upright = if (turn == 0) raw else
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(turn.toFloat()) }, true)
        val small = if (upright.width <= WIDTH) upright else
            Bitmap.createScaledBitmap(upright, WIDTH, upright.height * WIDTH / upright.width, true)
        return ByteArrayOutputStream().use { out ->
            small.compress(Bitmap.CompressFormat.JPEG, 85, out)
            out.toByteArray()
        }
    }

    /** A lifecycle that's only RESUMED for the one shot, so the camera is never left open. */
    private class OneShot : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun open() { registry.currentState = Lifecycle.State.RESUMED }
        fun close() { registry.currentState = Lifecycle.State.DESTROYED }
    }
}
