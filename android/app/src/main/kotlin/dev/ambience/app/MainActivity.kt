package dev.ambience.app

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import dev.ambience.app.ui.AmbienceRoot
import dev.ambience.app.ui.AmbienceTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        // Started from the foreground activity: background FGS starts are restricted on Android 12+.
        if (vm.repository.state.value.enabled) EqService.start(this)
        setContent { AmbienceTheme { AmbienceRoot(vm) } }
    }
}
