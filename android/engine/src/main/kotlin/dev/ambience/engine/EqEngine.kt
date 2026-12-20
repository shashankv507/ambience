package dev.ambience.engine

import dev.ambience.dsp.BandEqConfig
import kotlinx.coroutines.flow.StateFlow

/**
 * Applies a rendered EQ configuration to audio (extension point, ADR_002).
 * v1: [DynamicsProcessingEngine]. Planned: CaptureEngine (AudioPlaybackCapture + own DSP).
 */
interface EqEngine {
    val status: StateFlow<EngineStatus>

    /** Apply [config] everywhere the engine is attached. The limiter stays active even for a flat config. */
    fun apply(config: BandEqConfig)

    /** Attach to the global output mix (session 0). Not honoured by every OEM. */
    fun attachGlobal()

    fun attachSession(sessionId: Int, packageName: String?)

    fun detachSession(sessionId: Int)

    /** Processing frame length, where the engine has one (frequency resolution vs latency). */
    fun setFrameDuration(ms: Double) {}

    fun release()
}

data class SessionState(
    val sessionId: Int,
    val packageName: String?,
    val attached: Boolean,
    val hasControl: Boolean,
    val error: String? = null,
)

data class EngineStatus(
    val engine: String,
    val global: SessionState? = null,
    val sessions: List<SessionState> = emptyList(),
    val bandCount: Int = 0,
    val inputGainDb: Double = 0.0,
    val renderRmsErrorDb: Double = 0.0,
    /** Frame duration the effect actually uses (ms), as reported back by it. */
    val frameMs: Double = 0.0,
) {
    val attachedCount: Int get() = sessions.count { it.attached } + if (global?.attached == true) 1 else 0
}
