package me.karansuthar.clauderemote.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.TextButton
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.karansuthar.clauderemote.App
import me.karansuthar.clauderemote.bridge.RemoteTerminal
import me.karansuthar.clauderemote.data.Device
import me.karansuthar.clauderemote.data.TerminalSettings
import org.connectbot.terminal.LocalTerminalLigatures
import org.connectbot.terminal.Terminal

/**
 * Full-screen terminals on one computer: a tab per shell, the terminal, and the extra keys.
 * [startId]: the terminal to show first; null opens a new one.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(app: App, device: Device, startId: String?, onBack: () -> Unit, onShown: (String) -> Unit) {
    val client = remember(device.id, device.url) { app.client(device) }
    val hub = client.terminals
    val terms by hub.terms.collectAsStateWithLifecycle()
    val connected by client.connected.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val prefs by app.settings.terminalFlow.collectAsStateWithLifecycle()
    val theme = TerminalThemes.byId(prefs.theme)
    val typeface = remember(prefs.font) { TerminalFonts.byId(prefs.font).typeface(context) }
    val termBackground = Color(theme.background)
    val termForeground = Color(theme.foreground)

    var selected by rememberSaveable(device.id) { mutableStateOf(startId) }
    var opening by remember { mutableStateOf(false) }
    var keyboard by rememberSaveable { mutableStateOf(true) }
    var menu by remember { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf<String?>(null) }
    val modifiers = remember { StickyModifiers() }

    fun openNew() {
        if (opening) return
        opening = true
        scope.launch {
            try {
                // The size is corrected as soon as the terminal is laid out.
                val t = hub.open(cols = 80, rows = 24)
                selected = t.id
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbar.showSnackbar(e.humanMessage("Couldn't start a terminal."))
            } finally {
                opening = false
            }
        }
    }

    fun close(id: String) {
        val rest = terms.filter { it.id != id }
        val wasSelected = selected == id
        scope.launch {
            try {
                hub.close(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbar.showSnackbar(e.humanMessage("Couldn't close the terminal."))
            }
        }
        if (wasSelected) {
            val next = rest.lastOrNull()
            if (next == null) onBack() else selected = next.id
        }
    }

    LaunchedEffect(device.id) {
        runCatching { hub.refresh() }
        if (selected == null) openNew()
    }
    LaunchedEffect(selected) { selected?.let(onShown) }
    // Tab names follow the program in front (vim, htop...), which changes without any event.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(hub) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(3_000)
                runCatching { hub.refresh() }
            }
        }
    }
    // Stop streaming to this phone when leaving; the shells keep running on the computer.
    DisposableEffect(hub) { onDispose { hub.detachAll() } }

    // While the keyboard slides in or out, keep the terminal's size: resizing every frame
    // made the shell (and Claude Code) redraw throughout the animation. One resize at the end.
    val density = LocalDensity.current
    val imeAnimating = WindowInsets.ime.getBottom(density) != WindowInsets.imeAnimationTarget.getBottom(density)

    val current: RemoteTerminal? = selected?.let { hub.session(it) }
    // Before the first frame, so the terminal never shows in other colours.
    current?.applyColors(theme.ansi, theme.foreground, theme.background)
    LaunchedEffect(current, connected) { current?.attach() }
    BellAndClipboard(current, prefs)
    val view = LocalView.current
    DisposableEffect(prefs.keepScreenOn) {
        view.keepScreenOn = prefs.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    Box(Modifier.fillMaxSize().background(termBackground)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            TerminalTabs(
                terms = terms,
                selected = selected,
                onBack = onBack,
                onSelect = { selected = it },
                onClose = { confirmClose = it },
                onNew = ::openNew,
                opening = opening,
                menu = {
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = TabText) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text("Paste") },
                                leadingIcon = { Icon(Icons.Default.ContentPaste, null) },
                                enabled = current != null,
                                onClick = {
                                    menu = false
                                    current?.let { paste(context, it) }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(if (prefs.extraKeys) "Hide extra keys" else "Show extra keys") },
                                leadingIcon = { Icon(Icons.Default.Keyboard, null) },
                                onClick = {
                                    menu = false
                                    app.settings.updateTerminal { it.copy(extraKeys = !it.extraKeys) }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(if (keyboard) "Hide keyboard" else "Show keyboard") },
                                leadingIcon = { Icon(Icons.Default.KeyboardHide, null) },
                                onClick = {
                                    menu = false
                                    keyboard = !keyboard
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Terminal settings") },
                                leadingIcon = { Icon(Icons.Default.Settings, null) },
                                onClick = {
                                    menu = false
                                    showSettings = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Close terminal") },
                                leadingIcon = { Icon(Icons.Default.Close, null) },
                                enabled = selected != null,
                                onClick = {
                                    menu = false
                                    confirmClose = selected
                                },
                            )
                        }
                    }
                },
            )
            AnimatedVisibility(!connected && current != null) {
                Text(
                    "Reconnecting to ${device.displayName}…",
                    color = Color.Black,
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().background(Color(0xFFE0B04A)).padding(vertical = 4.dp),
                )
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (current != null) {
                    val focus = remember(current) { FocusRequester() }
                    CompositionLocalProvider(LocalTerminalLigatures provides prefs.ligatures) {
                    Terminal(
                        terminalEmulator = current.emulator,
                        modifier = Modifier.fillMaxSize().padding(horizontal = 4.dp),
                        typeface = typeface,
                        initialFontSize = prefs.fontSize.sp,
                        minFontSize = TerminalSettings.MIN_FONT_SIZE.sp,
                        maxFontSize = 32.sp,
                        backgroundColor = termBackground,
                        foregroundColor = termForeground,
                        selectionBackgroundColor = BrandCoral.copy(alpha = 0.45f),
                        keyboardEnabled = current.exitCode == null,
                        showSoftKeyboard = keyboard,
                        focusRequester = focus,
                        modifierManager = modifiers,
                        onHyperlinkClick = { url -> runCatching { uriHandler.openUri(url) } },
                        onPasteRequest = { paste(context, current) },
                        resizeSuspended = imeAnimating,
                    )
                    }
                    val exit = current.exitCode
                    val error = current.error
                    when {
                        exit != null -> ExitedPanel(
                            background = termBackground,
                            code = exit,
                            onClose = { selected?.let(::close) },
                            onNew = ::openNew,
                        )
                        error != null && !current.attached -> ExitedPanel(
                            background = termBackground,
                            code = null,
                            message = error,
                            onClose = { selected?.let(::close) },
                            onNew = { scope.launch { current.attach() } },
                            newLabel = "Retry",
                        )
                    }
                } else {
                    Column(
                        Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        if (opening) {
                            CircularProgressIndicator(color = BrandCoral)
                            Spacer(Modifier.height(12.dp))
                            Text("Starting a shell on ${device.displayName}…", color = termForeground.copy(alpha = 0.7f))
                        } else {
                            Icon(Icons.Default.Terminal, null, tint = termForeground.copy(alpha = 0.5f), modifier = Modifier.size(48.dp))
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = ::openNew) { Text("New terminal") }
                        }
                    }
                }
            }
            if (prefs.extraKeys && current != null && current.exitCode == null) {
                TerminalKeyBar(current.emulator, modifiers)
            }
        }
        confirmClose?.let { id ->
            val t = terms.find { it.id == id }
            AlertDialog(
                onDismissRequest = { confirmClose = null },
                title = { Text("Close terminal?") },
                text = {
                    Text(
                        if (t?.alive == false) "It has already ended." else
                            "The shell on ${device.displayName} stops" +
                                (t?.process?.let { ", along with $it" } ?: "") + ".",
                    )
                },
                confirmButton = {
                    Button(colors = destructiveButtonColors(), onClick = {
                        confirmClose = null
                        close(id)
                    }) { Text("Close") }
                },
                dismissButton = { TextButton(onClick = { confirmClose = null }) { Text("Cancel") } },
            )
        }
        if (showSettings) {
            TerminalSettingsDialog(app = app, onDismiss = { showSettings = false })
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().imePadding().padding(bottom = 96.dp))
    }
}

/** Vibrates on the shell's bell and lets programs set the clipboard, as the settings allow. */
@Composable
private fun BellAndClipboard(term: RemoteTerminal?, prefs: TerminalSettings) {
    val context = LocalContext.current
    DisposableEffect(term, prefs.vibrateOnBell, prefs.clipboardCopy) {
        if (term != null) {
            term.onBell = if (!prefs.vibrateOnBell) null else ({ vibrate(context) })
            term.onCopy = if (!prefs.clipboardCopy) null else ({ text ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Terminal", text))
            })
        }
        onDispose {
            term?.onBell = null
            term?.onCopy = null
        }
    }
}

private var lastBuzz = 0L

private fun vibrate(context: Context) {
    // A program can ring the bell many times a second; one short buzz is enough.
    val now = System.currentTimeMillis()
    if (now - lastBuzz < 300) return
    lastBuzz = now
    val vibrator = if (Build.VERSION.SDK_INT >= 31) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }
    // Never let a bell take the app down (no vibrator, or the system refuses).
    runCatching { vibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE)) }
}

/** Pastes the clipboard as typed text (bracketed, so shells don't run it line by line). */
private fun paste(context: Context, term: RemoteTerminal) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
    if (!text.isNullOrEmpty()) term.emulator.pasteText(text)
}

@Composable
private fun ExitedPanel(
    background: Color,
    code: Int?,
    onClose: () -> Unit,
    onNew: () -> Unit,
    message: String? = null,
    newLabel: String = "New terminal",
) {
    Box(Modifier.fillMaxSize().background(background.copy(alpha = 0.6f)), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .background(Color(0xFF22232A), MaterialTheme.shapes.large)
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                message ?: if (code == 0) "The shell has ended." else "The shell has ended (exit code $code).",
                color = TabText,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onClose) { Text("Close tab") }
                Button(onClick = onNew) { Text(newLabel) }
            }
        }
    }
}
