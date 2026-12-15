package me.karansuthar.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.VTermKey

/**
 * Ctrl, Alt and Shift from the key bar. Tap once: applies to the next key, then turns off.
 * Tap again: locked on until tapped a third time. Also read by the soft keyboard, so
 * Ctrl then "c" on the keyboard sends Ctrl+C.
 */
class StickyModifiers : ModifierManager {
    enum class State { Off, Once, Locked }

    var ctrl by mutableStateOf(State.Off)
    var alt by mutableStateOf(State.Off)
    var shift by mutableStateOf(State.Off)

    override fun isCtrlActive() = ctrl != State.Off
    override fun isAltActive() = alt != State.Off
    override fun isShiftActive() = shift != State.Off

    override fun clearTransients() {
        if (ctrl == State.Once) ctrl = State.Off
        if (alt == State.Once) alt = State.Off
        if (shift == State.Once) shift = State.Off
    }

    /** The modifier mask termlib's dispatchKey/dispatchCharacter take. */
    fun mask(): Int = (if (isShiftActive()) 1 else 0) or (if (isAltActive()) 2 else 0) or (if (isCtrlActive()) 4 else 0)

    fun cycle(s: State) = when (s) {
        State.Off -> State.Once
        State.Once -> State.Locked
        State.Locked -> State.Off
    }
}

private sealed class BarKey {
    data class Special(val label: String, val key: Int, val icon: ImageVector? = null, val repeats: Boolean = false) : BarKey()
    data class Char(val text: String) : BarKey()
    data class Mod(val label: String) : BarKey()
}

// Termux's familiar two-row layout: arrows clustered on the right, modifiers bottom left.
private val ROW_1 = listOf(
    BarKey.Special("ESC", VTermKey.ESCAPE),
    BarKey.Char("/"),
    BarKey.Char("|"),
    BarKey.Special("HOME", VTermKey.HOME),
    BarKey.Special("↑", VTermKey.UP, Icons.Default.KeyboardArrowUp, repeats = true),
    BarKey.Special("END", VTermKey.END),
    BarKey.Special("PGUP", VTermKey.PAGEUP, repeats = true),
)
private val ROW_2 = listOf(
    BarKey.Special("TAB", VTermKey.TAB),
    BarKey.Mod("CTRL"),
    BarKey.Mod("ALT"),
    BarKey.Special("←", VTermKey.LEFT, Icons.AutoMirrored.Filled.KeyboardArrowLeft, repeats = true),
    BarKey.Special("↓", VTermKey.DOWN, Icons.Default.KeyboardArrowDown, repeats = true),
    BarKey.Special("→", VTermKey.RIGHT, Icons.AutoMirrored.Filled.KeyboardArrowRight, repeats = true),
    BarKey.Special("PGDN", VTermKey.PAGEDOWN, repeats = true),
)

private val BarBackground = Color(0xFF1C1D22)
private val KeyFace = Color(0xFF2A2B31)
private val KeyPressed = Color(0xFF3B3C44)
private val KeyText = Color(0xFFE6E4DF)

/** The extra keys above the soft keyboard: Esc, Tab, Ctrl, Alt, arrows, Home/End, PgUp/PgDn. */
@Composable
fun TerminalKeyBar(emulator: TerminalEmulator, modifiers: StickyModifiers, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().background(BarBackground).padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (row in listOf(ROW_1, ROW_2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (k in row) {
                    Box(Modifier.weight(1f)) { BarKeyView(k, emulator, modifiers) }
                }
            }
        }
    }
}

@Composable
private fun BarKeyView(k: BarKey, emulator: TerminalEmulator, mods: StickyModifiers) {
    val haptics = LocalHapticFeedback.current
    when (k) {
        is BarKey.Mod -> {
            val state = if (k.label == "CTRL") mods.ctrl else mods.alt
            KeyFace(
                label = k.label,
                icon = null,
                state = state,
                onPress = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (k.label == "CTRL") mods.ctrl = mods.cycle(mods.ctrl) else mods.alt = mods.cycle(mods.alt)
                },
                repeats = false,
            )
        }
        is BarKey.Special -> KeyFace(
            label = k.label,
            icon = k.icon,
            state = StickyModifiers.State.Off,
            onPress = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                emulator.dispatchKey(mods.mask(), k.key)
                mods.clearTransients()
            },
            repeats = k.repeats,
        )
        is BarKey.Char -> KeyFace(
            label = k.text,
            icon = null,
            state = StickyModifiers.State.Off,
            onPress = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                emulator.dispatchCharacter(mods.mask(), k.text.codePointAt(0))
                mods.clearTransients()
            },
            repeats = false,
        )
    }
}

/** One key. Fires on touch down (like a real keyboard); arrow keys repeat while held. */
@Composable
private fun KeyFace(label: String, icon: ImageVector?, state: StickyModifiers.State, onPress: () -> Unit, repeats: Boolean) {
    val press by rememberUpdatedState(onPress)
    var pressed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val shape = RoundedCornerShape(8.dp)
    val face = when {
        state == StickyModifiers.State.Locked -> BrandCoral
        pressed -> KeyPressed
        else -> KeyFace
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(40.dp)
            .clip(shape)
            .background(face)
            .then(if (state == StickyModifiers.State.Once) Modifier.border(1.5.dp, BrandCoral, shape) else Modifier)
            .pointerInput(repeats) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    pressed = true
                    press()
                    var repeat: Job? = null
                    if (repeats) repeat = scope.launch {
                        delay(400)
                        while (true) {
                            press()
                            delay(50)
                        }
                    }
                    waitForUpOrCancellation()
                    repeat?.cancel()
                    pressed = false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val color = if (state == StickyModifiers.State.Locked) Color.White else if (state == StickyModifiers.State.Once) BrandCoral else KeyText
        if (icon != null) {
            Icon(icon, label, tint = color, modifier = Modifier.fillMaxSize().padding(8.dp))
        } else {
            Text(
                label,
                color = color,
                fontFamily = MonoFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = if (label.length > 3) 11.sp else 13.sp,
                maxLines = 1,
            )
        }
    }
}
