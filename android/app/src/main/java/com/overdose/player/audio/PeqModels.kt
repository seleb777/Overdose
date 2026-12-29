package com.overdose.player.audio

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

const val PEQ_BAND_COUNT = 10

val DEFAULT_PEQ_FREQS = floatArrayOf(
    32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
)

enum class PeqFilterKind(val id: Int, val code: String, val label: String) {
    PEAKING(0, "PK", "Пик"),
    LOW_SHELF(1, "LS", "НЧ-полка"),
    HIGH_SHELF(2, "HS", "ВЧ-полка");

    companion object {
        fun fromId(id: Int): PeqFilterKind = entries.firstOrNull { it.id == id } ?: PEAKING
    }
}

data class PeqBand(
    val kind: PeqFilterKind = PeqFilterKind.PEAKING,
    val freqHz: Float = 1000f,
    val gainDb: Float = 0f,
    val q: Float = 1.41f,
    val enabled: Boolean = true
)

data class PeqProfile(
    val name: String,
    val preampDb: Float,
    val bands: List<PeqBand>
)

fun defaultPeqBands(): List<PeqBand> = List(PEQ_BAND_COUNT) { i ->
    PeqBand(
        kind = PeqFilterKind.PEAKING,
        freqHz = DEFAULT_PEQ_FREQS[i],
        gainDb = 0f,
        q = 1.41f,
        enabled = true
    )
}

fun padPeqBands(bands: List<PeqBand>): List<PeqBand> {
    if (bands.size >= PEQ_BAND_COUNT) return bands.take(PEQ_BAND_COUNT)
    val defaults = defaultPeqBands()
    val result = bands.toMutableList()
    var idx = result.size
    while (result.size < PEQ_BAND_COUNT) {
        result.add(defaults[idx.coerceIn(defaults.indices)].copy(gainDb = 0f))
        idx++
    }
    return result
}

fun formatFreqHz(hz: Float): String = when {
    hz >= 1000f -> {
        val khz = hz / 1000f
        if (khz >= 10f || (khz * 10f).roundToInt() % 10 == 0) {
            String.format(Locale.US, "%.0f кГц", khz)
        } else {
            String.format(Locale.US, "%.1f кГц", khz)
        }
    }
    else -> "${hz.roundToInt()} Гц"
}

fun formatFreqShort(hz: Float): String = when {
    hz >= 1000f -> {
        val khz = hz / 1000f
        if ((khz * 10f).roundToInt() % 10 == 0) "${khz.roundToInt()}k"
        else String.format(Locale.US, "%.1fk", khz)
    }
    else -> "${hz.roundToInt()}"
}

fun formatDb(db: Float): String {
    val rounded = (db * 10f).roundToInt() / 10f
    val normalized = if (rounded == 0f) 0f else rounded
    return if (normalized > 0f) {
        String.format(Locale.US, "+%.1f дБ", normalized)
    } else {
        String.format(Locale.US, "%.1f дБ", normalized)
    }
}

val BUILTIN_PEQ_PRESETS: List<PeqProfile> = listOf(
    PeqProfile("Плоский", 0f, defaultPeqBands()),
    PeqProfile(
        name = "Harman НЧ",
        preampDb = -4.5f,
        bands = padPeqBands(
            listOf(
                PeqBand(PeqFilterKind.LOW_SHELF, 105f, 4.5f, 0.71f),
                PeqBand(PeqFilterKind.PEAKING, 250f, -1.0f, 1.4f),
                PeqBand(PeqFilterKind.PEAKING, 1000f, 0f, 1.41f),
                PeqBand(PeqFilterKind.PEAKING, 3000f, 1.5f, 1.6f),
                PeqBand(PeqFilterKind.HIGH_SHELF, 10000f, 0.5f, 0.71f)
            )
        )
    ),
    PeqProfile(
        name = "Вокал",
        preampDb = -3.0f,
        bands = padPeqBands(
            listOf(
                PeqBand(PeqFilterKind.LOW_SHELF, 90f, -1.5f, 0.71f),
                PeqBand(PeqFilterKind.PEAKING, 250f, -1.5f, 1.4f),
                PeqBand(PeqFilterKind.PEAKING, 1200f, 1.5f, 1.2f),
                PeqBand(PeqFilterKind.PEAKING, 2800f, 3.0f, 1.4f),
                PeqBand(PeqFilterKind.HIGH_SHELF, 9000f, 1.0f, 0.71f)
            )
        )
    ),
    PeqProfile(
        name = "Воздух",
        preampDb = -3.0f,
        bands = padPeqBands(
            listOf(
                PeqBand(PeqFilterKind.LOW_SHELF, 80f, 2.0f, 0.71f),
                PeqBand(PeqFilterKind.PEAKING, 500f, 0f, 1.41f),
                PeqBand(PeqFilterKind.PEAKING, 4000f, 1.0f, 1.8f),
                PeqBand(PeqFilterKind.HIGH_SHELF, 10000f, 3.0f, 0.71f)
            )
        )
    ),
    PeqProfile(
        name = "Тёплый",
        preampDb = -3.0f,
        bands = padPeqBands(
            listOf(
                PeqBand(PeqFilterKind.LOW_SHELF, 140f, 3.0f, 0.71f),
                PeqBand(PeqFilterKind.PEAKING, 400f, 1.0f, 1.2f),
                PeqBand(PeqFilterKind.PEAKING, 3500f, -1.5f, 1.6f),
                PeqBand(PeqFilterKind.HIGH_SHELF, 7000f, -2.0f, 0.71f)
            )
        )
    )
)

/**
 * Exact Robert Bristow-Johnson biquad magnitude evaluation matching the Rust f64 DSP core.
 */
object PeqResponse {
    private data class Coeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    )

    private fun design(band: PeqBand, sampleRate: Int): Coeffs? {
        if (!band.enabled || !band.freqHz.isFinite() || !band.gainDb.isFinite() || !band.q.isFinite()) {
            return null
        }
        val gainDb = band.gainDb.coerceIn(-15f, 15f).toDouble()
        if (kotlin.math.abs(gainDb) < 1e-4) return null
        val f0 = band.freqHz.toDouble()
        if (f0 < 10.0 || 2.0 * f0 >= sampleRate.toDouble()) return null
        val q = band.q.coerceIn(0.1f, 20.0f).toDouble()
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * f0 / sampleRate.toDouble()
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * q)

        val b0: Double
        val b1: Double
        val b2: Double
        val a0: Double
        val a1: Double
        val a2: Double
        when (band.kind) {
            PeqFilterKind.PEAKING -> {
                b0 = 1.0 + alpha * a
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * a
                a0 = 1.0 + alpha / a
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / a
            }
            PeqFilterKind.LOW_SHELF -> {
                val beta = 2.0 * sqrt(a) * alpha
                val ap1 = a + 1.0
                val am1 = a - 1.0
                b0 = a * (ap1 - am1 * cosW0 + beta)
                b1 = 2.0 * a * (am1 - ap1 * cosW0)
                b2 = a * (ap1 - am1 * cosW0 - beta)
                a0 = ap1 + am1 * cosW0 + beta
                a1 = -2.0 * (am1 + ap1 * cosW0)
                a2 = ap1 + am1 * cosW0 - beta
            }
            PeqFilterKind.HIGH_SHELF -> {
                val beta = 2.0 * sqrt(a) * alpha
                val ap1 = a + 1.0
                val am1 = a - 1.0
                b0 = a * (ap1 + am1 * cosW0 + beta)
                b1 = -2.0 * a * (am1 + ap1 * cosW0)
                b2 = a * (ap1 + am1 * cosW0 - beta)
                a0 = ap1 - am1 * cosW0 + beta
                a1 = 2.0 * (am1 - ap1 * cosW0)
                a2 = ap1 - am1 * cosW0 - beta
            }
        }
        if (!a0.isFinite() || kotlin.math.abs(a0) < 1e-18) return null
        val inv = 1.0 / a0
        return Coeffs(b0 * inv, b1 * inv, b2 * inv, a1 * inv, a2 * inv)
    }

    fun magnitudeDb(bands: List<PeqBand>, freqHz: Double, sampleRate: Int = 48000): Double {
        if (sampleRate < 8000 || freqHz <= 0.0) return 0.0
        val w = 2.0 * PI * freqHz / sampleRate.toDouble()
        val s = sin(0.5 * w)
        val phi = s * s
        var totalDb = 0.0
        for (band in bands.take(PEQ_BAND_COUNT)) {
            val c = design(band, sampleRate) ?: continue
            val bHalf = 0.5 * (c.b0 + c.b1 + c.b2)
            val aHalf = 0.5 * (1.0 + c.a1 + c.a2)
            val num = bHalf * bHalf - phi * (4.0 * c.b0 * c.b2 * (1.0 - phi) + c.b1 * (c.b0 + c.b2))
            val den = aHalf * aHalf - phi * (4.0 * c.a2 * (1.0 - phi) + c.a1 * (1.0 + c.a2))
            val magSq = max(num / max(den, 1e-24), 1e-24)
            totalDb += 10.0 * log10(magSq)
        }
        return totalDb
    }

    /** Computes the maximum positive boost (in dB) across 20 Hz .. 20 kHz for static headroom calculation. */
    fun peakBoostDb(bands: List<PeqBand>, sampleRate: Int = 48000): Float {
        val sr = sampleRate.coerceAtLeast(8000)
        val fMin = 20.0
        val fMax = (sr * 0.45).coerceAtMost(20000.0)
        if (fMax <= fMin) return 0f
        val logMin = ln(fMin)
        val logMax = ln(fMax)
        var peak = 0.0
        val steps = 128
        for (i in 0..steps) {
            val f = kotlin.math.exp(logMin + (logMax - logMin) * i / steps)
            val db = magnitudeDb(bands, f, sr)
            if (db > peak) peak = db
        }
        return peak.toFloat()
    }

    /** Suggests a static negative preamp (0.5 dB steps) that prevents clipping while keeping dynamic range untouched. */
    fun suggestPreampDb(bands: List<PeqBand>, sampleRate: Int = 48000): Float {
        val peak = peakBoostDb(bands, sampleRate)
        if (peak <= 0.05f) return 0f
        return -(ceil(peak * 2f) / 2f).coerceIn(0f, 18f)
    }
}

/**
 * Parser for EqualizerAPO / AutoEQ / Squiglink ParametricEQ.txt profiles.
 *
 * Example:
 * ```
 * Preamp: -6.2 dB
 * Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71
 * Filter 2: ON PK Fc 200 Hz Gain -2.3 dB Q 1.80
 * Filter 3: ON HSC Fc 10000 Hz Gain -1.5 dB Q 0.71
 * ```
 */
object AutoEqParser {
    private val preampRegex = Regex(
        """(?i)^\s*Preamp\s*:\s*([+-]?\d+(?:[.,]\d+)?)\s*(?:dB)?\s*$"""
    )
    private val filterRegex = Regex(
        """(?i)^\s*Filter(?:\s+\d+)?\s*:\s*(ON|OFF)\s+(PK|PEQ|LS|LSC|LSQ|HS|HSC|HSQ)\s+Fc\s+(\d+(?:[.,]\d+)?)\s*(?:Hz)?\s+Gain\s+([+-]?\d+(?:[.,]\d+)?)\s*(?:dB)?(?:\s+Q\s+(\d+(?:[.,]\d+)?))?"""
    )

    fun parse(text: String, fallbackName: String = "AutoEQ"): PeqProfile? {
        var explicitPreamp: Float? = null
        val parsed = mutableListOf<PeqBand>()

        for (rawLine in text.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue

            val preampMatch = preampRegex.find(line)
            if (preampMatch != null) {
                val db = preampMatch.groupValues[1].replace(',', '.').toFloatOrNull()
                if (db != null && db.isFinite()) {
                    explicitPreamp = db.coerceIn(-18f, 0f)
                }
                continue
            }

            val filterMatch = filterRegex.find(line)
            if (filterMatch != null) {
                val isOn = filterMatch.groupValues[1].equals("ON", ignoreCase = true)
                val typeToken = filterMatch.groupValues[2].uppercase(Locale.US)
                val kind = when (typeToken) {
                    "LS", "LSC", "LSQ" -> PeqFilterKind.LOW_SHELF
                    "HS", "HSC", "HSQ" -> PeqFilterKind.HIGH_SHELF
                    else -> PeqFilterKind.PEAKING
                }
                val freq = filterMatch.groupValues[3].replace(',', '.').toFloatOrNull() ?: continue
                val gain = filterMatch.groupValues[4].replace(',', '.').toFloatOrNull() ?: continue
                val defaultQ = if (kind == PeqFilterKind.PEAKING) 1.41f else 0.707f
                val q = filterMatch.groupValues[5].takeIf { it.isNotBlank() }
                    ?.replace(',', '.')
                    ?.toFloatOrNull()
                    ?: defaultQ

                if (freq.isFinite() && gain.isFinite() && q.isFinite()) {
                    parsed.add(
                        PeqBand(
                            kind = kind,
                            freqHz = freq.coerceIn(20f, 20000f),
                            gainDb = gain.coerceIn(-15f, 15f),
                            q = q.coerceIn(0.1f, 20f),
                            enabled = isOn
                        )
                    )
                }
            }
        }

        if (parsed.isEmpty()) return null

        val trimmed = if (parsed.size > PEQ_BAND_COUNT) {
            val active = parsed.filter { it.enabled && kotlin.math.abs(it.gainDb) >= 1e-4f }
            val rest = parsed.filterNot { it in active }
            (active + rest).take(PEQ_BAND_COUNT)
        } else {
            parsed
        }

        val bands = padPeqBands(trimmed)
        val preamp = explicitPreamp ?: PeqResponse.suggestPreampDb(bands)
        return PeqProfile(
            name = fallbackName.ifBlank { "AutoEQ" },
            preampDb = preamp.coerceIn(-18f, 0f),
            bands = bands
        )
    }

    fun export(profile: PeqProfile): String {
        val sb = StringBuilder()
        if (profile.name.isNotBlank()) {
            sb.append("# Overdose PEQ: ").append(profile.name.trim()).append('\n')
        }
        sb.append(String.format(Locale.US, "Preamp: %.1f dB\n", profile.preampDb.coerceIn(-18f, 0f)))
        profile.bands.take(PEQ_BAND_COUNT).forEachIndexed { idx, band ->
            val state = if (band.enabled) "ON" else "OFF"
            val typeCode = when (band.kind) {
                PeqFilterKind.PEAKING -> "PK"
                PeqFilterKind.LOW_SHELF -> "LSC"
                PeqFilterKind.HIGH_SHELF -> "HSC"
            }
            val freqStr = if (band.freqHz >= 100f || band.freqHz % 1f == 0f) {
                String.format(Locale.US, "%.0f", band.freqHz)
            } else {
                String.format(Locale.US, "%.1f", band.freqHz)
            }
            sb.append(
                String.format(
                    Locale.US,
                    "Filter %d: %s %s Fc %s Hz Gain %.1f dB Q %.2f\n",
                    idx + 1,
                    state,
                    typeCode,
                    freqStr,
                    band.gainDb,
                    band.q
                )
            )
        }
        return sb.toString().trimEnd()
    }
}

object PeqStore {
    private const val KEY_PEQ_V2 = "peq_v2"
    private const val KEY_PEQ_NAME = "peq_name"
    private const val KEY_SAVED_PROFILES = "peq_saved_profiles"
    private val LEGACY_FREQS = floatArrayOf(60f, 250f, 1000f, 4000f, 12000f)

    private fun bandsToJson(bands: List<PeqBand>): JSONArray {
        val arr = JSONArray()
        for (b in bands.take(PEQ_BAND_COUNT)) {
            arr.put(
                JSONObject()
                    .put("k", b.kind.id)
                    .put("f", b.freqHz.toDouble())
                    .put("g", b.gainDb.toDouble())
                    .put("q", b.q.toDouble())
                    .put("e", b.enabled)
            )
        }
        return arr
    }

    private fun jsonToBands(arr: JSONArray): List<PeqBand> {
        val list = mutableListOf<PeqBand>()
        for (i in 0 until arr.length().coerceAtMost(PEQ_BAND_COUNT)) {
            val obj = arr.getJSONObject(i)
            list.add(
                PeqBand(
                    kind = PeqFilterKind.fromId(obj.optInt("k", 0)),
                    freqHz = obj.optDouble("f", DEFAULT_PEQ_FREQS[i].toDouble()).toFloat()
                        .coerceIn(20f, 20000f),
                    gainDb = obj.optDouble("g", 0.0).toFloat().coerceIn(-15f, 15f),
                    q = obj.optDouble("q", 1.41).toFloat().coerceIn(0.1f, 20f),
                    enabled = obj.optBoolean("e", true)
                )
            )
        }
        return if (list.isNotEmpty()) padPeqBands(list) else defaultPeqBands()
    }

    fun loadBands(prefs: SharedPreferences): List<PeqBand> {
        val raw = prefs.getString(KEY_PEQ_V2, null)
        if (!raw.isNullOrBlank()) {
            runCatching {
                return jsonToBands(JSONArray(raw))
            }
        }

        // One-time migration from legacy 5-band fixed peaking EQ if user customized it.
        val legacyGains = List(5) { prefs.getFloat("band$it", 0f) }
        if (legacyGains.any { kotlin.math.abs(it) > 1e-4f }) {
            val migrated = legacyGains.mapIndexed { i, g ->
                PeqBand(PeqFilterKind.PEAKING, LEGACY_FREQS[i], g.coerceIn(-12f, 12f), 0.8f, true)
            }
            return padPeqBands(migrated)
        }
        return defaultPeqBands()
    }

    fun loadProfileName(prefs: SharedPreferences): String =
        prefs.getString(KEY_PEQ_NAME, "").orEmpty()

    fun save(
        prefs: SharedPreferences,
        enabled: Boolean,
        preamp: Float,
        bands: List<PeqBand>,
        profileName: String
    ) {
        prefs.edit()
            .putBoolean("eq", enabled)
            .putFloat("preamp", preamp)
            .putString(KEY_PEQ_V2, bandsToJson(bands).toString())
            .putString(KEY_PEQ_NAME, profileName)
            .apply()
    }

    fun loadSavedProfiles(prefs: SharedPreferences): List<PeqProfile> {
        val raw = prefs.getString(KEY_SAVED_PROFILES, null) ?: return emptyList()
        return runCatching {
            val root = JSONArray(raw)
            val result = mutableListOf<PeqProfile>()
            for (i in 0 until root.length()) {
                val obj = root.getJSONObject(i)
                val name = obj.optString("name").trim()
                if (name.isEmpty()) continue
                val preamp = obj.optDouble("preamp", 0.0).toFloat().coerceIn(-18f, 0f)
                val bandsArr = obj.optJSONArray("bands") ?: continue
                result.add(PeqProfile(name, preamp, jsonToBands(bandsArr)))
            }
            result
        }.getOrDefault(emptyList())
    }

    fun saveSavedProfiles(prefs: SharedPreferences, profiles: List<PeqProfile>) {
        val root = JSONArray()
        for (p in profiles) {
            root.put(
                JSONObject()
                    .put("name", p.name)
                    .put("preamp", p.preampDb.toDouble())
                    .put("bands", bandsToJson(p.bands))
            )
        }
        prefs.edit().putString(KEY_SAVED_PROFILES, root.toString()).apply()
    }
}
