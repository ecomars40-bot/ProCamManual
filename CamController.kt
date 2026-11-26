package app.procam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

class ManualState {
    var aeAuto = true
    var iso = 100
    var expNs = 16_666_666L
    var afAuto = true
    var focus = 0f          // diopters, 0 = infinity
    var awbAuto = true
    var kelvin = 5500
    var ev = 0              // exposure compensation steps
    var zoom = 1f
    var fps = 30
    var tint = 0            // -50 (green) .. +50 (magenta)
    var aeLock = false
}

class CamInfo(
    val id: String,
    val sensorOrientation: Int,
    val isoMin: Int, val isoMax: Int,
    val expMin: Long, val expMax: Long,
    val minFocus: Float,
    val evMin: Int, val evMax: Int, val evStep: Float,
    val active: Rect,
    val maxZoom: Float,
    val fpsRanges: List<Range<Int>>
)

class CamController(ctx: Context) {
    private val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("cam").also { it.start() }
    private val handler = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var target: Surface? = null

    var errorSink: ((String) -> Unit)? = null
    lateinit var info: CamInfo
    val ready: Boolean get() = this::info.isInitialized
    var presets: List<Size> = emptyList()
    var fpsList: List<Int> = listOf(30)
    var currentSize: Size = Size(1920, 1080)
    val st = ManualState()

    @Volatile var lastIso = 100
    @Volatile var lastExp = 16_666_666L
    @Volatile var lastFocus = 0f
    @Volatile private var baseGains: RggbChannelVector? = null
    @Volatile private var lastTransform: ColorSpaceTransform? = null

    fun backIds(): List<String> = mgr.cameraIdList.filter { id ->
        val c = mgr.getCameraCharacteristics(id)
        c.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK &&
            (c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true)
    }

    fun load(id: String) {
        val c = mgr.getCameraCharacteristics(id)
        val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
        val exp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 100_000_000L)
        val ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.1667f
        val fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList()
            ?: listOf(Range(30, 30))
        info = CamInfo(
            id,
            c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90,
            iso.lower, iso.upper, exp.lower, exp.upper,
            c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            ev.lower, ev.upper, step,
            c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000),
            c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f,
            fps
        )
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
        val want = listOf(Size(3840, 2160), Size(2560, 1440), Size(1920, 1080), Size(1280, 720))
        var p = want.filter { w -> sizes.any { it.width == w.width && it.height == w.height } }
        if (p.isEmpty()) p = listOf(sizes.maxByOrNull { it.width * it.height } ?: Size(1920, 1080))
        presets = p
        val fixed = fps.filter { it.lower == it.upper && it.upper >= 24 }.map { it.upper }.distinct().sorted()
        fpsList = if (fixed.isEmpty()) listOf(fps.maxOf { it.upper }) else fixed
        st.iso = st.iso.coerceIn(iso.lower, iso.upper)
        st.focus = st.focus.coerceIn(0f, info.minFocus)
        baseGains = null
        lastTransform = null
    }

    @SuppressLint("MissingPermission")
    fun open(surface: Surface) {
        target = surface
        try {
            mgr.openCamera(info.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) { device = d; createSession(d, surface) }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close(); device = null
                    errorSink?.invoke("Camera error $error")
                }
            }, handler)
        } catch (e: Exception) {
            errorSink?.invoke("Open failed: ${e.message}")
        }
    }

    private fun createSession(d: CameraDevice, s: Surface) {
        val cfg = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(OutputConfiguration(s)),
            Executor { r -> handler.post(r) },
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(sess: CameraCaptureSession) { session = sess; applyNow() }
                override fun onConfigureFailed(sess: CameraCaptureSession) { errorSink?.invoke("Camera session failed") }
            }
        )
        try { d.createCaptureSession(cfg) } catch (e: Exception) { errorSink?.invoke("Session: ${e.message}") }
    }

    fun apply() { handler.post { applyNow() } }

    private fun fpsRange(): Range<Int> =
        info.fpsRanges.firstOrNull { it.lower == st.fps && it.upper == st.fps }
            ?: info.fpsRanges.firstOrNull { it.lower <= st.fps && it.upper >= st.fps }
            ?: info.fpsRanges.first()

    private fun applyNow() {
        val s = session ?: return
        val d = device ?: return
        val t = target ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            b.addTarget(t)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange())

            if (st.aeAuto) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, st.ev)
                b.set(CaptureRequest.CONTROL_AE_LOCK, st.aeLock)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, st.iso)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, st.expNs)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(1_000_000_000L / st.fps, st.expNs))
            }

            if (st.afAuto) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, st.focus)
            }

            if (st.awbAuto) {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            } else {
                b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
                b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                b.set(CaptureRequest.COLOR_CORRECTION_GAINS, gainsFor(st.kelvin))
                lastTransform?.let { b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, it) }
            }

            val a = info.active
            val z = st.zoom.coerceAtLeast(1f)
            val w = (a.width() / z).toInt()
            val h = (a.height() / z).toInt()
            b.set(
                CaptureRequest.SCALER_CROP_REGION,
                Rect(a.centerX() - w / 2, a.centerY() - h / 2, a.centerX() + w / 2, a.centerY() + h / 2)
            )
            s.setRepeatingRequest(b.build(), cb, handler)
        } catch (e: Exception) {
            errorSink?.invoke("Request failed: ${e.message}")
        }
    }

    private val cb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExp = it }
            res.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocus = it }
            if (st.awbAuto) {
                res.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { baseGains = it }
                res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { lastTransform = it }
            }
        }
    }

    /**
     * Approximate manual white balance: starts from the gains the camera's auto WB had when manual
     * was switched on, then shifts them as if the scene light were `k` Kelvin (5500K = no shift).
     * This is a relative approximation, not a calibrated Kelvin scale.
     */
    private fun gainsFor(k: Int): RggbChannelVector {
        val base = baseGains ?: RggbChannelVector(2.0f, 1f, 1f, 1.6f)
        val ref = ratio(5500)
        val cur = ratio(k)
        val r = base.red * (ref.first / cur.first)
        val b = base.blue * (ref.second / cur.second)
        val gm = 1f - st.tint / 250f
        return RggbChannelVector(r, base.greenEven * gm, base.greenOdd * gm, b)
    }

    /** (r/g, b/g) of a black-body-like light at k Kelvin. */
    private fun ratio(k: Int): Pair<Float, Float> {
        val t = k.coerceIn(1000, 40000) / 100.0
        val r = if (t <= 66) 255.0 else (329.698727446 * (t - 60).pow(-0.1332047592)).coerceIn(0.0, 255.0)
        val g = if (t <= 66) (99.4708025861 * ln(t) - 161.1195681661).coerceIn(1.0, 255.0)
        else (288.1221695283 * (t - 60).pow(-0.0755148492)).coerceIn(1.0, 255.0)
        val b = if (t >= 66) 255.0 else if (t <= 19) 1.0 else (138.5177312231 * ln(t - 10) - 305.0447927307).coerceIn(1.0, 255.0)
        return Pair((r / g).toFloat(), (b / g).toFloat().coerceAtLeast(0.05f))
    }

    fun close() {
        try { session?.close() } catch (e: Exception) { }
        session = null
        try { device?.close() } catch (e: Exception) { }
        device = null
    }
}
