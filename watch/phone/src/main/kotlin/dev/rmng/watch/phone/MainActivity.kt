package dev.rmng.watch.phone

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.rmng.watch.phone.ui.RmngTheme
import dev.rmng.watch.phone.widget.WidgetPreviews
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The companion's settings screen. Each time it comes to the front it starts the attention
 * stream when the settings say so: Android allows that only while the app is visible.
 */
class MainActivity : ComponentActivity() {
    private val vm: SettingsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Always dark, with light system bar icons: the app has one dark theme and no dynamic color.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            val ui by vm.ui.collectAsStateWithLifecycle()
            RmngTheme {
                SettingsScreen(ui, rememberActions(vm))
            }
        }
        lifecycleScope.launch { WidgetPreviews.publish(applicationContext) }
        // The watch glyph follows the Wearable API while the screen is visible.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    vm.refreshNodes()
                    delay(NODE_POLL_MS)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        vm.applyStream()
    }

    override fun onResume() {
        super.onResume()
        vm.refreshPermissions()
    }

    private companion object {
        const val NODE_POLL_MS = 15_000L
    }
}

/**
 * The screen's actions: the view model, plus the permission requests. After one denial Android
 * stops showing the dialog, so the next Allow opens the app's settings page instead.
 */
@Composable
private fun rememberActions(vm: SettingsViewModel): SettingsActions {
    val context = LocalContext.current
    var notificationsAsked by rememberSaveable { mutableStateOf(false) }
    var localNetworkAsked by rememberSaveable { mutableStateOf(false) }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationsAsked = true
        vm.refreshPermissions()
    }
    val localNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        localNetworkAsked = true
        vm.refreshPermissions()
    }
    return remember(vm, notifications, localNetwork) {
        object : SettingsActions {
            override fun onUrlChange(text: String) = vm.onUrlChange(text)
            override fun save() = vm.save()
            override fun test() = vm.test()
            override fun setHold(on: Boolean) = vm.setHold(on)
            override fun refreshNodes() = vm.refreshNodes()
            override fun syncToWatch() = vm.syncToWatch()

            override fun allowNotifications() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !notificationsAsked) {
                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
            }

            override fun allowLocalNetwork() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN && !localNetworkAsked) {
                    localNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                } else {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }
            }
        }
    }
}
