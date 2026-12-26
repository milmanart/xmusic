package win.milmanart.xmusic.audio.dsp

/**
 * Complete equalizer state: the selected preset id plus the remembered custom curve.
 *
 * Modeled after the desktop settings' `eq_preset` + `eq_custom` pair, but usable as one value:
 *  - a built-in preset id (`"flat"`, `"clarity"`, …) plays the preset's exact gains while
 *    remembering [customGains] for when the user switches to custom;
 *  - [EqPresets.CUSTOM] plays [customGains];
 *  - an unknown preset id resolves to `"flat"` (see [effectivePresetId]), like Python settings.
 *
 * [customGains] passed to the primary constructor is stored as-is and normalised lazily by
 * [gains]; prefer [preset], [custom], [parse], [withPreset], [withCustomGains] and [withBandGain].
 */
data class EqProfile(
    val presetId: String = EqPresets.FLAT,
    val customGains: List<Double> = EqPresets.flat.gains,
) {
    /** Preset id with unknown values resolved to "flat"; "custom" means [customGains] is active. */
    val effectivePresetId: String get() = EqPresets.normalizeId(presetId)

    val isCustom: Boolean get() = effectivePresetId == EqPresets.CUSTOM

    /** Active built-in preset, or null for custom. */
    val preset: EqPreset? get() = EqPresets.find(effectivePresetId)

    /**
     * Effective ten band gains in dB: the preset's exact gains when a preset is selected,
     * otherwise [customGains] clamped/rounded to 0.1 dB via [parseGains].
     */
    fun gains(): List<Double> {
        if (isCustom) return parseGains(customGains)
        return (preset ?: EqPresets.flat).gains
    }

    /** Alias for [gains]. */
    val gainsDb: List<Double> get() = gains()

    /** Preamp in dB for the effective curve: -largest boost, or 0.0 when nothing is boosted. */
    val preampDb: Double get() = EqBands.preampDb(gains())

    /** True when every effective band is within ±0.05 dB of 0 (EQ bypass). */
    val isFlat: Boolean get() = EqBands.isFlat(gains())

    /** Switches to a named preset ("custom" keeps the remembered curve); unknown ids become flat. */
    fun withPreset(id: String): EqProfile = copy(presetId = EqPresets.normalizeId(id))

    /** Switches to custom mode with [gains] clamped and rounded to 0.1 dB. */
    fun withCustomGains(gains: List<Double>): EqProfile =
        copy(presetId = EqPresets.CUSTOM, customGains = parseGains(gains))

    /**
     * Edits one band and switches to custom mode. The base curve is the current effective curve,
     * so moving a slider while a preset is selected starts from that preset's gains.
     */
    fun withBandGain(index: Int, gainDb: Double): EqProfile {
        require(index in 0 until EqBands.COUNT) { "band index $index out of range 0..${EqBands.COUNT - 1}" }
        val updated = gains().toMutableList()
        updated[index] = normalizeGainDb(gainDb)
        return copy(presetId = EqPresets.CUSTOM, customGains = updated)
    }

    /** Effective gains formatted like Python's `eq_custom` string, e.g. `"0,3,-2,…"`. */
    fun serializeGains(): String = formatGains(gains())

    /**
     * Canonical single-line form `"<effectivePresetId>|<customGains>"`, e.g.
     * `"clarity|0,0,0,0,0,0,0,0,0,0"` or `"custom|0,3,-2,0,0,0,0,0,0,0"`.
     * The remembered custom curve is always included, so a profile round-trips losslessly.
     */
    fun serialize(): String = "$effectivePresetId|${formatGains(customGains)}"

    companion object {
        /** Profile for preset [id] (unknown -> flat) with flat remembered custom gains. */
        fun preset(id: String): EqProfile = EqProfile(EqPresets.normalizeId(id), EqPresets.flat.gains)

        /** Custom profile with [gains] clamped/rounded to ten values. */
        fun custom(gains: List<Double>): EqProfile = EqProfile(EqPresets.CUSTOM, parseGains(gains))

        /**
         * Parses [serialize] output. Also accepts:
         *  - a bare preset id (`"clarity"`) or `"custom"` -> that preset with flat custom gains;
         *  - a bare gains CSV (`"0,3,-2,…"`, legacy `eq_custom`) -> custom profile;
         *  - anything else -> the flat profile.
         */
        fun parse(text: String?): EqProfile {
            val raw = text?.trim().orEmpty()
            if (raw.isEmpty()) return EqProfile()
            val separator = raw.indexOf('|')
            if (separator >= 0) {
                val id = EqPresets.normalizeId(raw.substring(0, separator))
                return EqProfile(id, parseGains(raw.substring(separator + 1)))
            }
            if (raw == EqPresets.CUSTOM || EqPresets.find(raw) != null) {
                return EqProfile(raw, EqPresets.flat.gains)
            }
            if (looksLikeGainList(raw)) return EqProfile(EqPresets.CUSTOM, parseGains(raw))
            return EqProfile()
        }

        /** Two-field factory matching Python settings' `eq_preset` + `eq_custom` values. */
        fun parse(presetId: String?, customGains: String?): EqProfile =
            EqProfile(EqPresets.normalizeId(presetId), parseGains(customGains))

        private fun looksLikeGainList(text: String): Boolean =
            text.split(',').any { token ->
                val trimmed = token.trim()
                trimmed.isNotEmpty() && (trimmed.toDoubleOrNull() != null || isNonFiniteWord(trimmed))
            }

        private fun isNonFiniteWord(token: String): Boolean = when (token.lowercase()) {
            "nan", "+nan", "-nan", "inf", "+inf", "-inf", "infinity", "+infinity", "-infinity" -> true
            else -> false
        }
    }
}
