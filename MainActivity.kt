package app.procam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Orchestrates lifecycle, permissions and the on-screen controls.
 * Camera access is in CamController, rendering in GlPipeline, recording in VideoRecorder,
 * settings in Menus/AppState, LUTs in LutLibrary, scopes and guides in Monitor.kt.
 */
class MainActivity : Activity(), SurfaceHolder.Callback, SensorEventListener, Menus.Host {

    enum class Ctl { ISO, SHUTTER, FOCUS, WB, TINT, EV, ZOOM }

    companion object {
        private const val REQ_PERM = 1
        private const val REQ_LUT = 2
    }

    private val app = AppState()
    private lateinit var ui: Ui
    private lateinit var cam: CamController
    private lateinit var store: Store
    private lateinit var lib: LutLibrary
    private lateinit var menus: Menus
    private val recorder by lazy { VideoRecorder(this) }
    private var pipeline: GlPipeline? = null
    private val handler = Handler(Looper.getMainLooper())

    private var surfaceOk = false
    private var camOk = false
    private var audioOk = false
    private var started = false
    private var recording = false
    private var recStart = 0L
    private var selected: Ctl? = null
    private var lutName = "Off"
    private var loopN = 0

    private lateinit var surfaceView: SurfaceView
    private lateinit var guides: GuidesView
    private lateinit var scope: ScopeView
    private lateinit var meter: LevelBar
    private lateinit var infoTv: TextView
    private lateinit var timerTv: TextView
    private lateinit var recBtn: TextView
    private lateinit var btnCam: TextView
    private lateinit var btnRes: TextView
    private lateinit var btnFps: TextView
    private lateinit var btnLut: TextView
    private lateinit var btnScope: TextView
    private lateinit var btnAeL: TextView
    private lateinit var btnAfL: TextView
    private val chips = mutableMapOf<Ctl, TextView>()
    private lateinit var panel: LinearLayout
    private lateinit var panelLabel: TextView
    private lateinit var panelValue: TextView
    private lateinit var seek: SeekBar
    private lateinit var autoBtn: TextView

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            val a = window.attributes
            a.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = a
        }
        ui = Ui(this)
        store = Store(this)
        lib = LutLibrary(this)
        cam = CamController(this)
        cam.errorSink = { m -> runOnUiThread { toast(m) } }
        store.loadLast(app, cam.st)
        menus = Menus(this, app, cam, lib, store, this)
        lutName = lib.nameOf(app.lutId)
        setContentView(buildUi())

        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.CAMERA)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.RECORD_AUDIO)
        if (need.isEmpty()) { camOk = true; audioOk = true } else requestPermissions(need.toTypedArray(), REQ_PERM)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        camOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        audioOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (camOk) startAll() else toast("Camera permission is required")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.hide(WindowInsets.Type.systemBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    override fun onResume() {
        super.onResume()
        if (surfaceOk) startAll()
        handler.post(loop)
        updateSensor()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(loop)
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        if (cam.ready) store.saveLast(app, cam.st)
        stopAll()
    }

    override fun surfaceCreated(h: SurfaceHolder) { surfaceOk = true; startAll() }
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
    override fun surfaceDestroyed(h: SurfaceHolder) { surfaceOk = false; stopAll() }

    // ------------------------------------------------------------ start / stop

    @Suppress("DEPRECATION")
    private fun displayRotationDeg(): Int = when (windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun relativeRotation(): Int = ((cam.info.sensorOrientation - displayRotationDeg()) + 360) % 360

    private fun startAll() {
        if (started || !surfaceOk || !camOk) return
        try {
            val ids = cam.backIds()
            if (ids.isEmpty()) { toast("No back camera found"); return }
            app.camIdx = app.camIdx.coerceIn(0, ids.size - 1)
            cam.load(ids[app.camIdx])
        } catch (e: Exception) { toast("Camera: ${e.message}"); return }
        started = true

        app.resIdx = app.resIdx.coerceIn(0, cam.presets.size - 1)
        app.fpsIdx = app.fpsIdx.coerceIn(0, cam.fpsList.size - 1)
        val size = cam.presets[app.resIdx]
        cam.currentSize = size
        cam.st.fps = cam.fpsList[app.fpsIdx]
        clampManual()
        if (app.hevc && !Capabilities.hasEncoder("video/hevc")) app.hevc = false

        val p = GlPipeline(surfaceView.holder.surface) { relativeRotation() }
        pipeline = p
        applyAppToPipeline(p)
        p.onError = { m -> runOnUiThread { toast(m) } }
        p.onScope = { data, w, h -> runOnUiThread { scope.update(data, w, h) } }
        guides.contentAspect = size.width.toFloat() / size.height
        lutName = lib.nameOf(app.lutId)
        p.start(size.width, size.height) { surface ->
            p.setLut(lib.load(app.lutId))
            cam.open(surface)
        }
        refreshTop(); refreshChips(); refreshPanel()
    }

    private fun stopAll() {
        if (!started) return
        if (recording) finishRecording()
        cam.close()
        pipeline?.releaseBlocking()
        pipeline = null
        started = false
    }

    private fun applyAppToPipeline(p: GlPipeline) {
        p.lutMix = app.lutMix
        p.lutInRecord = app.lutInRecord
        p.zebra = if (app.zebra) 0.95f else 0f
        p.peaking = app.peak
        p.falseColor = app.falseColor
        p.scopeOn = app.scope > 0
        p.fps = cam.st.fps
        scope.mode = app.scope
        scope.visibility = if (app.scope > 0) View.VISIBLE else View.GONE
        guides.thirds = app.thirds; guides.center = app.center; guides.safe = app.safe
        guides.aspectIdx = app.aspect
        if (!app.level) guides.levelDeg = null
        guides.invalidate()
    }

    private fun updateSensor() {
        val sm = getSystemService(SENSOR_SERVICE) as SensorManager
        sm.unregisterListener(this)
        if (app.level) sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]; val ay = e.values[1]
        val deg = Math.toDegrees(atan2(ay.toDouble(), abs(ax).toDouble())) * (if (ax > 0) 1 else -1)
        guides.levelDeg = deg.toFloat()
        guides.invalidate()
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    // ------------------------------------------------------------ Menus.Host

    override fun restart() {
        if (recording) { toast("Stop recording first"); return }
        stopAll(); startAll()
    }

    override fun refresh() {
        pipeline?.let { applyAppToPipeline(it) }
        updateSensor()
        refreshTop(); refreshChips(); refreshPanel()
    }

    override fun lutChanged() {
        lutName = lib.nameOf(app.lutId)
        pipeline?.setLut(lib.load(app.lutId))
        refreshTop()
    }

    override fun importLut() {
        val it = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "*/*" }
        @Suppress("DEPRECATION")
        startActivityForResult(it, REQ_LUT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != REQ_LUT || res != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            val e = lib.import(uri)
            app.lutId = e.id
            lutChanged()
            toast("LUT added: ${e.name}")
        } catch (e: Exception) {
            toast("LUT error: ${e.message}")
        }
    }

    override fun toast(m: String) { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    private fun freeBytes(): Long = try { StatFs(Environment.getExternalStorageDirectory().path).availableBytes } catch (e: Exception) { 0L }

    private fun videoBitrate(): Int {
        if (app.bitrateMbps > 0) return app.bitrateMbps * 1_000_000
        val sz = cam.currentSize
        return (sz.width.toLong() * sz.height * cam.st.fps * (if (app.hevc) 0.22 else 0.3)).toInt().coerceIn(8_000_000, 120_000_000)
    }

    private fun totalBitrate(): Long = videoBitrate().toLong() + (if (app.audioOn && audioOk) app.audioKbps * 1000L else 0L)

    private fun fmtDuration(sec: Long) = String.format(Locale.US, "%dh %02dm", sec / 3600, (sec % 3600) / 60)

    override fun storageInfo(): String {
        val free = freeBytes()
        val secs = if (totalBitrate() > 0) free * 8 / totalBitrate() else 0
        return String.format(Locale.US, "Free space: %.1f GB\nEstimated recording time at current settings: %s\nVideo: Movies/ProCamManual\nPhotos: Pictures/ProCamManual",
            free / 1e9, fmtDuration(secs))
    }

    private fun batteryLine(): Pair<String, Boolean> {
        val i = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val pct = if (lvl >= 0 && scale > 0) lvl * 100 / scale else -1
        val hot = temp >= 43f
        return Pair(String.format(Locale.US, "Battery %d%%  %.1f°C%s", pct, temp, if (hot) "  ⚠ HOT" else ""), hot)
    }

    override fun statusInfo(): String {
        val (bat, hot) = batteryLine()
        return bat + "\nDropped frames this recording: ${pipeline?.droppedFrames ?: 0}\n" +
            (if (hot) "The phone is hot: lower resolution/frame rate or pause recording.\n" else "") +
            "Scopes and overlays are rendered on the GPU at a reduced rate; turn scopes off if frames drop."
    }

    private fun updateStatus() {
        if (!cam.ready) return
        val sz = cam.currentSize
        val res = if (sz.height >= 2000) "4K" else "${sz.height}p"
        val (bat, _) = batteryLine()
        val free = freeBytes()
        val secs = if (totalBitrate() > 0) free * 8 / totalBitrate() else 0
        val y = if (app.scope > 0) "  Y ${(scope.meanLuma * 100).roundToInt()}%" else ""
        infoTv.text = "$res · ${cam.st.fps}fps · ${if (app.hevc) "HEVC" else "H.264"} · ${videoBitrate() / 1_000_000}Mbps   LUT: $lutName$y\n" +
            "$bat   ${String.format(Locale.US, "%.1f GB", free / 1e9)} ≈ ${fmtDuration(secs)}"
    }

    private val loop = object : Runnable {
        override fun run() {
            loopN++
            if (recording) {
                val s = (System.currentTimeMillis() - recStart) / 1000
                timerTv.text = String.format(Locale.US, "● %02d:%02d   drop %d", s / 60, s % 60, pipeline?.droppedFrames ?: 0)
                meter.setLevel(recorder.maxAmplitude())
                if (loopN % 20 == 0 && freeBytes() < 150_000_000L) { toast("Storage almost full"); toggleRecord() }
            } else meter.setLevel(0)
            if (loopN % 5 == 0) updateStatus()
            handler.postDelayed(this, 100)
        }
    }

    // ------------------------------------------------------------ recording / photo

    private fun audioDevice() = (getSystemService(AUDIO_SERVICE) as AudioManager)
        .getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == app.audioDeviceId }

    private fun toggleRecord() {
        if (!started) return
        if (!recording) {
            val p = pipeline ?: return
            val sz = cam.currentSize
            try {
                val audio = if (app.audioOn && audioOk) AudioCfg(app.audioSource, app.audioKbps * 1000, app.audioRate, app.audioStereo, audioDevice()) else null
                val surf = recorder.prepare(sz.width, sz.height, cam.st.fps, videoBitrate(), app.hevc, audio)
                p.startRecording(surf, sz.width, sz.height)
                recorder.start()
                recording = true
                recStart = System.currentTimeMillis()
                timerTv.visibility = View.VISIBLE
            } catch (e: Exception) {
                toast("Cannot record: ${e.message}")
                pipeline?.stopRecordingBlocking()
                recorder.stop()
            }
        } else {
            finishRecording()
        }
        refreshTop()
    }

    private fun finishRecording() {
        pipeline?.stopRecordingBlocking()
        val u = recorder.stop()
        recording = false
        timerTv.visibility = View.GONE
        toast(if (u != null) "Saved to Movies/ProCamManual" else "Recording failed")
        refreshTop()
    }

    private fun takePhoto() { pipeline?.capturePhoto { bmp -> savePhoto(bmp) } }

    private fun savePhoto(bmp: Bitmap) {
        Thread {
            try {
                val name = "PROCAM_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".jpg"
                val cv = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ProCamManual")
                }
                val u = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
                contentResolver.openOutputStream(u)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                bmp.recycle()
                runOnUiThread { toast("Photo saved to Pictures/ProCamManual") }
            } catch (e: Exception) {
                runOnUiThread { toast("Photo failed: ${e.message}") }
            }
        }.start()
    }

    // ------------------------------------------------------------ manual controls

    private fun isoLo() = cam.info.isoMin.toFloat()
    private fun isoHi() = max(min(cam.info.isoMax, 6400), cam.info.isoMin + 1).toFloat()
    private fun expLo() = max(cam.info.expMin, 125_000L)
    private fun expHi() = max(min(cam.info.expMax, 1_000_000_000L / cam.st.fps), expLo() + 1)
    private fun zoomHi() = max(min(cam.info.maxZoom, 10f), 1.01f)
    private val canFocus get() = cam.info.minFocus > 0f

    private fun clampManual() {
        val s = cam.st
        s.iso = s.iso.coerceIn(isoLo().toInt(), isoHi().toInt())
        s.expNs = s.expNs.coerceIn(expLo(), expHi())
        s.focus = s.focus.coerceIn(0f, cam.info.minFocus)
        s.zoom = s.zoom.coerceIn(1f, zoomHi())
        s.ev = s.ev.coerceIn(cam.info.evMin, cam.info.evMax)
        if (!canFocus) s.afAuto = true
    }

    private fun applyProgress(c: Ctl, p: Int) {
        val f = p / 1000f
        val s = cam.st
        when (c) {
            Ctl.ISO -> s.iso = (isoLo() * (isoHi() / isoLo()).pow(f)).roundToInt()
            Ctl.SHUTTER -> s.expNs = (expLo() * (expHi().toDouble() / expLo()).pow(f.toDouble())).toLong()
            Ctl.FOCUS -> s.focus = cam.info.minFocus * (1f - f)
            Ctl.WB -> s.kelvin = 2500 + (f * 7500).roundToInt()
            Ctl.TINT -> s.tint = (-50 + f * 100).roundToInt()
            Ctl.EV -> s.ev = (cam.info.evMin + f * (cam.info.evMax - cam.info.evMin)).roundToInt()
            Ctl.ZOOM -> s.zoom = zoomHi().pow(f)
        }
        clampManual()
        cam.apply()
    }

    private fun progressOf(c: Ctl): Int {
        val s = cam.st
        val f: Float = when (c) {
            Ctl.ISO -> ln(max(s.iso, 1) / isoLo()) / ln(isoHi() / isoLo())
            Ctl.SHUTTER -> (ln(s.expNs.toDouble() / expLo()) / ln(expHi().toDouble() / expLo())).toFloat()
            Ctl.FOCUS -> if (cam.info.minFocus <= 0f) 1f else 1f - s.focus / cam.info.minFocus
            Ctl.WB -> (s.kelvin - 2500) / 7500f
            Ctl.TINT -> (s.tint + 50) / 100f
            Ctl.EV -> if (cam.info.evMax == cam.info.evMin) 0.5f
            else (s.ev - cam.info.evMin).toFloat() / (cam.info.evMax - cam.info.evMin)
            Ctl.ZOOM -> ln(s.zoom) / ln(zoomHi())
        }
        return (f.coerceIn(0f, 1f) * 1000).roundToInt()
    }

    private fun fmtShutter(ns: Long) =
        if (app.shutterAngle) String.format(Locale.US, "%.0f°", 360.0 * ns * cam.st.fps / 1e9)
        else if (ns >= 500_000_000L) String.format(Locale.US, "%.1fs", ns / 1e9) else "1/${Math.round(1e9 / ns)}"

    private fun fmtFocus(d: Float) = if (d < 0.02f) "∞" else String.format(Locale.US, "%.2fm", 1f / d)
    private fun fmtEv(v: Float) = String.format(Locale.US, "%+.1f", v)

    private fun valueText(c: Ctl): String {
        val s = cam.st
        return when (c) {
            Ctl.ISO -> if (s.aeAuto) "AUTO" else "ISO ${s.iso}"
            Ctl.SHUTTER -> if (s.aeAuto) "AUTO" else fmtShutter(s.expNs)
            Ctl.FOCUS -> if (!canFocus) "fixed" else if (s.afAuto) "AF" else fmtFocus(s.focus)
            Ctl.WB -> if (s.awbAuto) "AUTO" else "${s.kelvin}K"
            Ctl.TINT -> if (s.awbAuto) "needs manual WB" else String.format(Locale.US, "%+d", s.tint)
            Ctl.EV -> if (!s.aeAuto) "needs auto exposure" else fmtEv(s.ev * cam.info.evStep)
            Ctl.ZOOM -> String.format(Locale.US, "%.1fx", s.zoom)
        }
    }

    private fun toggleAuto() {
        val c = selected ?: return
        val s = cam.st
        when (c) {
            Ctl.ISO, Ctl.SHUTTER -> {
                if (s.aeAuto) { s.iso = cam.lastIso; s.expNs = cam.lastExp; s.aeAuto = false } else s.aeAuto = true
                clampManual()
            }
            Ctl.FOCUS -> {
                if (!canFocus) { toast("This lens has fixed focus"); return }
                if (s.afAuto) { s.focus = cam.lastFocus; s.afAuto = false } else s.afAuto = true
                clampManual()
            }
            Ctl.WB -> if (s.awbAuto) { s.kelvin = 5500; s.tint = 0; s.awbAuto = false } else s.awbAuto = true
            else -> {}
        }
        cam.apply()
        refreshPanel(); refreshChips()
    }

    private fun toggleAeLock() {
        cam.st.aeLock = !cam.st.aeLock
        if (cam.st.aeLock && !cam.st.aeAuto) toast("AE lock applies in auto exposure")
        cam.apply(); refreshTop()
    }

    private fun toggleAfLock() {
        val s = cam.st
        if (!canFocus) { toast("This lens has fixed focus"); return }
        if (s.afAuto) { s.focus = cam.lastFocus; s.afAuto = false } else s.afAuto = true
        clampManual(); cam.apply(); refreshTop(); refreshChips(); refreshPanel()
    }

    private fun select(c: Ctl) {
        if (!started || !cam.ready) return
        selected = if (selected == c) null else c
        refreshPanel(); refreshChips()
    }

    // ------------------------------------------------------------ UI refresh

    private fun refreshPanel() {
        val c = selected
        if (c == null || !cam.ready) { panel.visibility = View.GONE; return }
        panel.visibility = View.VISIBLE
        panelLabel.text = c.name
        panelValue.text = valueText(c)
        val s = cam.st
        seek.isEnabled = when (c) {
            Ctl.EV -> s.aeAuto
            Ctl.TINT -> !s.awbAuto
            Ctl.FOCUS -> canFocus
            else -> true
        }
        seek.progress = progressOf(c)
        autoBtn.visibility = if (c == Ctl.ZOOM || c == Ctl.EV || c == Ctl.TINT) View.GONE else View.VISIBLE
        val auto = when (c) {
            Ctl.ISO, Ctl.SHUTTER -> s.aeAuto
            Ctl.FOCUS -> s.afAuto
            Ctl.WB -> s.awbAuto
            else -> false
        }
        autoBtn.text = if (auto) "AUTO" else "MANUAL"
        autoBtn.background = ui.rounded(if (auto) Theme.ok else Theme.accent, 14)
    }

    private fun refreshChips() {
        if (!cam.ready) return
        val s = cam.st
        chips[Ctl.ISO]?.text = "ISO\n" + (if (s.aeAuto) "AUTO" else s.iso.toString())
        chips[Ctl.SHUTTER]?.text = "SHUTTER\n" + (if (s.aeAuto) "AUTO" else fmtShutter(s.expNs))
        chips[Ctl.FOCUS]?.text = "FOCUS\n" + (if (!canFocus) "FIXED" else if (s.afAuto) "AF" else fmtFocus(s.focus))
        chips[Ctl.WB]?.text = "WB\n" + (if (s.awbAuto) "AUTO" else "${s.kelvin}K")
        chips[Ctl.TINT]?.text = "TINT\n" + (if (s.awbAuto) "—" else String.format(Locale.US, "%+d", s.tint))
        chips[Ctl.EV]?.text = "EV\n" + (if (!s.aeAuto) "—" else fmtEv(s.ev * cam.info.evStep))
        chips[Ctl.ZOOM]?.text = "ZOOM\n" + String.format(Locale.US, "%.1fx", s.zoom)
        for ((c, tv) in chips) tv.background = ui.rounded(if (c == selected) Theme.accent else Theme.chip, 12)
    }

    private fun refreshTop() {
        if (!cam.ready) return
        btnCam.text = "LENS ${app.camIdx + 1}"
        val sz = cam.currentSize
        btnRes.text = if (sz.height >= 2000) "4K" else "${sz.height}p"
        btnFps.text = "${cam.st.fps} fps"
        btnLut.text = "LUT: $lutName"
        btnScope.text = listOf("SCOPE", "HIST", "WAVE", "VECTOR")[app.scope]
        btnAeL.background = ui.rounded(if (cam.st.aeLock) Theme.accent else Theme.chip, 14)
        btnAfL.background = ui.rounded(if (!cam.st.afAuto) Theme.accent else Theme.chip, 14)
        recBtn.text = if (recording) "■" else "●"
    }

    // ------------------------------------------------------------ UI build

    private fun chip(c: Ctl): TextView = ui.pill(c.name) { select(c) }.apply {
        textSize = 11f
        setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(6))
        minLines = 2
    }

    private fun buildUi(): FrameLayout {
        val root = FrameLayout(this)
        val match = { FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val full = ViewGroup.LayoutParams.MATCH_PARENT

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(this)
        root.addView(surfaceView, match())
        guides = GuidesView(this)
        root.addView(guides, match())

        // top bar
        val menuBtn = ui.pill("☰ MENU") { menus.root() }
        btnCam = ui.pill("LENS 1") { menus.root(); }
        btnCam.setOnClickListener {
            if (recording) toast("Stop recording first") else {
                val n = max(cam.backIds().size, 1)
                app.camIdx = (app.camIdx + 1) % n; app.resIdx = 0; cam.st.zoom = 1f; cam.st.ev = 0; restart()
            }
        }
        btnRes = ui.pill("1080p") {
            if (recording) toast("Stop recording first") else { app.resIdx = (app.resIdx + 1) % max(cam.presets.size, 1); restart() }
        }
        btnFps = ui.pill("30 fps") {
            if (recording) toast("Stop recording first") else { app.fpsIdx = (app.fpsIdx + 1) % max(cam.fpsList.size, 1); restart() }
        }
        btnLut = ui.pill("LUT: Off") { menus.lutPicker() }
        btnScope = ui.pill("SCOPE") { app.scope = (app.scope + 1) % 4; refresh() }
        btnAeL = ui.pill("AE-L") { toggleAeLock() }
        btnAfL = ui.pill("AF-L") { toggleAfLock() }
        val btnCmp = ui.pill("A/B") { }.apply {
            setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { pipeline?.compareHold = true; v.background = ui.rounded(Theme.accent, 14) }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { pipeline?.compareHold = false; v.background = ui.rounded(Theme.chip, 14) }
                }
                true
            }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(ui.dp(8), ui.dp(8), ui.dp(8), 0) }
        for (v in listOf(menuBtn, btnCam, btnRes, btnFps, btnLut, btnScope, btnAeL, btnAfL, btnCmp)) {
            top.addView(v, LinearLayout.LayoutParams(wrap, wrap).apply { rightMargin = ui.dp(6) })
        }
        val topScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(top) }
        root.addView(topScroll, FrameLayout.LayoutParams(full, wrap, Gravity.TOP).apply { rightMargin = ui.dp(96) })

        // status + meter + scope (left column)
        infoTv = TextView(this).apply {
            setTextColor(Theme.text); textSize = 11f; typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
        }
        root.addView(infoTv, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START).apply { topMargin = ui.dp(46); leftMargin = ui.dp(12) })
        meter = LevelBar(this)
        root.addView(meter, FrameLayout.LayoutParams(ui.dp(140), ui.dp(6), Gravity.TOP or Gravity.START).apply { topMargin = ui.dp(88); leftMargin = ui.dp(12) })
        scope = ScopeView(this)
        scope.visibility = View.GONE
        root.addView(scope, FrameLayout.LayoutParams(ui.dp(160), ui.dp(90), Gravity.TOP or Gravity.START).apply { topMargin = ui.dp(100); leftMargin = ui.dp(10) })

        // record + photo (right edge)
        recBtn = TextView(this).apply {
            text = "●"; textSize = 30f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(230, 220, 30, 30)); setStroke(ui.dp(3), Color.WHITE) }
            setOnClickListener { toggleRecord() }
        }
        root.addView(recBtn, FrameLayout.LayoutParams(ui.dp(68), ui.dp(68), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = ui.dp(16) })
        val photoBtn = TextView(this).apply {
            text = "◎"; textSize = 24f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(160, 0, 0, 0)); setStroke(ui.dp(2), Color.WHITE) }
            setOnClickListener { takePhoto() }
        }
        root.addView(photoBtn, FrameLayout.LayoutParams(ui.dp(48), ui.dp(48), Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = ui.dp(26); topMargin = ui.dp(170) })
        timerTv = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
            background = ui.rounded(Color.argb(200, 200, 0, 0), 10); setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4)); visibility = View.GONE
        }
        root.addView(timerTv, FrameLayout.LayoutParams(wrap, wrap, Gravity.END or Gravity.CENTER_VERTICAL).apply { rightMargin = ui.dp(8); bottomMargin = ui.dp(130) })

        // bottom: slider panel + chips
        panelLabel = TextView(this).apply { setTextColor(Color.WHITE); textSize = 12f; typeface = Typeface.DEFAULT_BOLD; minWidth = ui.dp(70) }
        panelValue = TextView(this).apply { setTextColor(Color.WHITE); textSize = 13f; typeface = Typeface.DEFAULT_BOLD; minWidth = ui.dp(110); gravity = Gravity.END }
        seek = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                    val c = selected ?: return
                    if (!fromUser) return
                    applyProgress(c, p)
                    panelValue.text = valueText(c)
                    refreshChips()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        autoBtn = ui.pill("AUTO") { toggleAuto() }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = ui.rounded(Theme.panel, 14); setPadding(ui.dp(12), ui.dp(6), ui.dp(12), ui.dp(6)); visibility = View.GONE
            addView(panelLabel); addView(seek, LinearLayout.LayoutParams(0, wrap, 1f)); addView(panelValue); addView(autoBtn)
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in Ctl.values()) {
            val tv = chip(c)
            chips[c] = tv
            chipRow.addView(tv, LinearLayout.LayoutParams(0, wrap, 1f).apply { rightMargin = ui.dp(6) })
        }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(8))
            addView(panel, LinearLayout.LayoutParams(full, wrap).apply { bottomMargin = ui.dp(6) })
            addView(chipRow)
        }
        root.addView(bottom, FrameLayout.LayoutParams(full, wrap, Gravity.BOTTOM).apply { rightMargin = ui.dp(96) })
        return root
    }
}
