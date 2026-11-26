package app.procam

import android.app.ActivityManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecList
import android.os.Build
import android.graphics.SurfaceTexture
import java.util.Locale

/** Reads what this phone really supports. Nothing here is assumed; every line comes from Android APIs. */
object Capabilities {

    fun hasEncoder(mime: String): Boolean =
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(mime, true) }
        }

    private fun level(v: Int?) = when (v) {
        0 -> "LIMITED"; 1 -> "FULL"; 2 -> "LEGACY"; 3 -> "LEVEL_3"; 4 -> "EXTERNAL"; else -> "unknown"
    }

    fun report(ctx: Context): String {
        val sb = StringBuilder()
        sb.appendLine("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        val ai = (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).deviceConfigurationInfo
        sb.appendLine("OpenGL ES: ${ai.glEsVersion}")

        val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in mgr.cameraIdList) {
            try {
                val c = mgr.getCameraCharacteristics(id)
                val face = when (c.get(CameraCharacteristics.LENS_FACING)) { 0 -> "front"; 1 -> "back"; else -> "external" }
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
                sb.appendLine("\nCamera $id ($face) · ${level(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL))}")
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                if (focal != null) sb.appendLine("  Focal length: " + focal.joinToString { String.format(Locale.US, "%.1f mm", it) })
                val phys = c.physicalCameraIds
                if (phys.isNotEmpty()) sb.appendLine("  Physical cameras: " + phys.joinToString())
                c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { sb.appendLine("  ISO: ${it.lower}–${it.upper}") }
                c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                    sb.appendLine("  Shutter: 1/${Math.round(1e9 / it.lower)} s – ${String.format(Locale.US, "%.2f", it.upper / 1e9)} s")
                }
                val minF = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                sb.appendLine("  Manual focus: " + if (minF > 0f) "yes (closest ${String.format(Locale.US, "%.0f", 100f / minF)} cm)" else "no (fixed focus)")
                sb.appendLine("  Manual sensor control: ${caps.contains(2)}   Manual post-processing: ${caps.contains(4)}")
                sb.appendLine("  RAW: ${caps.contains(3)}   10-bit output: ${caps.contains(18)}   Logical multi-camera: ${caps.contains(11)}")
                val stab = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                sb.appendLine("  Optical stabilization: ${stab != null && stab.contains(1)}")
                c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.let { r ->
                    sb.appendLine("  FPS ranges: " + r.joinToString { "${it.lower}-${it.upper}" })
                }
                val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
                val big = sizes?.maxByOrNull { it.width.toLong() * it.height }
                if (big != null) sb.appendLine("  Largest preview/video size: ${big.width}×${big.height}")
            } catch (e: Exception) {
                sb.appendLine("  (could not read: ${e.message})")
            }
        }

        sb.appendLine("\nVideo encoders")
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
        for ((label, mime) in listOf("H.264" to "video/avc", "HEVC" to "video/hevc", "AV1" to "video/av01")) {
            val m = list.filter { ci -> ci.supportedTypes.any { it.equals(mime, true) } }
            if (m.isEmpty()) { sb.appendLine("  $label: not available"); continue }
            val hw = m.any { Build.VERSION.SDK_INT >= 29 && it.isHardwareAccelerated }
            var maxTxt = ""
            try {
                val v = m.first().getCapabilitiesForType(mime).videoCapabilities
                maxTxt = " · up to ${v.supportedWidths.upper}×${v.supportedHeights.upper}"
            } catch (e: Exception) { }
            sb.appendLine("  $label: available${if (hw) " (hardware)" else ""}$maxTxt")
        }

        sb.appendLine("\nAudio")
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        sb.appendLine("  Unprocessed source: ${am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)}")
        for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
            sb.appendLine("  Input: ${d.productName} (${typeName(d.type)})")
        }
        sb.appendLine("\nNote: RAW and 10-bit appear above only as hardware capability flags; this app version records 8-bit video.")
        return sb.toString()
    }

    fun typeName(t: Int) = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built-in mic"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired headset"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
        else -> "type $t"
    }
}
