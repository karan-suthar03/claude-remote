package me.karansuthar.clauderemote.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One WebSocket to one computer's bridge. Connects on the first request and again on the
 * next request after a failure. Requests are matched to replies by `id`; pushed session
 * frames go to the [SessionListener] registered for their key.
 */
class BridgeClient(val url: String) {

    /** Receives a session's pushed frames. Called on OkHttp's reader thread, in arrival order. */
    interface SessionListener {
        fun onEvent(e: JSONObject)
        fun onClosed()
        /** A fresh attach reply after a reconnect: replaces everything known so far. */
        fun onSnapshot(reply: JSONObject)
    }

    /** Receives a terminal's pushed frames. Called on OkHttp's reader thread, in arrival order. */
    interface TerminalListener {
        fun onOutput(bytes: ByteArray)
        fun onExit(code: Int)
        /** An attach reply (the first, or after a reconnect): the recent output to show from scratch. */
        fun onReplay(bytes: ByteArray)
    }

    /** Receives the desktop video. Called on OkHttp's reader thread, in arrival order. */
    interface DesktopListener {
        /** One H.264 access unit (Annex B). */
        fun onVideo(accessUnit: ByteArray)
        /** The stream ended on the computer (or couldn't restart after a reconnect). */
        fun onStopped(message: String)
    }

    private class Conn(val ws: WebSocket, val ready: CompletableDeferred<Unit>)

    private val lock = Any()
    @Volatile private var conn: Conn? = null
    private val nextId = AtomicLong()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val listeners = ConcurrentHashMap<String, SessionListener>()
    /** Keys whose attach succeeded; re-attached after every reconnect. */
    private val live = ConcurrentHashMap.newKeySet<String>()
    /** Request id -> key, for attaches sent by a reconnect (handled on the reader thread). */
    private val reattaching = ConcurrentHashMap<String, String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val termListeners = ConcurrentHashMap<String, TerminalListener>()
    /** Attached terminals and their last size; re-attached after every reconnect. */
    private val liveTerms = ConcurrentHashMap<String, Pair<Int, Int>>()
    /** Request id -> terminal id, for terminal attaches sent by a reconnect. */
    private val reattachingTerms = ConcurrentHashMap<String, String>()
    /** Keystrokes and resizes, sent strictly in order without waiting for replies. */
    private val outbox = Channel<String>(Channel.UNLIMITED)

    @Volatile private var desktopListener: DesktopListener? = null
    /** The desktop_start fields while the desktop is shown; sent again after every reconnect. */
    @Volatile private var desktopStart: JSONObject? = null
    /** Request id of a desktop_start sent by a reconnect. */
    @Volatile private var restartingDesktop: String? = null

    private val _termsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** A terminal was opened, closed, exited or retitled on the computer (by any phone). */
    val termsChanged: SharedFlow<Unit> = _termsChanged

    /** This computer's terminals (tabs, emulators); created on first use. */
    val terminals: TerminalHub by lazy { TerminalHub(this) }

    init {
        scope.launch {
            for (frame in outbox) {
                runCatching {
                    val c = connect()
                    c.ready.await()
                    c.ws.send(frame)
                }
            }
        }
    }

    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected

    private val unreachable get() = "Can't reach $url. Is Tailscale on and the bridge running?"

    /**
     * Sends {t, id, ...fields} and returns the reply. Throws on an error reply, failure or timeout.
     * [heavy]: the request is large (e.g. images), so it is serialised off the calling thread.
     */
    suspend fun request(
        t: String,
        fields: JSONObject = JSONObject(),
        timeoutMs: Long = TIMEOUT_MS,
        heavy: Boolean = false,
    ): JSONObject {
        val id = "a${nextId.incrementAndGet()}"
        val msg = if (heavy) withContext(Dispatchers.Default) { frameOf(t, id, fields) } else frameOf(t, id, fields)
        val reply = CompletableDeferred<JSONObject>()
        pending[id] = reply
        val frame = try {
            withTimeout(timeoutMs) {
                val c = connect()
                c.ready.await()
                if (!c.ws.send(msg)) throw IOException(unreachable)
                reply.await()
            }
        } catch (e: TimeoutCancellationException) {
            throw IOException("The bridge at $url didn't answer in time.")
        } finally {
            pending.remove(id)
        }
        if (frame.optString("t") == "error") throw Exception(frame.optString("message", "Bridge error"))
        return frame
    }

    /** {t, id, ...fields} as text; a shallow copy, so [fields] itself is left as it was. */
    private fun frameOf(t: String, id: String, fields: JSONObject): String {
        val names = fields.names()
        val copy = if (names == null) JSONObject() else JSONObject(fields, Array(names.length()) { names.getString(it) })
        return copy.put("t", t).put("id", id).toString()
    }

    /** Fire-and-forget request (errors ignored), outliving the caller's scope. */
    fun post(t: String, fields: JSONObject = JSONObject()) {
        scope.launch { runCatching { request(t, fields) } }
    }

    /** Attaches to a session: [listener] gets its live frames from now on, and again after reconnects. */
    suspend fun attach(key: String, listener: SessionListener): JSONObject {
        listeners[key] = listener
        try {
            val reply = request("attach", JSONObject().put("key", key))
            live.add(key)
            return reply
        } catch (e: Exception) {
            listeners.remove(key, listener)
            throw e
        }
    }

    fun detach(key: String, listener: SessionListener) {
        if (listeners.remove(key, listener)) {
            live.remove(key)
            if (conn != null) post("detach", JSONObject().put("key", key))
        }
    }

    /**
     * Attaches to a terminal: [listener] gets the recent output (onReplay) and then live output,
     * and again after reconnects.
     */
    suspend fun attachTerm(id: String, cols: Int, rows: Int, listener: TerminalListener): JSONObject {
        termListeners[id] = listener
        try {
            val reply = request("term_attach", JSONObject().put("term", id).put("cols", cols).put("rows", rows))
            liveTerms[id] = cols to rows
            return reply
        } catch (e: Exception) {
            termListeners.remove(id, listener)
            throw e
        }
    }

    fun detachTerm(id: String, listener: TerminalListener) {
        if (termListeners.remove(id, listener)) {
            liveTerms.remove(id)
            if (conn != null) sendOrdered(JSONObject().put("t", "term_detach").put("term", id))
        }
    }

    /** Bytes typed into a terminal. Sent in order with every other keystroke; no reply. */
    fun termInput(id: String, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        sendOrdered(JSONObject().put("t", "term_input").put("term", id).put("data", Base64.getEncoder().encodeToString(bytes)))
    }

    fun termResize(id: String, cols: Int, rows: Int) {
        if (cols <= 0 || rows <= 0) return
        liveTerms.computeIfPresent(id) { _, _ -> cols to rows }
        sendOrdered(JSONObject().put("t", "term_resize").put("term", id).put("cols", cols).put("rows", rows))
    }

    /**
     * Starts the desktop video ([fields]: width, height, scale, fps, kbps) and returns the reply
     * ({ width, height, fps }). Video goes to [listener] until [stopDesktop], across reconnects.
     */
    suspend fun startDesktop(fields: JSONObject, listener: DesktopListener): JSONObject {
        desktopListener = listener
        try {
            val reply = request("desktop_start", JSONObject(fields.toString()))
            desktopStart = fields
            return reply
        } catch (e: Exception) {
            if (desktopListener === listener) desktopListener = null
            throw e
        }
    }

    fun stopDesktop(listener: DesktopListener) {
        if (desktopListener !== listener) return
        desktopListener = null
        desktopStart = null
        if (conn != null) sendOrdered(JSONObject().put("t", "desktop_stop"))
    }

    /** Pointer at ([x], [y]) in desktop pixels with VNC [buttons] (1 left, 2 middle, 4 right, 8/16 wheel). */
    fun desktopPointer(x: Int, y: Int, buttons: Int) =
        sendOrdered(JSONObject().put("t", "desktop_pointer").put("x", x).put("y", y).put("buttons", buttons))

    /** An X11 keysym pressed or released on the desktop. */
    fun desktopKey(keysym: Int, down: Boolean) =
        sendOrdered(JSONObject().put("t", "desktop_key").put("keysym", keysym).put("down", down))

    fun desktopText(text: String) {
        if (text.isNotEmpty()) sendOrdered(JSONObject().put("t", "desktop_text").put("text", text))
    }

    private fun sendOrdered(frame: JSONObject) {
        outbox.trySend(frame.toString())
    }

    private fun decode(base64: String): ByteArray =
        if (base64.isEmpty()) ByteArray(0) else runCatching { Base64.getDecoder().decode(base64) }.getOrDefault(ByteArray(0))

    private val anythingLive get() = live.isNotEmpty() || liveTerms.isNotEmpty() || desktopStart != null

    /** Reconnects now if the socket is down and a session is attached (e.g. when the app resumes). */
    fun wake() {
        if (conn == null && anythingLive) scope.launch { runCatching { connect().ready.await() } }
    }

    fun shutdown() {
        listeners.clear()
        live.clear()
        termListeners.clear()
        liveTerms.clear()
        desktopListener = null
        desktopStart = null
        outbox.close()
        synchronized(lock) {
            conn?.ws?.close(1000, null)
            conn = null
        }
        _connected.value = false
        scope.cancel()
    }

    private fun connect(): Conn = synchronized(lock) {
        conn?.let { return it }
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            throw IOException("Bad address: $url")
        }
        val ready = CompletableDeferred<Unit>()
        val ws = http.newWebSocket(request, Listener(ready))
        Conn(ws, ready).also { conn = it }
    }

    private inner class Listener(private val ready: CompletableDeferred<Unit>) : WebSocketListener() {
        private fun isCurrent(ws: WebSocket) = conn?.ws === ws

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!isCurrent(webSocket)) return
            _connected.value = true
            ready.complete(Unit)
            // Sessions attached over an earlier socket: attach again to resume their events and
            // get a snapshot covering whatever was missed while disconnected.
            for (key in live) {
                val id = "r${nextId.incrementAndGet()}"
                reattaching[id] = key
                webSocket.send(JSONObject().put("t", "attach").put("id", id).put("key", key).toString())
            }
            for ((term, size) in liveTerms) {
                val id = "q${nextId.incrementAndGet()}"
                reattachingTerms[id] = term
                webSocket.send(
                    JSONObject().put("t", "term_attach").put("id", id).put("term", term)
                        .put("cols", size.first).put("rows", size.second).toString(),
                )
            }
            desktopStart?.let { fields ->
                val id = "d${nextId.incrementAndGet()}"
                restartingDesktop = id
                webSocket.send(JSONObject(fields.toString()).put("t", "desktop_start").put("id", id).toString())
            }
            _termsChanged.tryEmit(Unit)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!isCurrent(webSocket) || bytes.size < 2) return
            // Byte 0 is the frame type; 1 = desktop video.
            if (bytes[0] == 1.toByte()) desktopListener?.onVideo(bytes.substring(1).toByteArray())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
            val id = if (frame.has("id") && !frame.isNull("id")) frame.optString("id") else null
            if (id != null) {
                if (id == restartingDesktop) {
                    restartingDesktop = null
                    if (frame.optString("t") == "error") {
                        desktopStart = null
                        desktopListener?.onStopped(frame.optString("message", "The desktop stopped."))
                    }
                    return
                }
                reattaching.remove(id)?.let { key ->
                    val l = listeners[key] ?: return
                    if (frame.optString("t") == "error") {
                        live.remove(key)
                        listeners.remove(key, l)
                        l.onClosed()
                    } else {
                        l.onSnapshot(frame)
                    }
                    return
                }
                reattachingTerms.remove(id)?.let { term ->
                    val l = termListeners[term] ?: return
                    if (frame.optString("t") == "error") {
                        liveTerms.remove(term)
                        termListeners.remove(term, l)
                        l.onExit(-1)
                    } else {
                        l.onReplay(decode(frame.optString("data")))
                    }
                    return
                }
                // Replayed here, on the reader thread, so it lands before any live output that follows.
                if (frame.optString("t") == "term_attach") {
                    frame.optJSONObject("term")?.optString("id")?.let { termListeners[it] }
                        ?.onReplay(decode(frame.optString("data")))
                }
                pending[id]?.let { it.complete(frame); return }
            }
            when (frame.optString("t")) {
                "ev" -> {
                    val e = frame.optJSONObject("e") ?: return
                    listeners[frame.optString("key")]?.onEvent(e)
                }
                "closed" -> {
                    val key = frame.optString("key")
                    live.remove(key)
                    listeners.remove(key)?.onClosed()
                }
                "term_out" -> termListeners[frame.optString("term")]?.onOutput(decode(frame.optString("data")))
                "term_exit" -> {
                    val term = frame.optString("term")
                    liveTerms.remove(term)
                    termListeners.remove(term)?.onExit(frame.optInt("code", -1))
                }
                "terms_changed" -> _termsChanged.tryEmit(Unit)
                "desktop_stopped" -> {
                    desktopStart = null
                    desktopListener?.onStopped(frame.optString("message", "The desktop stopped."))
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            dropped(webSocket)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dropped(webSocket)

        private fun dropped(webSocket: WebSocket) {
            synchronized(lock) {
                if (!isCurrent(webSocket)) return
                conn = null
            }
            _connected.value = false
            val error = IOException(unreachable)
            ready.completeExceptionally(error)
            reattaching.clear()
            reattachingTerms.clear()
            // Requests in flight went over this socket; their replies will never come.
            pending.values.forEach { it.completeExceptionally(error) }
            // Keep trying while a chat or terminal is open, so it picks up again by itself.
            if (anythingLive) scope.launch {
                delay(RETRY_MS)
                if (conn == null && anythingLive) runCatching { connect().ready.await() }
            }
        }
    }

    companion object {
        private const val TIMEOUT_MS = 20_000L
        private const val RETRY_MS = 3_000L

        private val http: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
