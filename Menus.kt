package app.procam

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.media.AudioManager
import android.widget.EditText
import kotlin.math.roundToInt

/** All settings dialogs. Every item changes real state in AppState / CamController. */
class Menus(
    private val a: Activity,
    private val app: AppState,
    private val cam: CamController,
    private val lib: LutLibrary,
    private val store: Store,
    private val host: Host
) {
    interface Host {
        fun restart(); fun refresh(); fun lutChanged(); fun importLut(); fun toast(m: String)
        fun storageInfo(): String; fun statusInfo(): String
    }

    private fun choose(title: String, labels: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(a).setTitle(title).setItems(labels.toTypedArray()) { _, i -> onPick(i) }.show()
    }

    private fun info(title: String, text: String) {
        AlertDialog.Builder(a).setTitle(title).setMessage(text).setPositiveButton("OK", null).show()
    }

    private fun prompt(title: String, initial: String, onOk: (String) -> Unit) {
        val et = EditText(a).apply { setText(initial); setSingleLine() }
        AlertDialog.Builder(a).setTitle(title).setView(et)
            .setPositiveButton("OK") { _, _ -> val t = et.text.toString().trim(); if (t.isNotEmpty()) onOk(t) }
            .setNegativeButton("Cancel", null).show()
    }

    private fun yn(b: Boolean) = if (b) "ON" else "OFF"

    fun root() {
        choose("Settings", listOf("Camera", "Video", "Audio", "LUT & Color", "Monitoring", "Storage", "Interface",
            "Performance", "Presets", "Device capabilities")) {
            when (it) {
                0 -> camera(); 1 -> video(); 2 -> audio(); 3 -> lutMenu(); 4 -> monitoring()
                5 -> info("Storage", host.storageInfo()); 6 -> iface()
                7 -> info("Performance", host.statusInfo()); 8 -> presets()
                9 -> info("Device capabilities", Capabilities.report(a))
            }
        }
    }

    private fun camera() {
        val ids = try { cam.backIds() } catch (e: Exception) { emptyList() }
        if (ids.isEmpty()) { host.toast("No back cameras"); return }
        choose("Camera / lens", ids.mapIndexed { i, id -> (if (i == app.camIdx) "✓ " else "   ") + "Camera ${i + 1}  (id $id)" }) {
            app.camIdx = it; app.resIdx = 0; cam.st.zoom = 1f; cam.st.ev = 0; host.restart()
        }
    }

    private fun video() {
        val bit = if (app.bitrateMbps == 0) "Auto" else "${app.bitrateMbps} Mbps"
        choose("Video", listOf(
            "Resolution: ${cam.currentSize.width}×${cam.currentSize.height}",
            "Frame rate: ${cam.st.fps} fps",
            "Codec: ${if (app.hevc) "HEVC" else "H.264"}",
            "Bitrate: $bit"
        )) { i ->
            when (i) {
                0 -> choose("Resolution", cam.presets.map { "${it.width}×${it.height}" }) { app.resIdx = it; host.restart() }
                1 -> choose("Frame rate", cam.fpsList.map { "$it fps" }) { app.fpsIdx = it; host.restart() }
                2 -> {
                    val labels = ArrayList<String>(); val vals = ArrayList<Boolean>()
                    labels.add("H.264"); vals.add(false)
                    if (Capabilities.hasEncoder("video/hevc")) { labels.add("HEVC (H.265)"); vals.add(true) }
                    choose("Codec", labels) { app.hevc = vals[it]; host.refresh() }
                }
                3 -> {
                    val opts = listOf(0, 20, 40, 60, 80, 100, 150)
                    choose("Bitrate", opts.map { if (it == 0) "Auto" else "$it Mbps" }) { app.bitrateMbps = opts[it]; host.refresh() }
                }
            }
        }
    }

    private fun audio() {
        val am = a.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val unproc = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val srcNames = listOf("Camcorder", "Microphone", "Unprocessed")
        choose("Audio", listOf(
            "Record audio: ${yn(app.audioOn)}",
            "Source: ${srcNames.getOrElse(app.audioSource) { "Camcorder" }}",
            "Input device",
            "Sample rate: ${app.audioRate} Hz",
            "Bitrate: ${app.audioKbps} kbps",
            "Channels: ${if (app.audioStereo) "Stereo" else "Mono"}",
            "Input gain (info)"
        )) { i ->
            when (i) {
                0 -> { app.audioOn = !app.audioOn; audio() }
                1 -> {
                    val idx = if (unproc) listOf(0, 1, 2) else listOf(0, 1)
                    choose("Source", idx.map { srcNames[it] }) { app.audioSource = idx[it]; audio() }
                }
                2 -> {
                    val devs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
                    choose("Input device", listOf("Automatic") + devs.map { "${it.productName} (${Capabilities.typeName(it.type)})" }) {
                        app.audioDeviceId = if (it == 0) -1 else devs[it - 1].id; audio()
                    }
                }
                3 -> choose("Sample rate", listOf("44100 Hz", "48000 Hz")) { app.audioRate = if (it == 0) 44100 else 48000; audio() }
                4 -> {
                    val opts = listOf(128, 192, 256, 320)
                    choose("Audio bitrate", opts.map { "$it kbps" }) { app.audioKbps = opts[it]; audio() }
                }
                5 -> choose("Channels", listOf("Mono", "Stereo")) { app.audioStereo = it == 1; audio() }
                6 -> info("Input gain", "Android's recorder does not expose input gain. Set gain on the external microphone or its app, and watch the level meter while recording. Peaks above −1 dBFS turn the meter red.")
            }
        }
    }

    private fun lutMenu() {
        choose("LUT & Color", listOf(
            "LUT library…",
            "Intensity: ${(app.lutMix * 100).roundToInt()}%",
            "Include LUT in recording: ${yn(app.lutInRecord)}  (OFF = preview only)",
            "Import .cube file…"
        )) {
            when (it) {
                0 -> lutPicker()
                1 -> choose("Intensity", listOf("100%", "75%", "50%", "25%")) { k -> app.lutMix = floatArrayOf(1f, .75f, .5f, .25f)[k]; host.refresh(); lutMenu() }
                2 -> { app.lutInRecord = !app.lutInRecord; host.refresh(); lutMenu() }
                3 -> host.importLut()
            }
        }
    }

    fun lutPicker() {
        val es = lib.entries().sortedWith(compareByDescending<LutEntry> { it.favorite }.thenBy { it.category }.thenBy { it.name })
        val labels = es.map { (if (it.id == app.lutId) "✓ " else "") + (if (it.favorite) "★ " else "") + it.name + "  · " + it.category } +
            listOf("Manage LUTs…", "Import .cube file…")
        choose("LUT", labels) { i ->
            when {
                i < es.size -> { app.lutId = es[i].id; host.lutChanged() }
                i == es.size -> lutManager()
                else -> host.importLut()
            }
        }
    }

    private fun lutManager() {
        val es = lib.entries().filter { it.id != "builtin:Off" }
        choose("Manage LUTs", es.map { (if (it.favorite) "★ " else "") + it.name + (if (it.builtIn) "" else "  (imported)") }) { i ->
            val e = es[i]
            val acts = ArrayList<String>()
            acts.add(if (e.favorite) "Remove from favorites" else "Add to favorites")
            if (!e.builtIn) { acts.add("Rename"); acts.add("Delete") }
            choose(e.name, acts) { k ->
                when (acts[k]) {
                    "Rename" -> prompt("Rename LUT", e.name) { n -> lib.rename(e.id, n); host.refresh() }
                    "Delete" -> AlertDialog.Builder(a).setTitle("Delete ${e.name}?")
                        .setPositiveButton("Delete") { _, _ ->
                            lib.delete(e.id)
                            if (app.lutId == e.id) { app.lutId = "builtin:Off"; host.lutChanged() }
                        }.setNegativeButton("Cancel", null).show()
                    else -> lib.toggleFavorite(e.id)
                }
            }
        }
    }

    private fun monitoring() {
        choose("Monitoring (preview only)", listOf(
            "Zebra 95%: ${yn(app.zebra)}",
            "Focus peaking: ${yn(app.peak)}",
            "False color: ${yn(app.falseColor)}",
            "Scope: ${listOf("Off", "Histogram", "Waveform", "Vectorscope")[app.scope]}",
            "Thirds grid: ${yn(app.thirds)}",
            "Center marker: ${yn(app.center)}",
            "Safe areas: ${yn(app.safe)}",
            "Aspect guide: ${Guides.ASPECT_NAMES[app.aspect]}",
            "Horizon level: ${yn(app.level)}"
        )) {
            when (it) {
                0 -> app.zebra = !app.zebra
                1 -> app.peak = !app.peak
                2 -> app.falseColor = !app.falseColor
                3 -> { choose("Scope", listOf("Off", "Histogram", "Waveform", "Vectorscope")) { k -> app.scope = k; host.refresh(); monitoring() }; return@choose }
                4 -> app.thirds = !app.thirds
                5 -> app.center = !app.center
                6 -> app.safe = !app.safe
                7 -> { choose("Aspect guide", Guides.ASPECT_NAMES) { k -> app.aspect = k; host.refresh(); monitoring() }; return@choose }
                8 -> app.level = !app.level
            }
            host.refresh(); monitoring()
        }
    }

    private fun iface() {
        choose("Interface", listOf("Shutter display: ${if (app.shutterAngle) "angle (°)" else "speed (1/x)"}")) {
            app.shutterAngle = !app.shutterAngle; host.refresh()
        }
    }

    private fun presets() {
        val names = store.presetNames()
        choose("Presets", listOf("Save current settings…") + names) { i ->
            if (i == 0) {
                prompt("Preset name", "My preset") { n -> store.savePreset(n, app, cam.st); host.toast("Preset saved") }
            } else {
                val n = names[i - 1]
                choose(n, listOf("Load", "Delete")) { k ->
                    if (k == 0) {
                        if (store.loadPreset(n, app, cam.st)) { host.lutChanged(); host.restart() } else host.toast("Preset is damaged")
                    } else { store.deletePreset(n); host.toast("Deleted") }
                }
            }
        }
    }
}
