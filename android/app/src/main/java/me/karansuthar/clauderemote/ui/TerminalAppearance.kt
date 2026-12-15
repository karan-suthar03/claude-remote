package me.karansuthar.clauderemote.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import androidx.annotation.FontRes
import me.karansuthar.clauderemote.R

/**
 * A font for terminals. The bundled ones are Nerd Fonts "Mono" builds (Regular only: termlib
 * draws bold itself), so prompt icons from Starship, oh-my-posh or Powerlevel10k show up.
 */
class TerminalFont(val id: String, val name: String, @FontRes private val res: Int?) {
    fun typeface(context: Context): Typeface =
        res?.let { runCatching { load(context, it) }.getOrNull() } ?: Typeface.MONOSPACE

    private fun load(context: Context, @FontRes res: Int): Typeface =
        if (Build.VERSION.SDK_INT >= 29) {
            // Characters the font lacks fall back to bundled symbol fonts, then the system's.
            // Android ships cut-down symbol fonts without ⏵ ⏺ ⎿ ✻ (Claude Code's status line).
            fun family(id: Int) = FontFamily.Builder(Font.Builder(context.resources, id).build()).build()
            val builder = Typeface.CustomFallbackBuilder(family(res))
            for (id in FALLBACKS) builder.addCustomFallback(family(id))
            builder.setSystemFallback("monospace").build()
        } else {
            context.resources.getFont(res)
        }
}

/** Noto Sans Symbols 2, Symbols and Math, cut down to the blocks terminals use. */
private val FALLBACKS = intArrayOf(R.font.term_fallback_symbols2, R.font.term_fallback_symbols, R.font.term_fallback_math)

object TerminalFonts {
    val all = listOf(
        TerminalFont("jetbrains", "JetBrains Mono", R.font.jetbrains_mono_nf),
        TerminalFont("cascadia", "Cascadia Code", R.font.cascadia_code_nf),
        TerminalFont("fira", "Fira Code", R.font.fira_code_nf),
        TerminalFont("hack", "Hack", R.font.hack_nf),
        TerminalFont("meslo", "Meslo LGS", R.font.meslo_lgs_nf),
        TerminalFont("source", "Source Code Pro", R.font.source_code_pro_nf),
        TerminalFont("ubuntu", "Ubuntu Mono", R.font.ubuntu_mono_nf),
        TerminalFont("system", "System monospace", null),
    )

    fun byId(id: String) = all.find { it.id == id } ?: all.first()
}

/** A colour scheme: the default text and background colours and the 16 ANSI colours (ARGB). */
class TerminalTheme(val id: String, val name: String, val background: Int, val foreground: Int, val ansi: IntArray) {
    val isLight: Boolean
        get() = (android.graphics.Color.red(background) * 299 + android.graphics.Color.green(background) * 587 +
            android.graphics.Color.blue(background) * 114) / 1000 > 140
}

object TerminalThemes {
    private fun theme(id: String, name: String, bg: Long, fg: Long, vararg ansi: Long) =
        TerminalTheme(id, name, bg.toInt(), fg.toInt(), IntArray(16) { ansi[it].toInt() })

    val all = listOf(
        // A dark theme that matches the app, with readable ANSI colours.
        theme(
            "claude", "Claude Remote", 0xFF15161A, 0xFFE6E4DF,
            0xFF1E1F24, 0xFFE5534B, 0xFF6BC46D, 0xFFE0B04A, 0xFF5A9CF0, 0xFFC47FD5, 0xFF4FB8C4, 0xFFD7D4CD,
            0xFF6E6F78, 0xFFFF7B72, 0xFF8FDB8F, 0xFFF2CC60, 0xFF82B7FF, 0xFFDDA0EA, 0xFF76D4DE, 0xFFFFFFFF,
        ),
        theme(
            "campbell", "Campbell", 0xFF0C0C0C, 0xFFCCCCCC,
            0xFF0C0C0C, 0xFFC50F1F, 0xFF13A10E, 0xFFC19C00, 0xFF0037DA, 0xFF881798, 0xFF3A96DD, 0xFFCCCCCC,
            0xFF767676, 0xFFE74856, 0xFF16C60C, 0xFFF9F1A5, 0xFF3B78FF, 0xFFB4009E, 0xFF61D6D6, 0xFFF2F2F2,
        ),
        theme(
            "dracula", "Dracula", 0xFF282A36, 0xFFF8F8F2,
            0xFF21222C, 0xFFFF5555, 0xFF50FA7B, 0xFFF1FA8C, 0xFFBD93F9, 0xFFFF79C6, 0xFF8BE9FD, 0xFFF8F8F2,
            0xFF6272A4, 0xFFFF6E6E, 0xFF69FF94, 0xFFFFFFA5, 0xFFD6ACFF, 0xFFFF92DF, 0xFFA4FFFF, 0xFFFFFFFF,
        ),
        theme(
            "onedark", "One Dark", 0xFF282C34, 0xFFABB2BF,
            0xFF282C34, 0xFFE06C75, 0xFF98C379, 0xFFE5C07B, 0xFF61AFEF, 0xFFC678DD, 0xFF56B6C2, 0xFFABB2BF,
            0xFF5C6370, 0xFFE06C75, 0xFF98C379, 0xFFE5C07B, 0xFF61AFEF, 0xFFC678DD, 0xFF56B6C2, 0xFFFFFFFF,
        ),
        theme(
            "tokyonight", "Tokyo Night", 0xFF1A1B26, 0xFFC0CAF5,
            0xFF15161E, 0xFFF7768E, 0xFF9ECE6A, 0xFFE0AF68, 0xFF7AA2F7, 0xFFBB9AF7, 0xFF7DCFFF, 0xFFA9B1D6,
            0xFF414868, 0xFFF7768E, 0xFF9ECE6A, 0xFFE0AF68, 0xFF7AA2F7, 0xFFBB9AF7, 0xFF7DCFFF, 0xFFC0CAF5,
        ),
        theme(
            "catppuccin", "Catppuccin Mocha", 0xFF1E1E2E, 0xFFCDD6F4,
            0xFF45475A, 0xFFF38BA8, 0xFFA6E3A1, 0xFFF9E2AF, 0xFF89B4FA, 0xFFF5C2E7, 0xFF94E2D5, 0xFFBAC2DE,
            0xFF585B70, 0xFFF38BA8, 0xFFA6E3A1, 0xFFF9E2AF, 0xFF89B4FA, 0xFFF5C2E7, 0xFF94E2D5, 0xFFA6ADC8,
        ),
        theme(
            "gruvbox", "Gruvbox Dark", 0xFF282828, 0xFFEBDBB2,
            0xFF282828, 0xFFCC241D, 0xFF98971A, 0xFFD79921, 0xFF458588, 0xFFB16286, 0xFF689D6A, 0xFFA89984,
            0xFF928374, 0xFFFB4934, 0xFFB8BB26, 0xFFFABD2F, 0xFF83A598, 0xFFD3869B, 0xFF8EC07C, 0xFFEBDBB2,
        ),
        theme(
            "nord", "Nord", 0xFF2E3440, 0xFFD8DEE9,
            0xFF3B4252, 0xFFBF616A, 0xFFA3BE8C, 0xFFEBCB8B, 0xFF81A1C1, 0xFFB48EAD, 0xFF88C0D0, 0xFFE5E9F0,
            0xFF4C566A, 0xFFBF616A, 0xFFA3BE8C, 0xFFEBCB8B, 0xFF81A1C1, 0xFFB48EAD, 0xFF8FBCBB, 0xFFECEFF4,
        ),
        theme(
            "solarized-dark", "Solarized Dark", 0xFF002B36, 0xFF839496,
            0xFF073642, 0xFFDC322F, 0xFF859900, 0xFFB58900, 0xFF268BD2, 0xFFD33682, 0xFF2AA198, 0xFFEEE8D5,
            0xFF002B36, 0xFFCB4B16, 0xFF586E75, 0xFF657B83, 0xFF839496, 0xFF6C71C4, 0xFF93A1A1, 0xFFFDF6E3,
        ),
        theme(
            "solarized-light", "Solarized Light", 0xFFFDF6E3, 0xFF657B83,
            0xFF073642, 0xFFDC322F, 0xFF859900, 0xFFB58900, 0xFF268BD2, 0xFFD33682, 0xFF2AA198, 0xFFEEE8D5,
            0xFF002B36, 0xFFCB4B16, 0xFF586E75, 0xFF657B83, 0xFF839496, 0xFF6C71C4, 0xFF93A1A1, 0xFFFDF6E3,
        ),
    )

    fun byId(id: String) = all.find { it.id == id } ?: all.first()
}
