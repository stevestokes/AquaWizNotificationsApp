package app.aquawiznotifier

enum class ChartSeries(val label: String, private val lightColor: Int, val defaultVisible: Boolean) {
    KH("KH", 0xFF5B34FF.toInt(), true),
    PH("pH", 0xFF3BBF5B.toInt(), true),
    PH_OPEN_AIR("pH(O)", 0xFF287DF0.toInt(), true),
    DELTA("ΔpH", 0xFFF07818.toInt(), false),
    DOSE("Dose (mL)", 0xFFE5BD00.toInt(), false),
    APEX_PH("Apex pH", 0xFF914506.toInt(), false),
    TRIDENT_ALK("T Alk", 0xFF007E85.toInt(), false),
    TRIDENT_CA("T Ca", 0xFFB23469.toInt(), false),
    TRIDENT_MG("T Mg", 0xFF526778.toInt(), false);

    val ppm get() = this == TRIDENT_CA || this == TRIDENT_MG
    val trident get() = ppm || this == TRIDENT_ALK

    val color: Int get() = if (!AppAppearance.dark) lightColor else when (this) {
        APEX_PH -> 0xFFFFCE94.toInt()
        TRIDENT_ALK -> 0xFF4FE6DB.toInt()
        TRIDENT_CA -> 0xFFFF91B9.toInt()
        TRIDENT_MG -> 0xFFC1DDF5.toInt()
        KH -> 0xFFA58CFF.toInt()
        PH -> 0xFF67DC86.toInt()
        PH_OPEN_AIR -> 0xFF70B0FF.toInt()
        DELTA -> 0xFFFFAA5B.toInt()
        DOSE -> 0xFFFFD84D.toInt()
    }

    fun value(m: Measurement): Double? = when (this) {
        APEX_PH -> m.apexPh
        TRIDENT_ALK -> m.trident?.alk
        TRIDENT_CA -> m.trident?.ca
        TRIDENT_MG -> m.trident?.mg
        KH -> m.kh
        PH -> m.ph
        PH_OPEN_AIR -> m.phOpenAir
        DELTA -> m.deltaPh
        DOSE -> m.doseMl
    }
}

enum class ChartLineStyle { SOLID, DASHED, DOTTED }

object ChartBounds {
    fun calculate(
        items: List<Measurement>, low: Double?, high: Double?,
        visible: Set<ChartSeries> = setOf(ChartSeries.KH), target: Double? = null, calibrationLevels: List<Double> = emptyList(),
    ): Pair<Double, Double> {
        val values = items.flatMap { m -> visible.filter { !it.ppm && it != ChartSeries.DELTA && it != ChartSeries.DOSE }.mapNotNull { it.value(m) } }
            .filter { it.isFinite() }.toMutableList()
        if (low != null && high != null && low.isFinite() && high.isFinite() && low <= high) {
            values += low
            values += high
        }
        target?.takeIf { it.isFinite() }?.let { values += it }
        values += calibrationLevels.filter { it.isFinite() && it > 0 }
        // Tight, linear bounds retain the target band and every enabled KH/pH line.
        // Each edge receives only 0.2 padding, rather than fixed empty bands.
        return ((values.minOrNull() ?: 7.0) - 0.2) to ((values.maxOrNull() ?: 9.0) + 0.2)
    }
    fun secondary(items: List<Measurement>, visible: Set<ChartSeries>): Pair<Double, Double> {
        val enabled = visible.filter { it == ChartSeries.DELTA || it == ChartSeries.DOSE }
        // Keep the right scale available even before either secondary line is enabled.
        val series = enabled.ifEmpty { listOf(ChartSeries.DELTA, ChartSeries.DOSE) }
        val values = items.flatMap { m -> series.mapNotNull { it.value(m) } }.filter { it.isFinite() }.toMutableList()
        if (values.isEmpty()) return -0.2 to 0.2
        if (ChartSeries.DOSE in series) values += 0.0
        val low = values.minOrNull()!!; val high = values.maxOrNull()!!
        val padding = maxOf(0.02, (high - low) * 0.1)
        return (low - padding) to (high + padding)
    }

}
