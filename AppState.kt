package app.procam

import android.content.Context
import org.json.JSONObject

/** Everything the user can configure apart from the live manual sensor values (those live in ManualState). */
class AppState {
    var camIdx = 0; var resIdx = 0; var fpsIdx = 0
    var hevc = true; var bitrateMbps = 0            // 0 = automatic
    var audioOn = true; var audioSource = 0         // 0 camcorder, 1 mic, 2 unprocessed
    var audioKbps = 192; var audioRate = 48000; var audioStereo = true; var audioDeviceId = -1
    var lutId = "builtin:Off"; var lutMix = 1f; var lutInRecord = true
    var zebra = false; var peak = false; var falseColor = false
    var thirds = false; var center = false; var safe = false; var aspect = 0; var level = false
    var scope = 0                                   // 0 off, 1 histogram, 2 waveform, 3 vectorscope
    var shutterAngle = false

    fun toJson(st: ManualState): JSONObject = JSONObject().apply {
        put("camIdx", camIdx); put("resIdx", resIdx); put("fpsIdx", fpsIdx)
        put("hevc", hevc); put("bitrateMbps", bitrateMbps)
        put("audioOn", audioOn); put("audioSource", audioSource); put("audioKbps", audioKbps)
        put("audioRate", audioRate); put("audioStereo", audioStereo); put("audioDeviceId", audioDeviceId)
        put("lutId", lutId); put("lutMix", lutMix.toDouble()); put("lutInRecord", lutInRecord)
        put("zebra", zebra); put("peak", peak); put("falseColor", falseColor)
        put("thirds", thirds); put("center", center); put("safe", safe); put("aspect", aspect)
        put("level", level); put("scope", scope); put("shutterAngle", shutterAngle)
        put("aeAuto", st.aeAuto); put("iso", st.iso); put("expNs", st.expNs)
        put("afAuto", st.afAuto); put("focus", st.focus.toDouble())
        put("awbAuto", st.awbAuto); put("kelvin", st.kelvin); put("tint", st.tint)
        put("ev", st.ev); put("zoom", st.zoom.toDouble())
    }

    fun fromJson(o: JSONObject, st: ManualState) {
        camIdx = o.optInt("camIdx", camIdx); resIdx = o.optInt("resIdx", resIdx); fpsIdx = o.optInt("fpsIdx", fpsIdx)
        hevc = o.optBoolean("hevc", hevc); bitrateMbps = o.optInt("bitrateMbps", bitrateMbps)
        audioOn = o.optBoolean("audioOn", audioOn); audioSource = o.optInt("audioSource", audioSource)
        audioKbps = o.optInt("audioKbps", audioKbps); audioRate = o.optInt("audioRate", audioRate)
        audioStereo = o.optBoolean("audioStereo", audioStereo); audioDeviceId = o.optInt("audioDeviceId", audioDeviceId)
        lutId = o.optString("lutId", lutId); lutMix = o.optDouble("lutMix", lutMix.toDouble()).toFloat()
        lutInRecord = o.optBoolean("lutInRecord", lutInRecord)
        zebra = o.optBoolean("zebra", zebra); peak = o.optBoolean("peak", peak); falseColor = o.optBoolean("falseColor", falseColor)
        thirds = o.optBoolean("thirds", thirds); center = o.optBoolean("center", center); safe = o.optBoolean("safe", safe)
        aspect = o.optInt("aspect", aspect); level = o.optBoolean("level", level); scope = o.optInt("scope", scope)
        shutterAngle = o.optBoolean("shutterAngle", shutterAngle)
        st.aeAuto = o.optBoolean("aeAuto", st.aeAuto); st.iso = o.optInt("iso", st.iso)
        st.expNs = o.optLong("expNs", st.expNs); st.afAuto = o.optBoolean("afAuto", st.afAuto)
        st.focus = o.optDouble("focus", st.focus.toDouble()).toFloat()
        st.awbAuto = o.optBoolean("awbAuto", st.awbAuto); st.kelvin = o.optInt("kelvin", st.kelvin)
        st.tint = o.optInt("tint", st.tint); st.ev = o.optInt("ev", st.ev)
        st.zoom = o.optDouble("zoom", st.zoom.toDouble()).toFloat()
    }
}

/** Last-session persistence and named presets (SharedPreferences, JSON). */
class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("procam", Context.MODE_PRIVATE)

    fun saveLast(app: AppState, st: ManualState) { sp.edit().putString("last", app.toJson(st).toString()).apply() }

    fun loadLast(app: AppState, st: ManualState) {
        val s = sp.getString("last", null) ?: return
        try { app.fromJson(JSONObject(s), st) } catch (e: Exception) { /* ignore corrupt data */ }
    }

    fun presetNames(): List<String> =
        sp.all.keys.filter { it.startsWith("preset_") }.map { it.removePrefix("preset_") }.sorted()

    fun savePreset(name: String, app: AppState, st: ManualState) {
        sp.edit().putString("preset_$name", app.toJson(st).toString()).apply()
    }

    fun loadPreset(name: String, app: AppState, st: ManualState): Boolean {
        val s = sp.getString("preset_$name", null) ?: return false
        return try { app.fromJson(JSONObject(s), st); true } catch (e: Exception) { false }
    }

    fun deletePreset(name: String) { sp.edit().remove("preset_$name").apply() }
}
