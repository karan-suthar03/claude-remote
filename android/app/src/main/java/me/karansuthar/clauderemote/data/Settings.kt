package me.karansuthar.clauderemote.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Model for new sessions, as a `models` value; null = the bridge's default. */
    var defaultModel: String?
        get() = prefs.getString("defaultModel", null)
        set(value) = prefs.edit().putString("defaultModel", value).apply()

    /** Effort for new sessions; null = the bridge's default. */
    var defaultEffort: String?
        get() = prefs.getString("defaultEffort", null)
        set(value) = prefs.edit().putString("defaultEffort", value).apply()

    private val _alwaysExpandSteps = MutableStateFlow(prefs.getBoolean(KEY_ALWAYS_EXPAND_STEPS, true))

    /** Show every tool call's input and output expanded (the user can still collapse each one). */
    val alwaysExpandStepsFlow: StateFlow<Boolean> = _alwaysExpandSteps

    var alwaysExpandSteps: Boolean
        get() = _alwaysExpandSteps.value
        set(value) {
            prefs.edit().putBoolean(KEY_ALWAYS_EXPAND_STEPS, value).apply()
            _alwaysExpandSteps.value = value
        }

    private val _terminal = MutableStateFlow(readTerminal())

    /** How terminals look and behave on this phone. */
    val terminalFlow: StateFlow<TerminalSettings> = _terminal

    fun updateTerminal(change: (TerminalSettings) -> TerminalSettings) {
        val t = change(_terminal.value)
        prefs.edit()
            .putString("term_font", t.font)
            .putInt("term_font_size", t.fontSize)
            .putBoolean("term_ligatures", t.ligatures)
            .putString("term_theme", t.theme)
            .putBoolean("term_extra_keys", t.extraKeys)
            .putBoolean("term_keep_screen_on", t.keepScreenOn)
            .putBoolean("term_vibrate_on_bell", t.vibrateOnBell)
            .putBoolean("term_clipboard_copy", t.clipboardCopy)
            .apply()
        _terminal.value = t
    }

    private fun readTerminal(): TerminalSettings {
        val d = TerminalSettings()
        return TerminalSettings(
            font = prefs.getString("term_font", null) ?: d.font,
            fontSize = prefs.getInt("term_font_size", d.fontSize),
            ligatures = prefs.getBoolean("term_ligatures", d.ligatures),
            theme = prefs.getString("term_theme", null) ?: d.theme,
            extraKeys = prefs.getBoolean("term_extra_keys", d.extraKeys),
            keepScreenOn = prefs.getBoolean("term_keep_screen_on", d.keepScreenOn),
            vibrateOnBell = prefs.getBoolean("term_vibrate_on_bell", d.vibrateOnBell),
            clipboardCopy = prefs.getBoolean("term_clipboard_copy", d.clipboardCopy),
        )
    }

    private val _desktop = MutableStateFlow(
        DesktopSettings(
            resolution = prefs.getString("desk_resolution", null) ?: DesktopSettings().resolution,
            scale = prefs.getString("desk_scale", null) ?: DesktopSettings().scale,
            fps = prefs.getInt("desk_fps", DesktopSettings().fps),
            kbps = prefs.getInt("desk_kbps", DesktopSettings().kbps),
            input = prefs.getString("desk_input", null) ?: DesktopSettings().input,
            display = prefs.getString("desk_display", null) ?: DesktopSettings().display,
        ),
    )

    /** Where the desktop's controls were dragged to, in pixels from their corner. */
    var desktopControlsOffset: Pair<Float, Float>
        get() = prefs.getFloat("desk_controls_x", 0f) to prefs.getFloat("desk_controls_y", 0f)
        set(value) = prefs.edit().putFloat("desk_controls_x", value.first).putFloat("desk_controls_y", value.second).apply()

    /** How the computer's desktop is streamed to this phone. */
    val desktopFlow: StateFlow<DesktopSettings> = _desktop

    fun updateDesktop(change: (DesktopSettings) -> DesktopSettings) {
        val d = change(_desktop.value)
        prefs.edit()
            .putString("desk_resolution", d.resolution)
            .putString("desk_scale", d.scale)
            .putInt("desk_fps", d.fps)
            .putInt("desk_kbps", d.kbps)
            .putString("desk_input", d.input)
            .putString("desk_display", d.display)
            .apply()
        _desktop.value = d
    }

    private companion object {
        const val KEY_ALWAYS_EXPAND_STEPS = "always_expand_steps"
    }
}

/**
 * Desktop streaming. [resolution]: "auto" (this phone's screen) or "WIDTHxHEIGHT".
 * [scale]: "auto" or a number such as "1.5": how big things are drawn on that display.
 */
data class DesktopSettings(
    val resolution: String = "auto",
    val scale: String = "auto",
    val fps: Int = 30,
    val kbps: Int = 6000,
    /** "trackpad": the screen is a laptop trackpad; "touch": touch where you want to click. */
    val input: String = "trackpad",
    /** "": mirror the computer's main display; a display id: mirror that one; "separate": the phone's own. */
    val display: String = "",
)

/** Terminal preferences. [font] and [theme] are ids from TerminalFonts and TerminalThemes. */
data class TerminalSettings(
    val font: String = "jetbrains",
    /** In sp; pinch-to-zoom changes it for the open terminal only. */
    val fontSize: Int = 12,
    /** Draw `->` as an arrow and so on, in fonts that have ligatures. */
    val ligatures: Boolean = true,
    val theme: String = "claude",
    val extraKeys: Boolean = true,
    val keepScreenOn: Boolean = false,
    val vibrateOnBell: Boolean = true,
    /** Programs may set the phone's clipboard (OSC 52, e.g. tmux or vim yanks). */
    val clipboardCopy: Boolean = true,
) {
    companion object {
        const val MIN_FONT_SIZE = 7
        const val MAX_FONT_SIZE = 24
    }
}

/** Accepts "host", "host:port", "ws://host:port" or a full ws:// URL; null if it can't be one. */
fun normalizeServerUrl(input: String): String? {
    var s = input.trim()
    if (s.isEmpty()) return null
    if (!s.startsWith("ws://") && !s.startsWith("wss://")) s = "ws://$s"
    val uri = runCatching { java.net.URI(s) }.getOrNull() ?: return null
    val host = uri.host ?: return null
    val port = if (uri.port > 0) ":${uri.port}" else if (uri.scheme == "ws") ":8000" else ""
    val path = uri.path.takeIf { !it.isNullOrEmpty() && it != "/" } ?: "/ws"
    return "${uri.scheme}://$host$port$path"
}
