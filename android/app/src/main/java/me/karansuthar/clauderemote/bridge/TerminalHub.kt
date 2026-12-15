package me.karansuthar.clauderemote.bridge

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** A terminal on the computer, as the bridge describes it. */
data class TermInfo(
    val id: String,
    val title: String,
    val cwd: String,
    val shell: String,
    val process: String?,
    val created: Long,
    val lastActive: Long,
    val alive: Boolean,
) {
    /** Short tab label: the program in front, else the last part of the title or folder. */
    val label: String
        get() = process ?: title.substringAfterLast(':').trim().substringAfterLast('/').ifBlank {
            title.ifBlank { shell }
        }.let { if (it == "~" || it.isBlank()) title.substringBefore(':').ifBlank { shell } else it }
}

fun parseTerms(arr: JSONArray?): List<TermInfo> = buildList {
    if (arr == null) return@buildList
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        add(
            TermInfo(
                id = o.optString("id"),
                title = o.optString("title"),
                cwd = o.optString("cwd"),
                shell = o.optString("shell"),
                process = o.optString("process").takeIf { !o.isNull("process") && it.isNotBlank() },
                created = o.optLong("created"),
                lastActive = o.optLong("lastActive"),
                alive = o.optBoolean("alive", true),
            ),
        )
    }
}

/**
 * One computer's terminals: the list (from the bridge) and, for each one shown on this phone,
 * an emulator fed by the bridge. The shells themselves live on the computer; closing the app
 * leaves them running.
 */
class TerminalHub(private val client: BridgeClient) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _terms = MutableStateFlow<List<TermInfo>>(emptyList())
    val terms: StateFlow<List<TermInfo>> = _terms
    private val _available = MutableStateFlow(false)
    /** False when the computer's bridge can't run terminals (too old, or no pty support). */
    val available: StateFlow<Boolean> = _available
    private val sessions = ConcurrentHashMap<String, RemoteTerminal>()

    init {
        scope.launch { client.termsChanged.collect { runCatching { refresh() } } }
    }

    suspend fun refresh(): List<TermInfo> {
        val reply = try {
            client.request("terms")
        } catch (e: Exception) {
            // A bridge from before terminals: say so instead of failing.
            if (e.message?.startsWith("Unknown request") != true) throw e
            _available.value = false
            _terms.value = emptyList()
            return emptyList()
        }
        _available.value = reply.optBoolean("available", true)
        return parseTerms(reply.optJSONArray("terms")).also { _terms.value = it }
    }

    /** Starts a new shell on the computer and returns it. */
    suspend fun open(cols: Int, rows: Int, cwd: String? = null): TermInfo {
        val fields = JSONObject().put("cols", cols).put("rows", rows)
        if (cwd != null) fields.put("cwd", cwd)
        val term = parseTerms(JSONArray().put(client.request("term_open", fields).getJSONObject("term"))).first()
        _terms.value = (_terms.value.filter { it.id != term.id } + term)
        return term
    }

    /** Ends the shell on the computer. */
    suspend fun close(id: String) {
        sessions.remove(id)?.detach()
        _terms.value = _terms.value.filter { it.id != id }
        client.request("term_close", JSONObject().put("term", id))
    }

    /** The emulator for terminal [id], created on first use and kept while the app runs. */
    fun session(id: String): RemoteTerminal = sessions.getOrPut(id) { RemoteTerminal(client, id) }

    /** Stops streaming every terminal to this phone (they keep running on the computer). */
    fun detachAll() {
        sessions.values.forEach { it.detach() }
    }
}

/** One terminal's screen on the phone: an emulator fed by the bridge, typing sent back to it. */
class RemoteTerminal(private val client: BridgeClient, val id: String) : BridgeClient.TerminalListener {
    /** Exit code once the shell has ended; null while it runs. */
    var exitCode by mutableStateOf<Int?>(null)
        private set
    var attached by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    /** BEL from the shell; set by the screen showing it. */
    var onBell: (() -> Unit)? = null

    /** A program asked to set the clipboard (OSC 52); set by the screen showing it. */
    var onCopy: ((String) -> Unit)? = null

    val emulator: TerminalEmulator = TerminalEmulatorFactory.create(
        initialRows = 24,
        initialCols = 80,
        defaultForeground = Color.White,
        defaultBackground = Color.Black,
        onKeyboardInput = { bytes -> client.termInput(id, bytes) },
        onBell = { onBell?.invoke() },
        onResize = { d -> client.termResize(id, d.columns, d.rows) },
        onClipboardCopy = { text -> onCopy?.invoke(text) },
        autoDetectUrls = true,
    )

    private var colors: Triple<IntArray, Int, Int>? = null

    /** Sets the default and 16 ANSI colours (ARGB); a no-op when they're unchanged. */
    fun applyColors(ansi: IntArray, foreground: Int, background: Int) {
        val c = colors
        if (c != null && c.first.contentEquals(ansi) && c.second == foreground && c.third == background) return
        colors = Triple(ansi, foreground, background)
        emulator.applyColorScheme(ansi, foreground, background)
    }

    /** Streams the terminal to this phone; the first reply replays its recent output. */
    suspend fun attach() {
        if (attached || exitCode != null) return
        try {
            error = null
            val d = emulator.dimensions
            client.attachTerm(id, d.columns, d.rows, this)
            attached = true
        } catch (e: Exception) {
            error = e.message ?: "Couldn't open the terminal."
        }
    }

    fun detach() {
        if (!attached) return
        attached = false
        client.detachTerm(id, this)
    }

    /** Sends text as if typed (paste, extra keys). */
    fun type(text: String) = client.termInput(id, text.toByteArray())

    override fun onReplay(bytes: ByteArray) {
        // Start from a clean screen, then redraw everything the shell printed recently.
        emulator.writeInput(RESET)
        colors?.let { (ansi, fg, bg) -> emulator.applyColorScheme(ansi, fg, bg) }
        if (bytes.isNotEmpty()) emulator.writeInput(bytes)
    }

    override fun onOutput(bytes: ByteArray) = emulator.writeInput(bytes)

    override fun onExit(code: Int) {
        attached = false
        exitCode = code
    }

    private companion object {
        /** RIS (full reset) plus clearing the scrollback. */
        val RESET = "\u001bc\u001b[3J".toByteArray()
    }
}
