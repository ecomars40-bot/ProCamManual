package app.procam

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.UUID

class LutEntry(val id: String, var name: String, val category: String, var favorite: Boolean, val builtIn: Boolean)

/** Built-in looks plus user-imported .cube files stored privately inside the app. */
class LutLibrary(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "luts").apply { mkdirs() }
    private val sp = ctx.getSharedPreferences("lutlib", Context.MODE_PRIVATE)
    private var cacheId: String? = null
    private var cacheLut: Lut? = null

    fun entries(): List<LutEntry> {
        val out = ArrayList<LutEntry>()
        for (l in Luts.looks) {
            val id = "builtin:${l.name}"
            out.add(LutEntry(id, l.name, l.category, sp.getBoolean("fav:$id", false), true))
        }
        dir.listFiles { f -> f.name.endsWith(".cube") }?.sortedBy { it.name }?.forEach { f ->
            val id = "user:${f.name}"
            out.add(LutEntry(id, sp.getString("name:$id", f.nameWithoutExtension) ?: f.nameWithoutExtension,
                "Imported", sp.getBoolean("fav:$id", false), false))
        }
        return out
    }

    fun nameOf(id: String): String = entries().firstOrNull { it.id == id }?.name ?: "Off"

    /** Returns null for "Off" or when the file is missing/invalid. */
    fun load(id: String): Lut? {
        if (id == cacheId) return cacheLut
        val lut: Lut? = when {
            id.startsWith("builtin:") -> Luts.looks.firstOrNull { "builtin:${it.name}" == id }?.lut
            id.startsWith("user:") -> try {
                Luts.parseCube(File(dir, id.removePrefix("user:")).readText())
            } catch (e: Exception) { null }
            else -> null
        }
        cacheId = id; cacheLut = lut
        return lut
    }

    /** Validates and copies a .cube file into the library. Throws with a readable message when invalid. */
    fun import(uri: Uri): LutEntry {
        val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw IllegalArgumentException("Cannot read file")
        require(text.length < 40_000_000) { "File is too large" }
        Luts.parseCube(text)
        val base = (uri.lastPathSegment ?: "LUT").substringAfterLast('/').removeSuffix(".cube").ifBlank { "LUT" }
        val file = File(dir, UUID.randomUUID().toString() + ".cube")
        file.writeText(text)
        val id = "user:${file.name}"
        sp.edit().putString("name:$id", base).apply()
        return LutEntry(id, base, "Imported", false, false)
    }

    fun toggleFavorite(id: String) { sp.edit().putBoolean("fav:$id", !sp.getBoolean("fav:$id", false)).apply() }
    fun rename(id: String, name: String) { if (id.startsWith("user:")) sp.edit().putString("name:$id", name).apply() }
    fun delete(id: String) {
        if (!id.startsWith("user:")) return
        File(dir, id.removePrefix("user:")).delete()
        sp.edit().remove("name:$id").remove("fav:$id").apply()
        if (cacheId == id) { cacheId = null; cacheLut = null }
    }
}
