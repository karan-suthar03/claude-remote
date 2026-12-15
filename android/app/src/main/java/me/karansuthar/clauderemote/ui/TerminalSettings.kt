package me.karansuthar.clauderemote.ui

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.karansuthar.clauderemote.App
import me.karansuthar.clauderemote.data.TerminalSettings
import org.connectbot.terminal.LocalTerminalLigatures
import org.connectbot.terminal.Terminal
import org.connectbot.terminal.TerminalEmulatorFactory
import kotlin.math.roundToInt

/** Full-screen terminal settings: font, size, colours and behaviour, with a live preview. */
@Composable
fun TerminalSettingsDialog(app: App, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        TerminalSettingsScreen(app, onDismiss)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TerminalSettingsScreen(app: App, onBack: () -> Unit) {
    val prefs by app.settings.terminalFlow.collectAsStateWithLifecycle()
    fun update(change: (TerminalSettings) -> TerminalSettings) = app.settings.updateTerminal(change)

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                title = { Text("Terminal settings") },
                actions = {
                    TextButton(onClick = { update { TerminalSettings() } }, enabled = prefs != TerminalSettings()) {
                        Text("Reset")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            TerminalPreview(prefs, Modifier.fillMaxWidth().height(170.dp).padding(horizontal = 16.dp))
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                SectionLabel("Font size", Modifier.padding(top = 16.dp, bottom = 4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Slider(
                        value = prefs.fontSize.toFloat(),
                        onValueChange = { v -> update { it.copy(fontSize = v.roundToInt()) } },
                        valueRange = TerminalSettings.MIN_FONT_SIZE.toFloat()..TerminalSettings.MAX_FONT_SIZE.toFloat(),
                        steps = TerminalSettings.MAX_FONT_SIZE - TerminalSettings.MIN_FONT_SIZE - 1,
                        modifier = Modifier.weight(1f),
                    )
                    Text("${prefs.fontSize} sp", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(56.dp).padding(start = 12.dp))
                }
                Hint("Pinch the terminal to zoom it for a moment; this is the size it opens at.")

                SectionLabel("Font", Modifier.padding(top = 20.dp, bottom = 4.dp))
                val context = LocalContext.current
                TerminalFonts.all.forEach { font ->
                    val family = remember(font.id) { FontFamily(font.typeface(context)) }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.medium)
                            .clickable { update { it.copy(font = font.id) } }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = prefs.font == font.id, onClick = { update { it.copy(font = font.id) } })
                        Column(Modifier.weight(1f)) {
                            Text(font.name, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "~/src ❯ git status  main 0O1lI",
                                fontFamily = family,
                                fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }
                }
                Hint("JetBrains Mono through Ubuntu Mono are Nerd Fonts, so prompt icons and powerline symbols show.")
                SwitchRow(
                    "Ligatures",
                    "Show -> => != <= as single symbols. JetBrains Mono, Cascadia Code and Fira Code have them.",
                    prefs.ligatures,
                ) { v -> update { it.copy(ligatures = v) } }

                SectionLabel("Colours", Modifier.padding(top = 20.dp, bottom = 8.dp))
                TerminalThemes.all.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        row.forEach { theme ->
                            ThemeSwatch(theme, selected = prefs.theme == theme.id, Modifier.weight(1f)) {
                                update { it.copy(theme = theme.id) }
                            }
                        }
                        if (row.size == 1) Spacer(Modifier.weight(1f))
                    }
                }

                SectionLabel("Behaviour", Modifier.padding(top = 12.dp, bottom = 4.dp))
                SwitchRow("Extra keys", "Esc, Tab, Ctrl, Alt, arrows and more above the keyboard.", prefs.extraKeys) { v ->
                    update { it.copy(extraKeys = v) }
                }
                SwitchRow("Keep the screen on", "While a terminal is open.", prefs.keepScreenOn) { v ->
                    update { it.copy(keepScreenOn = v) }
                }
                SwitchRow("Vibrate on bell", "A short buzz when a program rings the terminal bell.", prefs.vibrateOnBell) { v ->
                    update { it.copy(vibrateOnBell = v) }
                }
                SwitchRow(
                    "Programs can copy to the clipboard",
                    "Lets tmux, vim and others set this phone's clipboard (OSC 52).",
                    prefs.clipboardCopy,
                ) { v -> update { it.copy(clipboardCopy = v) } }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** A small terminal showing sample output in the chosen font, size and colours. */
@Composable
private fun TerminalPreview(prefs: TerminalSettings, modifier: Modifier) {
    val context = LocalContext.current
    val theme = TerminalThemes.byId(prefs.theme)
    val typeface = remember(prefs.font) { TerminalFonts.byId(prefs.font).typeface(context) }
    val emulator = remember {
        val main = Handler(Looper.getMainLooper())
        lateinit var em: org.connectbot.terminal.TerminalEmulator
        // Each resize (new size or font) starts over, so the sample always fits.
        em = TerminalEmulatorFactory.create(
            initialRows = 8,
            initialCols = 40,
            onResize = { main.post { em.writeInput(PREVIEW) } },
        )
        em.writeInput(PREVIEW)
        em
    }
    remember(theme.id) {
        emulator.applyColorScheme(theme.ansi, theme.foreground, theme.background)
        emulator.writeInput(PREVIEW)
    }
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(Color(theme.background)).padding(8.dp)) {
        CompositionLocalProvider(LocalTerminalLigatures provides prefs.ligatures) {
        Terminal(
            terminalEmulator = emulator,
            modifier = Modifier.fillMaxSize(),
            typeface = typeface,
            initialFontSize = prefs.fontSize.sp,
            minFontSize = prefs.fontSize.sp,
            maxFontSize = prefs.fontSize.sp,
            backgroundColor = Color(theme.background),
            foregroundColor = Color(theme.foreground),
            keyboardEnabled = false,
            showSoftKeyboard = false,
        )
        }
    }
}

private val PREVIEW = buildString {
    val e = "\u001b"
    append("$e[H$e[2J$e[3J")
    append("$e[32muser@computer$e[0m:$e[34m~/projects$e[0m  main $ ls\r\n")
    append("$e[1;34msrc$e[0m  $e[1;34mdocs$e[0m  README.md  $e[32mbuild.sh$e[0m  $e[31mold.tar.gz$e[0m\r\n")
    append(" folder   file   node   python   git\r\n")
    append("$e[33mif$e[0m (a != b && x >= 0) => y -> z |> ===\r\n")
    append("$e[1mbold$e[0m $e[3mitalic$e[0m $e[4munderline$e[0m $e[7mreverse$e[0m  0O 1lI {}[]()\r\n")
    for (i in 0..7) append("$e[4${i}m   ")
    append("$e[0m\r\n")
    for (i in 0..7) append("$e[10${i}m   ")
    append("$e[0m\r\n")
}.toByteArray()

@Composable
private fun ThemeSwatch(theme: TerminalTheme, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Column(
        modifier
            .clip(shape)
            .background(Color(theme.background))
            .border(if (selected) 2.dp else 1.dp, if (selected) BrandCoral else Color(0x33808080), shape)
            .clickable(onClick = onClick)
            .padding(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(theme.name, color = Color(theme.foreground), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f), maxLines = 1)
            if (selected) Icon(Icons.Default.Check, "Selected", tint = BrandCoral, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (i in 1..6) Box(Modifier.size(12.dp).clip(CircleShape).background(Color(theme.ansi[i])))
        }
    }
}

@Composable
private fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
}
