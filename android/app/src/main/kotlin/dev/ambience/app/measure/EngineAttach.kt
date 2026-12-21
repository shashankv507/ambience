package dev.ambience.app.measure

import android.app.Application
import dev.ambience.app.AppGraph
import dev.ambience.app.EqService
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Turn the EQ on if needed and wait (up to 4 s) for the engine to attach, so test playbacks go through it. */
internal suspend fun AppGraph.ensureEngineAttached(app: Application) {
    if (!repository.state.value.enabled) {
        repository.updateState { it.copy(enabled = true) }
        EqService.start(app)
    }
    withTimeoutOrNull(4000) {
        while (engine.status.value.global?.attached != true && engine.status.value.attachedCount == 0) delay(100)
    }
}
