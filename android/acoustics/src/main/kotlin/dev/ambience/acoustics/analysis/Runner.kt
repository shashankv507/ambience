package dev.ambience.acoustics.analysis

/** Analysis result: findings (most severe first) + metrics for later stages. */
class AnalysisReport(val findings: List<Finding>, val metrics: Map<String, Any?>) {
    @Suppress("UNCHECKED_CAST")
    val protectedBands: List<Pair<Double, Double>> get() = (metrics["protected_bands"] as List<Pair<Double, Double>>?) ?: emptyList()
    val lowCutoffHz: Double? get() = metrics["low_cutoff_hz"] as Double?
    val correctionUpperHz: Double? get() = metrics["correction_upper_hz"] as Double?

    fun byKind(kind: String) = findings.filter { it.kind == kind }
}

/** Ordered pass registry (extension point): add a pass here or pass a custom list to [Analysis.run]. */
object Analysis {
    val DEFAULT_PASSES: List<Pair<String, AnalysisPass>> = listOf(
        "quality" to QualityPass,
        "bandwidth" to BandwidthPass,
        "decay" to DecayPass(),
        "schroeder" to SchroederPass(),
        "spread" to SpreadPass,
        "modes" to ModesPass(),
        "nulls" to NullsPass(),
    )

    fun run(ctx: AnalysisContext, passes: List<AnalysisPass> = DEFAULT_PASSES.map { it.second }): AnalysisReport {
        val findings = passes.flatMap { it.run(ctx) }
            .sortedWith(compareBy<Finding>({ -it.severity.rank }, { it.frequencyHz ?: 0.0 }))
        return AnalysisReport(findings, LinkedHashMap(ctx.metrics))
    }
}
