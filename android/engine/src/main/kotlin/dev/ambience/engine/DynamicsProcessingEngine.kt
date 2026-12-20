package dev.ambience.engine

import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.util.Log
import dev.ambience.dsp.BandEqConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.ln
import kotlin.math.exp

/**
 * System-wide EQ through Android's DynamicsProcessing effect (ADR_002).
 *
 * Every attached effect uses the same fixed band layout ([bandCount]); incoming
 * configs are resampled onto it, so effects never need re-creating when the
 * curve changes. Pre-EQ carries the curve, input gain carries the headroom,
 * and the limiter is always enabled.
 */
class DynamicsProcessingEngine(
    private val bandCount: Int = 128,
    /** Requested processing frame; longer frames give the FFT finer frequency resolution (ADR_008). */
    frameDurationMs: Double = DEFAULT_FRAME_MS,
    private val channelCount: Int = 2,
    private val priority: Int = Int.MAX_VALUE,
) : EqEngine {

    private class Attached(val effect: DynamicsProcessing, var state: SessionState)

    private val lock = Any()
    private var global: Attached? = null
    private val sessions = linkedMapOf<Int, Attached>()
    private var current: BandEqConfig? = null
    private var frameMs: Double = frameDurationMs
    private val _status = MutableStateFlow(EngineStatus(NAME))
    override val status: StateFlow<EngineStatus> = _status.asStateFlow()

    override fun apply(config: BandEqConfig) = synchronized(lock) {
        current = config
        global?.let { push(it, config) }
        sessions.values.forEach { push(it, config) }
        publish()
    }

    override fun attachGlobal() = synchronized(lock) {
        if (global == null) global = create(GLOBAL_SESSION, null)
        publish()
    }

    override fun attachSession(sessionId: Int, packageName: String?) = synchronized(lock) {
        if (sessionId == GLOBAL_SESSION || sessionId in sessions) return@synchronized
        create(sessionId, packageName)?.let { sessions[sessionId] = it }
        publish()
    }

    /** Re-create every attached effect with a new frame duration, keeping the current config. */
    override fun setFrameDuration(ms: Double) = synchronized(lock) {
        if (ms == frameMs) return@synchronized
        frameMs = ms
        val hadGlobal = global != null
        val sessionIds = sessions.mapValues { it.value.state.packageName }
        global?.effect?.release(); global = null
        sessions.values.forEach { it.effect.release() }; sessions.clear()
        if (hadGlobal) global = create(GLOBAL_SESSION, null)
        sessionIds.forEach { (id, pkg) -> create(id, pkg)?.let { sessions[id] = it } }
        publish()
    }

    override fun detachSession(sessionId: Int) = synchronized(lock) {
        sessions.remove(sessionId)?.effect?.release()
        publish()
    }

    override fun release() = synchronized(lock) {
        global?.effect?.release()
        global = null
        sessions.values.forEach { it.effect.release() }
        sessions.clear()
        publish()
    }

    private fun create(sessionId: Int, pkg: String?): Attached? = try {
        val cfg = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, channelCount,
            true, bandCount, // pre-EQ: the combined curve
            false, 0,        // no multiband compressor
            false, 0,        // no post-EQ
            true,            // limiter: always on
        ).setPreferredFrameDuration(frameMs.toFloat()).build()
        val dp = DynamicsProcessing(priority, sessionId, cfg)
        val attached = Attached(dp, SessionState(sessionId, pkg, attached = true, hasControl = dp.hasControl()))
        dp.setControlStatusListener { _, control ->
            synchronized(lock) {
                attached.state = attached.state.copy(hasControl = control)
                if (control) current?.let { push(attached, it) }
                publish()
            }
        }
        current?.let { push(attached, it) }
        attached
    } catch (e: Exception) {
        Log.w(TAG, "attach failed for session $sessionId", e)
        val failed = SessionState(sessionId, pkg, attached = false, hasControl = false, error = e.message ?: e.javaClass.simpleName)
        if (sessionId == GLOBAL_SESSION) _status.value = _status.value.copy(global = failed)
        null
    }

    private fun push(a: Attached, config: BandEqConfig) {
        try {
            val (cutoffs, gains) = fitBands(config, bandCount)
            val eq = DynamicsProcessing.Eq(true, true, bandCount)
            for (i in 0 until bandCount) eq.setBand(i, DynamicsProcessing.EqBand(true, cutoffs[i], gains[i]))
            a.effect.setPreEqAllChannelsTo(eq)
            a.effect.setInputGainAllChannelsTo(config.inputGainDb.toFloat())
            val l = config.limiter
            a.effect.setLimiterAllChannelsTo(
                DynamicsProcessing.Limiter(
                    true, true, 0, l.attackMs.toFloat(), l.releaseMs.toFloat(), l.ratio.toFloat(),
                    l.thresholdDbfs.toFloat(), 0f,
                ),
            )
            a.effect.enabled = true
            a.state = a.state.copy(error = null, hasControl = a.effect.hasControl())
        } catch (e: Exception) {
            Log.w(TAG, "apply failed for session ${a.state.sessionId}", e)
            a.state = a.state.copy(error = e.message ?: e.javaClass.simpleName)
        }
    }

    private fun publish() {
        val cfg = current
        val g = global?.state ?: _status.value.global?.takeIf { !it.attached }
        _status.value = EngineStatus(
            NAME, g, sessions.values.map { it.state }, bandCount,
            cfg?.inputGainDb ?: 0.0, cfg?.rmsErrorDb ?: 0.0,
            frameMs = (global ?: sessions.values.firstOrNull())?.effect?.config?.preferredFrameDuration?.toDouble() ?: frameMs,
        )
    }

    companion object {
        const val NAME = "DynamicsProcessing"
        const val DEFAULT_FRAME_MS = 10.0
        const val GLOBAL_SESSION = 0
        private const val TAG = "AmbienceEngine"

        /** Effect is available on this device at all (API 28+ and implemented by the OEM). */
        fun isSupported(): Boolean = AudioEffect.queryEffects()?.any {
            it.type == AudioEffect.EFFECT_TYPE_DYNAMICS_PROCESSING
        } == true

        /**
         * Resample [config] onto exactly [n] bands. Configs from the renderer already
         * have [n] bands and pass through unchanged; others (e.g. bypass) are sampled
         * at log-spaced band centres.
         */
        fun fitBands(config: BandEqConfig, n: Int): Pair<FloatArray, FloatArray> {
            if (config.cutoffsHz.size == n) {
                return FloatArray(n) { config.cutoffsHz[it].toFloat() } to FloatArray(n) { config.gainsDb[it].toFloat() }
            }
            val lo = ln(20.0); val hi = ln(20000.0)
            val cutoffs = DoubleArray(n) { if (it == n - 1) 24000.0 else exp(lo + (hi - lo) * (it + 1) / n) }
            val centres = DoubleArray(n) { exp(lo + (hi - lo) * (it + 0.5) / n) }
            val gains = config.reconstructDb(centres)
            return FloatArray(n) { cutoffs[it].toFloat() } to FloatArray(n) { gains[it].toFloat() }
        }
    }
}
