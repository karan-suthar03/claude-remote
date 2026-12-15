package me.karansuthar.clauderemote

import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.karansuthar.clauderemote.data.Device
import me.karansuthar.clauderemote.ui.AddDeviceDialog
import me.karansuthar.clauderemote.ui.AppTheme
import me.karansuthar.clauderemote.ui.ChatScreen
import me.karansuthar.clauderemote.ui.DeviceDrawer
import me.karansuthar.clauderemote.ui.DesktopScreen
import me.karansuthar.clauderemote.ui.DeviceHome
import me.karansuthar.clauderemote.ui.FolderPicker
import me.karansuthar.clauderemote.ui.SettingsDialog
import me.karansuthar.clauderemote.ui.SetupScreen
import me.karansuthar.clauderemote.ui.TerminalScreen

private sealed class Screen {
    data object Device : Screen()
    data object Picker : Screen()
    data class Chat(val key: String) : Screen()
    /** id null: open a new terminal. */
    data class Term(val id: String?) : Screen()
    data object Desktop : Screen()
}

/** Keeps the current screen across rotation and process death. */
private val ScreenSaver = Saver<Screen, String>(
    save = {
        when (it) {
            Screen.Device -> "device"
            Screen.Picker -> "picker"
            Screen.Desktop -> "desktop"
            is Screen.Chat -> "chat:" + it.key
            is Screen.Term -> "term:" + (it.id ?: "")
        }
    },
    restore = {
        when {
            it == "picker" -> Screen.Picker
            it == "desktop" -> Screen.Desktop
            it.startsWith("chat:") && it.length > 5 -> Screen.Chat(it.substring(5))
            it.startsWith("term:") -> Screen.Term(it.substring(5).ifEmpty { null })
            else -> Screen.Device
        }
    },
)

class MainActivity : ComponentActivity() {
    private val app by lazy { application as App }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Transparent bars whose icons follow the system light/dark setting, like AppTheme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
        )
        setContent { AppTheme { Root() } }
    }

    override fun onResume() {
        super.onResume()
        app.devices.get(app.devices.lastSelectedId)?.let { app.client(it).wake() }
    }

    @Composable
    private fun Root() {
        val scope = rememberCoroutineScope()
        val devices by app.devices.devices.collectAsStateWithLifecycle()
        val found by app.discovery.found.collectAsStateWithLifecycle()
        val lifecycle = LocalLifecycleOwner.current.lifecycle

        // Other computers on the tailnet running the bridge, found through the saved ones: checked
        // while the app is in front, again whenever the saved devices change.
        LaunchedEffect(devices) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    app.discover()
                    delay(60_000)
                }
            }
        }
        val drawerState = rememberDrawerState(DrawerValue.Closed)

        var selectedId by rememberSaveable {
            mutableStateOf(app.devices.get(app.devices.lastSelectedId)?.id ?: app.devices.list().firstOrNull()?.id)
        }
        var screen by rememberSaveable(stateSaver = ScreenSaver) { mutableStateOf<Screen>(Screen.Device) }
        var showAdd by rememberSaveable { mutableStateOf(false) }
        var showSettings by rememberSaveable { mutableStateOf(false) }

        // The selected device, falling back to the first one if it was removed.
        val device: Device? = devices.find { it.id == selectedId } ?: devices.firstOrNull()
        LaunchedEffect(device?.id) {
            if (device?.id != selectedId) {
                selectedId = device?.id
                screen = Screen.Device
            }
            app.devices.lastSelectedId = device?.id
        }

        fun select(d: Device) {
            if (d.id != selectedId) {
                selectedId = d.id
                screen = Screen.Device
            }
            scope.launch { drawerState.close() }
        }

        BackHandler(enabled = drawerState.isOpen) { scope.launch { drawerState.close() } }
        BackHandler(enabled = !drawerState.isOpen && screen != Screen.Device) { screen = Screen.Device }

        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = screen == Screen.Device || drawerState.isOpen,
            drawerContent = {
                DeviceDrawer(
                    app = app,
                    devices = devices,
                    selectedId = device?.id,
                    onSelect = ::select,
                    onRemove = { d ->
                        app.devices.remove(d.id)
                        app.dropClient(d.id)
                    },
                    onRename = { d, name -> app.devices.rename(d.id, name) },
                    onAdd = {
                        scope.launch { drawerState.close() }
                        showAdd = true
                    },
                    onSettings = {
                        scope.launch { drawerState.close() }
                        showSettings = true
                    },
                    found = found,
                    onAddFound = { f ->
                        val added = app.devices.add(f.url, "")
                        app.discovery.forget(f.url)
                        select(added)
                    },
                )
            },
        ) {
            val current = device
            if (current == null) {
                SetupScreen(onAdd = { showAdd = true })
            } else {
                when (val s = screen) {
                    Screen.Device -> DeviceHome(
                        app = app,
                        device = current,
                        onMenu = { scope.launch { drawerState.open() } },
                        onNewSession = { screen = Screen.Picker },
                        onOpenSession = { key -> screen = Screen.Chat(key) },
                        onOpenTerminal = { id -> screen = Screen.Term(id) },
                        onOpenDesktop = { screen = Screen.Desktop },
                    )
                    Screen.Picker -> FolderPicker(
                        client = remember(current) { app.client(current) },
                        onBack = { screen = Screen.Device },
                        onOpened = { key -> screen = Screen.Chat(key) },
                    )
                    Screen.Desktop -> DesktopScreen(
                        app = app,
                        device = current,
                        onBack = { screen = Screen.Device },
                    )
                    is Screen.Term -> TerminalScreen(
                        app = app,
                        device = current,
                        startId = s.id,
                        onBack = { screen = Screen.Device },
                        // Remember the tab shown, so rotation or the app being killed returns to it.
                        onShown = { id -> if (s.id != id) screen = Screen.Term(id) },
                    )
                    is Screen.Chat -> ChatScreen(
                        app = app,
                        device = current,
                        key = s.key,
                        onBack = { screen = Screen.Device },
                    )
                }
            }
        }

        if (showAdd) {
            AddDeviceDialog(
                onDismiss = { showAdd = false },
                found = found,
                onAdd = { url, name ->
                    val added = app.devices.add(url, name)
                    app.discovery.forget(url)
                    showAdd = false
                    selectedId = added.id
                    screen = Screen.Device
                },
            )
        }
        if (showSettings) {
            SettingsDialog(app = app, onDismiss = { showSettings = false })
        }
    }
}
