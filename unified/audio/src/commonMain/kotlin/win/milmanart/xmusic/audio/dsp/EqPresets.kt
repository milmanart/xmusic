package win.milmanart.xmusic.audio.dsp

/** A named EQ preset: stable persistence id, bilingual display titles and exact ten band gains (dB). */
data class EqPreset(
    val id: String,
    val titleRu: String,
    val titleEn: String,
    val gains: List<Double>,
) {
    /** Alias for [gains] with an explicit unit. */
    val gainsDb: List<Double> get() = gains

    /** Display title in Russian (default) or English. */
    fun title(russian: Boolean = true): String = if (russian) titleRu else titleEn
}

/**
 * Registry of built-in EQ presets, mirroring `xmusic/audio/eq.py` PRESETS (ids, Russian titles
 * and exact gain tuples), plus English titles for localisation. "custom" is a valid profile id
 * but not a preset and is therefore not part of [all].
 */
object EqPresets {
    const val FLAT: String = "flat"
    const val CLARITY: String = "clarity"
    const val BASS: String = "bass"
    const val LOUD: String = "loud"
    const val VOCAL: String = "vocal"
    const val ACOUSTIC: String = "acoustic"
    const val ELECTRONIC: String = "electronic"
    const val CUSTOM: String = "custom"

    val flat = EqPreset(
        FLAT, "Выкл", "Off",
        listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
    )
    val clarity = EqPreset(
        CLARITY, "Чёткость", "Clarity",
        listOf(0.0, 0.0, 0.0, -1.0, -1.0, 0.0, 1.5, 3.0, 4.0, 4.5),
    )
    val bass = EqPreset(
        BASS, "Басы", "Bass",
        listOf(6.0, 5.0, 3.5, 1.5, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
    )
    val loud = EqPreset(
        LOUD, "Громко", "Loud",
        listOf(5.0, 4.0, 2.0, 0.0, -1.0, -1.0, 0.0, 2.0, 4.0, 5.0),
    )
    val vocal = EqPreset(
        VOCAL, "Вокал", "Vocal",
        listOf(-2.0, -2.0, -1.0, 0.0, 2.0, 3.0, 3.0, 2.0, 0.0, -1.0),
    )
    val acoustic = EqPreset(
        ACOUSTIC, "Акустика", "Acoustic",
        listOf(3.0, 3.0, 2.0, 1.0, 1.0, 1.0, 2.0, 3.0, 3.0, 2.0),
    )
    val electronic = EqPreset(
        ELECTRONIC, "Электроника", "Electronic",
        listOf(5.0, 4.0, 1.0, 0.0, -2.0, 1.0, 0.0, 1.0, 4.0, 5.0),
    )

    /** Presets in the same order as the Python registry (without "custom"). */
    val all: List<EqPreset> = listOf(flat, clarity, bass, loud, vocal, acoustic, electronic)

    private val byId: Map<String, EqPreset> = all.associateBy { it.id }

    val ids: List<String> get() = all.map { it.id }

    /** Finds a built-in preset by id; null for unknown ids, null and "custom". */
    fun find(id: String?): EqPreset? {
        if (id == null) return null
        return byId[id.trim()]
    }

    operator fun get(id: String?): EqPreset? = find(id)

    /**
     * Resolves a persisted preset id: known ids and "custom" are kept (trimmed),
     * anything else falls back to "flat", matching Python settings normalisation.
     */
    fun normalizeId(id: String?): String {
        val trimmed = id?.trim().orEmpty()
        return if (trimmed == CUSTOM || trimmed in byId) trimmed else FLAT
    }

    /** Gains for a preset id; unknown ids and "custom" yield all zeros (use an EqProfile for custom curves). */
    fun gainsOf(id: String?): List<Double> = find(id)?.gains ?: flatGains()
}
