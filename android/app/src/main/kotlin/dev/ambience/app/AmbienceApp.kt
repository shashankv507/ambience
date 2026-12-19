package dev.ambience.app

import android.app.Application
import android.content.Context

class AmbienceApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }
}

val Context.graph: AppGraph get() = (applicationContext as AmbienceApp).graph
