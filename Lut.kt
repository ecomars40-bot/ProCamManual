package app.procam

/** A 3D colour lookup table. data = RGB triplets, red index varies fastest (same order as .cube files). */
class Lut(val size: Int, val data: FloatArray)

/** A built-in look. The table is generated in code on first use. */
class Look(val name: String, val category: String, private val gen: (() -> Lut)?) {
    val lut: Lut? by lazy { gen?.invoke() }
}

object Luts {
    private val Z = floatArrayOf(0f, 0f, 0f)

    private fun luma(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b
    private fun smooth(x: Float): Float { val t = x.coerceIn(0f, 1f); return t * t * (3f - 2f * t) }
    private fun curve(x: Float, con: Float): Float { val t = x.coerceIn(0f, 1f); return t + (smooth(t) - t) * con }

    private fun build(size: Int, f: (Float, Float, Float) -> FloatArray): Lut {
        val d = FloatArray(size * size * size * 3)
        var i = 0
        val s = (size - 1).toFloat()
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            val o = f(r / s, g / s, b / s)
            d[i++] = o[0].coerceIn(0f, 1f)
            d[i++] = o[1].coerceIn(0f, 1f)
            d[i++] = o[2].coerceIn(0f, 1f)
        }
        return Lut(size, d)
    }

    fun identity(size: Int = 2): Lut = build(size) { r, g, b -> floatArrayOf(r, g, b) }

    /** Generic grade: contrast, saturation, black lift, shadow/highlight tints, per-channel gain. */
    private fun grade(
        con: Float, sat: Float, lift: Float, sh: FloatArray, hi: FloatArray,
        gain: FloatArray = floatArrayOf(1f, 1f, 1f)
    ): (Float, Float, Float) -> FloatArray = { r0, g0, b0 ->
        val r = curve(r0, con) * gain[0]
        val g = curve(g0, con) * gain[1]
        val b = curve(b0, con) * gain[2]
        val l = luma(r, g, b)
        val o = floatArrayOf(l + (r - l) * sat, l + (g - l) * sat, l + (b - l) * sat)
        for (i in 0..2) {
            o[i] = o[i] + sh[i] * (1f - l) + hi[i] * l
            o[i] = o[i] * (1f - lift) + lift
        }
        o
    }

    private fun mk(f: (Float, Float, Float) -> FloatArray): () -> Lut = { build(17, f) }

    /** Original looks generated in code. Names describe an aesthetic direction, not a scientific film emulation. */
    val looks: List<Look> by lazy {
        listOf(
            Look("Off", "Basic", null),
            Look("Clean Natural", "Natural", mk(grade(0.15f, 1.05f, 0f, Z, Z))),
            Look("Filmic Neutral", "Cinematic", mk(grade(0.30f, 0.95f, 0.015f, Z, Z))),
            Look("Cinematic Teal & Orange", "Cinematic", mk(grade(0.35f, 1.10f, 0.02f,
                floatArrayOf(-0.03f, 0.01f, 0.05f), floatArrayOf(0.05f, 0.015f, -0.04f)))),
            Look("Warm Cinematic", "Cinematic", mk(grade(0.30f, 1.05f, 0.02f, Z,
                floatArrayOf(0.05f, 0.02f, -0.04f), floatArrayOf(1.04f, 1f, 0.94f)))),
            Look("Cool Cinematic", "Cinematic", mk(grade(0.30f, 1.0f, 0.02f,
                floatArrayOf(-0.02f, 0f, 0.04f), floatArrayOf(-0.02f, 0f, 0.03f), floatArrayOf(0.96f, 1f, 1.05f)))),
            Look("Moody Cinematic", "Cinematic", mk(grade(0.45f, 0.75f, 0.015f,
                floatArrayOf(-0.02f, 0.005f, 0.03f), floatArrayOf(0.015f, 0.005f, -0.01f), floatArrayOf(0.95f, 0.97f, 1f)))),
            Look("Kodak-inspired Film Look", "Film", mk(grade(0.25f, 1.08f, 0.03f,
                floatArrayOf(0.01f, 0f, -0.01f), floatArrayOf(0.04f, 0.015f, -0.03f), floatArrayOf(1.02f, 1f, 0.97f)))),
            Look("Fuji-inspired Film Look", "Film", mk(grade(0.28f, 1.05f, 0.025f,
                floatArrayOf(-0.01f, 0.015f, 0.02f), floatArrayOf(0f, 0.02f, 0f), floatArrayOf(0.99f, 1.02f, 1f)))),
            Look("Vintage Film", "Film", mk(grade(0.10f, 0.80f, 0.07f,
                floatArrayOf(0.02f, 0.01f, -0.01f), floatArrayOf(0.03f, 0.02f, -0.02f)))),
            Look("Black and White", "Mono", mk { r, g, b -> val l = curve(luma(r, g, b), 0.3f); floatArrayOf(l, l, l) })
        )
    }

    /** Parses a 3D .cube file. Throws IllegalArgumentException with a readable message. */
    fun parseCube(text: String): Lut {
        var size = 0
        val vals = ArrayList<Float>()
        val ws = Regex("\\s+")
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("LUT_1D_SIZE")) throw IllegalArgumentException("1D LUTs are not supported")
            if (line.startsWith("LUT_3D_SIZE")) { size = line.split(ws)[1].toInt(); continue }
            if (line.startsWith("TITLE") || line.startsWith("DOMAIN")) continue
            val p = line.split(ws)
            if (p.size >= 3) {
                try {
                    vals.add(p[0].toFloat()); vals.add(p[1].toFloat()); vals.add(p[2].toFloat())
                } catch (e: NumberFormatException) { /* skip unknown header line */ }
            }
        }
        require(size in 2..65) { "LUT_3D_SIZE missing or unsupported" }
        require(vals.size == size * size * size * 3) { "LUT data is incomplete" }
        return Lut(size, vals.toFloatArray())
    }
}
