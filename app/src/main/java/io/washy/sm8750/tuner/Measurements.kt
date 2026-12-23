package io.washy.sm8750.tuner

import android.content.Context
import androidx.annotation.StringRes
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class Level(
    val domain: Int,
    val index: Int,
    val khz: Int,
    val microwatts: Int,
    val coefficient: Long?,
) {
    val millivolts: Int?
        get() {
            val denominator = (coefficient ?: return null) * khz
            val mV = (sqrt(microwatts * 1e9 / denominator) / 4).roundToInt() * 4
            return mV.takeIf { denominator * it * it / 1_000_000_000 == microwatts.toLong() }
        }
}

internal enum class PlanState {
    STOCK_UNMODIFIED,
    CDT_WRITTEN,
    CDT_RECOVERY_REQUIRED,
    EXTERNAL_RUNTIME,
    CORRUPT_CDT,
}

internal enum class BaselineSource {
    CURRENT_STOCK,
    PERSISTED,
    NONE,
}

internal data class DevicePlan(
    val bootId: String,
    val state: PlanState,
    val cdtDisk: String,
    val cdtKey7: String,
    val hasCdtBackup: Boolean,
    val cdtPlatform: String,
    val bootCdt: String,
    val bootPlatformInfo: String,
    val apnsSlot: String,
    val baselineSource: BaselineSource,
    val online: Set<Int>,
    val baseline: List<Level>?,
    val current: List<Level>,
    val topology: CpuTopology = CpuTopology.DUAL_6_2,
    val planModel: String? = null,
    val estimatedScmiVoltage: Boolean = false,
    val cdtFlashSupported: Boolean = true,
    val cdtPendingReboot: Boolean = false,
    val baselinePreviousBoot: Boolean = false,
    val xblCdt: String = "unknown",
)

internal enum class ModuleAvailability {
    UNAVAILABLE, CANDIDATE, AVAILABLE;

    companion object {
        fun parse(value: String) = when (value) {
            "1" -> AVAILABLE
            "candidate" -> CANDIDATE
            else -> UNAVAILABLE
        }
    }
}

internal data class BenchmarkDevice(
    val bootId: String,
    val online: Set<Int>,
    val frequencies: Map<Int, List<Int>>,
    val fixedModule: ModuleAvailability,
    val voltageModule: ModuleAvailability = ModuleAvailability.UNAVAILABLE,
    val topology: CpuTopology = CpuTopology.DUAL_6_2,
) {
    val canAttemptFixed get() = fixedModule != ModuleAvailability.UNAVAILABLE
    val voltagePlanSupported get() = voltageModule == ModuleAvailability.AVAILABLE

    // Availability is re-evaluated on refresh. It does not change past measurements.
    fun sameCpuConfiguration(other: BenchmarkDevice?): Boolean =
        other != null && bootId == other.bootId && topology == other.topology &&
            online == other.online && frequencies == other.frequencies

    fun afterVoltageRead(success: Boolean): BenchmarkDevice {
        if (voltageModule != ModuleAvailability.CANDIDATE) return this
        return copy(voltageModule = if (success) ModuleAvailability.AVAILABLE else ModuleAvailability.UNAVAILABLE)
    }
}

private class CpuReport(val lines: List<String>) {
    fun field(name: String) = lines.single { it.startsWith("$name ") }.removePrefix("$name ")

    fun optionalField(name: String) = lines.singleOrNull { it.startsWith("$name ") }?.removePrefix("$name ")

    // Legacy SM8750 reports omit PLAN_MODEL. This default is for decoding only.
    val model = optionalField("PLAN_MODEL") ?: "SM8750"
    val profile = PlatformProfile.forSocModel(model)
    val topology = optionalField("TOPOLOGY")?.let(CpuTopology::parse) ?: profile.defaultTopology
    val online = field("ONLINE").split(',').flatMap { range ->
        range.substringBefore('-').toInt()..range.substringAfter('-', range).toInt()
    }.toSet()
}

internal fun parseBenchmarkDevice(output: String, context: Context): BenchmarkDevice =
    parseBenchmarkDevice(output) { id, args -> context.localizedString(id, *args) }

internal fun parseBenchmarkDevice(
    output: String,
    str: (Int, Array<out Any>) -> String = { id, args -> "res#$id(${args.joinToString()})" },
): BenchmarkDevice = with(CpuReport(output.lineSequence().map(String::trim).toList())) {
    val bootId = field("BOOT")
    require(bootId.isNotBlank() && online.isNotEmpty() && online.all { it in topology.allCores }) {
        str(R.string.error_cpu_topology_incomplete, emptyArray())
    }
    val activeClusters = topology.clusters.filter { cluster -> cluster.cores.any { it in online } }
    val frequencies = activeClusters.associate { cluster ->
        val points = field("POLICY ${cluster.policy}").split(Regex("\\s+")).map(String::toInt)
        require(points.isNotEmpty() && points.all { it > 0 }) {
            str(R.string.error_policy_freq_invalid, arrayOf(cluster.policy))
        }
        cluster.domain to points.distinct().sorted()
    }
    BenchmarkDevice(
        bootId = bootId,
        online = online,
        frequencies = frequencies,
        fixedModule = ModuleAvailability.parse(field("FIXED")),
        voltageModule = ModuleAvailability.parse(field("VOLTAGE")),
        topology = topology,
    )
}

internal fun List<Level>.frequenciesByDomain(): Map<Int, List<Int>> = groupBy(Level::domain, Level::khz)

internal enum class FrequencyMode(val argument: String) {
    MAX("max"),
    FIXED("fixed"),
    SYSTEM("system"),
}

internal enum class WorkloadKind(val argument: String, @param:StringRes val labelRes: Int) {
    MIXED("mixed", R.string.workload_mixed),
    INT("int", R.string.workload_int),
    FP("fp", R.string.workload_fp),
}

internal data class LoadConfig(
    val cores: Set<Int>,
    val threads: Int,
    val seconds: Int,
    val mode: FrequencyMode,
    val targets: Map<Int, Int>,
    val workload: WorkloadKind = WorkloadKind.MIXED,
    val topology: CpuTopology = CpuTopology.DUAL_6_2,
) {
    val activeDomains: Set<Int> get() = cores.mapNotNull { topology.clusterForCore(it)?.domain }.toSet()
    val valid: Boolean
        get() = cores.isNotEmpty() && cores.all { it in topology.allCores } &&
            threads in cores.size..32 && seconds in 5..3600 &&
            (mode != FrequencyMode.FIXED || targets.keys == activeDomains)
    val mask: Int get() = cores.fold(0) { mask, core -> mask or (1 shl core) }
}

internal data class CoreLoad(
    val core: Int,
    val threads: Int,
    val busyNs: Long,
    val iterations: Long,
    val cycles: Long,
    val intOps: Long = 0L,
    val fpOps: Long = 0L,
) {
    val activeMhz: Double? get() = cycles.takeIf { it > 0 && busyNs > 0 }?.let { it * 1000.0 / busyNs }
}

internal data class PolicyLoad(
    val minLimit: Int,
    val maxLimit: Int,
    val lowestFloor: Int,
    val highestFloor: Int,
    val residency: Map<Int, Long>,
) {
    val weightedAvgMhz: Double
        get() {
            val total = residency.values.sum().toDouble()
            if (total <= 0.0) return 0.0
            return residency.entries.sumOf { (khz, ticks) -> (ticks / total) * (khz / 1000.0) }
        }
}

internal data class PvcSample(
    val domain: Int,
    val khz: Int,
    val medianMv: Int,
    val count: Int,
)

internal enum class PvcCaptureStatus(@param:StringRes val labelRes: Int) {
    OK(R.string.pvc_status_ok),
    EMPTY(R.string.pvc_status_empty),
    UNSUPPORTED(R.string.pvc_status_unsupported),
    BUSY(R.string.pvc_status_busy),
    SKIPPED(R.string.pvc_status_skipped),
}

internal enum class VoltageSourceKind(@param:StringRes val labelRes: Int) {
    PVC_MEASURED(R.string.voltage_source_pvc),
    MIXED(R.string.voltage_source_mixed),
    SCMI_MODEL(R.string.voltage_source_scmi),
    UNAVAILABLE(R.string.voltage_source_unavailable),
}

internal data class LoadStats(
    val elapsedNs: Long,
    val intWallNs: Long,
    val fpWallNs: Long,
    val cores: List<CoreLoad>,
    val policies: Map<Int, PolicyLoad>,
    val pvcStatus: PvcCaptureStatus,
    val pvcSamples: List<PvcSample>,
)

internal data class CoreStressDetail(
    val core: Int,
    val busyPercent: Double,
    val intGiops: Double?,
    val fpGflops: Double?,
    val activeMhz: Double?,
    val clockStretched: Boolean,
)

internal data class ClusterStressSummary(
    val rmsVoltageMv: Double?,
    val nominalWeightedMhz: Double,
    val meanActiveMhz: Double?,
    val pvcShare: Double,
)

internal data class StressSummary(
    val cores: List<CoreStressDetail>,
    val clusters: Map<Int, ClusterStressSummary>,
    val totalIntGiops: Double?,
    val totalFpGflops: Double?,
    val overallSource: VoltageSourceKind,
    val anyClockStretch: Boolean,
)

internal data class LoadRun(
    val config: LoadConfig,
    val plan: List<Level>,
    val stats: LoadStats,
    val thermalStart: Int?,
    val thermalEnd: Int?,
) {
    val summary: StressSummary by lazy { computeStressSummary(plan, stats, config.topology) }
}

private fun voltageSourceForCoverage(cov: Double, hasPlan: Boolean): VoltageSourceKind = when {
    cov >= 0.80 -> VoltageSourceKind.PVC_MEASURED
    cov > 0.0 -> VoltageSourceKind.MIXED
    hasPlan -> VoltageSourceKind.SCMI_MODEL
    else -> VoltageSourceKind.UNAVAILABLE
}

internal fun computeStressSummary(
    plan: List<Level>,
    stats: LoadStats,
    topology: CpuTopology = CpuTopology.DUAL_6_2,
): StressSummary {
    val levelsByDomain = plan.groupBy { it.domain }.mapValues { (_, list) -> list.associateBy { it.khz } }
    val pvcByDomain = stats.pvcSamples.groupBy { it.domain }.mapValues { (_, list) -> list.associateBy { it.khz } }

    val details = stats.cores.map { core ->
        val weightedNomMhz = stats.policies.getValue(topology.domainForCore(core.core)).weightedAvgMhz
        val busyRatio = (core.busyNs.toDouble() / stats.elapsedNs).coerceIn(0.0, 1.0)
        val activeMhz = core.activeMhz
        val stretchRatio = if (activeMhz != null && weightedNomMhz > 0.0) {
            (activeMhz / weightedNomMhz).coerceIn(0.1, 1.0)
        } else 1.0
        val stretched = activeMhz != null && stretchRatio < 0.94
        val intGiops = if (stats.intWallNs > 0L && core.intOps > 0L) core.intOps / stats.intWallNs.toDouble() else null
        val fpGflops = if (stats.fpWallNs > 0L && core.fpOps > 0L) core.fpOps / stats.fpWallNs.toDouble() else null
        CoreStressDetail(
            core = core.core,
            busyPercent = 100.0 * busyRatio,
            intGiops = intGiops,
            fpGflops = fpGflops,
            activeMhz = activeMhz,
            clockStretched = stretched,
        )
    }

    val clusters = details.groupBy { topology.domainForCore(it.core) }.mapValues { (domain, items) ->
        val policy = stats.policies.getValue(domain)
        val totalTicks = policy.residency.values.sum()
        var pvcTicks = 0L
        var coveredTicks = 0L
        var weightedV2 = 0.0
        for ((khz, ticks) in policy.residency) {
            if (ticks <= 0) continue
            val pvc = pvcByDomain[domain]?.get(khz)?.takeIf { it.count >= 2 }
            val mv = pvc?.medianMv ?: levelsByDomain[domain]?.get(khz)?.millivolts ?: continue
            if (pvc != null) pvcTicks += ticks
            coveredTicks += ticks
            weightedV2 += ticks.toDouble() * mv * mv
        }
        val activeVals = items.mapNotNull { it.activeMhz }
        ClusterStressSummary(
            rmsVoltageMv = if (totalTicks > 0 && coveredTicks == totalTicks) sqrt(weightedV2 / totalTicks) else null,
            nominalWeightedMhz = policy.weightedAvgMhz,
            meanActiveMhz = activeVals.takeIf { it.isNotEmpty() }?.average(),
            pvcShare = if (totalTicks > 0) pvcTicks.toDouble() / totalTicks else 0.0,
        )
    }

    val totalIntGiops = if (details.any { it.intGiops != null }) details.sumOf { it.intGiops ?: 0.0 } else null
    val totalFpGflops = if (details.any { it.fpGflops != null }) details.sumOf { it.fpGflops ?: 0.0 } else null
    val measuredClusters = clusters.values.filter { it.rmsVoltageMv != null }
    return StressSummary(
        cores = details,
        clusters = clusters,
        totalIntGiops = totalIntGiops,
        totalFpGflops = totalFpGflops,
        overallSource = if (measuredClusters.isEmpty()) VoltageSourceKind.UNAVAILABLE
            else voltageSourceForCoverage(measuredClusters.map { it.pvcShare }.average(), plan.isNotEmpty()),
        anyClockStretch = details.any { it.clockStretched },
    )
}

private data class ScmiPlanRow(val level: Level, val levelIndex: Int)

private fun List<ScmiPlanRow>.hasValidIndices(): Boolean {
    // Keep Level.index in query order even when firmware numbers the highest frequency zero.
    val descending = first().levelIndex != 0
    return indices.all { i ->
        val expected = if (descending) lastIndex - i else i
        this[i].level.index == i && this[i].levelIndex == expected
    }
}

internal fun parsePlan(output: String, context: Context): DevicePlan =
    parsePlan(output) { id, args -> context.localizedString(id, *args) }

internal fun parsePlan(
    output: String,
    str: (Int, Array<out Any>) -> String = { id, args -> "res#$id(${args.joinToString()})" },
): DevicePlan = with(CpuReport(output.lines())) {
    val expectedDomains = topology.domains
    val inferVoltageModel = profile.voltageModels.size > 1

    fun rows(name: String): List<Level> {
        val start = lines.indexOf("BEGIN $name")
        require(start >= 0) { str(R.string.error_scmi_plan_missing, emptyArray()) }
        val records = lines.drop(start + 1).takeWhile { !it.startsWith("BEGIN ") && it != "END" }
            .filter { line ->
                val comma = line.indexOf(',')
                comma > 0 && line.substring(0, comma).toIntOrNull()?.let { it in expectedDomains } == true
            }
            .map {
                val p = it.split(',').map(String::toInt)
                require(p.size == 7 && p[3] > 0 && p[5] > 0)
                ScmiPlanRow(Level(p[0], p[1], p[5], p[3], coefficient = null), levelIndex = p[6])
            }
            .sortedWith(compareBy({ it.level.domain }, { it.level.index }))
        val domains = records.groupBy { it.level.domain }
        val requiredCount = profile.fixedLevelCountPerDomain
        require(domains.keys == expectedDomains && domains.values.all { domain ->
            (requiredCount == null || domain.size == requiredCount) &&
                domain.isNotEmpty() &&
                domain.hasValidIndices() &&
                domain.zipWithNext().all { (a, b) -> a.level.khz < b.level.khz }
        }) { str(R.string.error_scmi_plan_incomplete, emptyArray()) }
        return records.map { it.level }
    }

    val reported = rows("current")
    val (chosenModel, current) = if (inferVoltageModel) {
        // Accept a coefficient model only when it uniquely explains the complete reported plan.
        profile.voltageModels
            .map { candidate -> candidate to candidate.apply(reported) }
            .singleOrNull { (_, plan) -> plan.all { it.millivolts != null } }
            ?: (null to reported)
    } else {
        val single = profile.voltageModels.single()
        single to single.apply(reported)
    }
    if (profile.strictVoltageModel) require(current.all { it.millivolts != null }) {
        str(R.string.error_scmi_model_invalid, arrayOf(profile.family))
    }
    val state = PlanState.valueOf(field("STATE").uppercase())
    val declaredBaselineSource = BaselineSource.valueOf(field("BASELINE_SOURCE").uppercase())
    val baseline = when (declaredBaselineSource) {
        BaselineSource.CURRENT_STOCK -> current
        BaselineSource.PERSISTED -> chosenModel?.let { activeModel ->
            runCatching { activeModel.apply(rows("baseline")) }.getOrNull()
                ?.takeIf { baseline ->
                    baseline.map { it.domain to it.khz } == current.map { it.domain to it.khz } &&
                        (!(inferVoltageModel || profile.strictVoltageModel) || baseline.all { it.millivolts != null })
                }
        }
        BaselineSource.NONE -> null
    }
    require(lines.contains("END")) { str(R.string.error_scmi_read_incomplete, emptyArray()) }

    DevicePlan(
        bootId = field("BOOT"),
        state = state,
        cdtDisk = field("CDT_DISK"),
        cdtKey7 = field("CDT_KEY7"),
        hasCdtBackup = field("CDT_HAS_BACKUP") == "1",
        cdtPlatform = field("CDT_PLATFORM"),
        bootCdt = field("BOOT_CDT"),
        xblCdt = optionalField("XBL_CDT") ?: "unknown",
        bootPlatformInfo = field("BOOT_PLATFORM_INFO"),
        apnsSlot = field("APNS_SLOT"),
        baselineSource = if (baseline == null) BaselineSource.NONE else declaredBaselineSource,
        online = online,
        baseline = baseline,
        current = current,
        topology = topology,
        planModel = model,
        estimatedScmiVoltage = profile.estimatedScmiVoltage,
        cdtFlashSupported = optionalField("CDT_FLASH_SUPPORTED")?.let { it == "1" } ?: !profile.strictVoltageModel,
        baselinePreviousBoot = optionalField("BASELINE_PREVIOUS_BOOT") == "1",
        cdtPendingReboot = optionalField("CDT_PENDING_REBOOT") == "1",
    )
}

internal fun parseLoadStats(
    output: String,
    config: LoadConfig,
    frequencies: Map<Int, List<Int>>,
    allowExtraFrequencies: Boolean = false,
    context: Context,
): LoadStats? = parseLoadStats(output, config, frequencies, allowExtraFrequencies) { id, args ->
    context.localizedString(id, *args)
}

internal fun parseLoadStats(
    output: String,
    config: LoadConfig,
    frequencies: Map<Int, List<Int>>,
    allowExtraFrequencies: Boolean = false,
    str: (Int, Array<out Any>) -> String = { id, args -> "res#$id(${args.joinToString()})" },
): LoadStats? {
    val lines = output.lines()
    if ("STOPPED" in lines) return null
    require("DONE" in lines && "FINISH" in lines) { str(R.string.error_load_incomplete, emptyArray()) }
    return parseLoadStatsLines(lines, config, frequencies, allowExtraFrequencies, str)
}

private fun parseLoadStatsLines(
    lines: List<String>,
    config: LoadConfig,
    frequencies: Map<Int, List<Int>>,
    allowExtraFrequencies: Boolean,
    str: (Int, Array<out Any>) -> String,
): LoadStats {
    val topology = config.topology
    val timeParts = lines.single { it.startsWith("TIME ") }.split(' ').drop(1).map(String::toLong)
    val elapsed = timeParts[0]
    val intWallNs = timeParts.getOrElse(1) { 0L }
    val fpWallNs = timeParts.getOrElse(2) { 0L }
    require(elapsed > 0) { str(R.string.error_load_duration_invalid, emptyArray()) }

    val cores = lines.filter { it.startsWith("CPU ") }.map { line ->
        val parts = line.split(' ')
        require(parts.size >= 13) { str(R.string.error_load_core_fields_incomplete, emptyArray()) }
        val workload = parts.subList(7, 13).map(String::toLong)
        CoreLoad(
            core = parts[1].toInt(),
            threads = parts[2].toInt(),
            busyNs = parts[3].toLong(),
            iterations = parts[4].toLong(),
            cycles = parts[5].toLong(),
            intOps = workload[1],
            fpOps = workload[4],
        )
    }
    require(
        cores.size == config.cores.size && cores.map { it.core }.toSet() == config.cores &&
            cores.sumOf { it.threads } == config.threads &&
            cores.all { it.threads > 0 && it.busyNs > 0 && it.iterations > 0 },
    ) { str(R.string.error_load_affinity_mismatch, emptyArray()) }

    val residency = lines.filter { it.startsWith("FREQ ") }.map { line ->
        val parts = line.split(' ')
        Triple(topology.domainForPolicy(parts[1].toInt()), parts[2].toInt(), parts[3].toLong())
    }.groupBy { it.first }
    val expectedDomains = config.activeDomains
    require(residency.keys == expectedDomains) { str(R.string.error_load_freq_missing_cluster, emptyArray()) }

    val limits = lines.filter { it.startsWith("LIMIT ") }.map { line ->
        val p = line.split(' ').drop(1).map(String::toInt)
        require(
            p.size == 6 && p[2] in 1..p[3] && p[3] <= p[1] &&
                p[4] in 1..p[5] && p[5] <= p[1],
        ) { str(R.string.error_load_limit_invalid, emptyArray()) }
        p
    }.associateBy { topology.domainForPolicy(it[0]) }
    require(limits.keys == expectedDomains) { str(R.string.error_load_limit_missing_cluster, emptyArray()) }

    val profiles = residency.mapValues { (domain, entries) ->
        val dwell = entries.associate { it.second to it.third }
        val expected = frequencies.getValue(domain).toSet()
        val matching = if (allowExtraFrequencies) dwell.keys.containsAll(expected) else dwell.keys == expected
        require(
            entries.size == dwell.size && matching &&
                dwell.values.all { it >= 0 } && dwell.values.sum() > 0,
        ) { str(R.string.error_load_freq_mismatch, emptyArray()) }
        val limit = limits.getValue(domain)
        PolicyLoad(limit[2], limit[3], limit[4], limit[5], dwell)
    }

    val pvcStatus = lines.singleOrNull { it.startsWith("PVC_STATUS ") }?.substringAfter(' ')?.let { tag ->
        when (tag) {
            "ok" -> PvcCaptureStatus.OK
            "empty" -> PvcCaptureStatus.EMPTY
            "unsupported" -> PvcCaptureStatus.UNSUPPORTED
            "busy" -> PvcCaptureStatus.BUSY
            else -> PvcCaptureStatus.SKIPPED
        }
    } ?: PvcCaptureStatus.SKIPPED
    val pvcSamples = lines.filter { it.startsWith("PVC ") }.mapNotNull { line ->
        val parts = line.split(' ')
        if (parts.size != 7) return@mapNotNull null
        val values = parts.drop(1).map(String::toInt)
        PvcSample(domain = values[0], khz = values[1], medianMv = values[3], count = values[5])
    }
    return LoadStats(elapsed, intWallNs, fpWallNs, cores, profiles, pvcStatus, pvcSamples)
}
