package me.karansuthar.clauderemote.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import me.karansuthar.clauderemote.App
import me.karansuthar.clauderemote.bridge.BridgeClient
import me.karansuthar.clauderemote.data.Device
import me.karansuthar.clauderemote.data.DesktopSettings
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** X11 keysyms the key bar and keyboard send. */
private object Keysym {
    const val ESCAPE = 0xff1b
    const val TAB = 0xff09
    const val RETURN = 0xff0d
    const val BACKSPACE = 0xff08
    const val DELETE = 0xffff
    const val LEFT = 0xff51
    const val UP = 0xff52
    const val RIGHT = 0xff53
    const val DOWN = 0xff54
    const val HOME = 0xff50
    const val END = 0xff57
    const val PAGE_UP = 0xff55
    const val PAGE_DOWN = 0xff56
    const val SHIFT = 0xffe1
    const val CTRL = 0xffe3
    const val ALT = 0xffe9
    const val SUPER = 0xffeb
}

private object Buttons {
    const val LEFT = 1
    const val RIGHT = 4
    const val WHEEL_UP = 8
    const val WHEEL_DOWN = 16
}

/**
 * The computer's desktop, full screen: video from the bridge, touch as mouse, the phone's
 * keyboard and a key bar. On sway the phone has a display of its own, sized to it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopScreen(app: App, device: Device, onBack: () -> Unit) {
    val client = remember(device.id, device.url) { app.client(device) }
    val prefs by app.settings.desktopFlow.collectAsStateWithLifecycle()
    val connected by client.connected.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val haptics = LocalHapticFeedback.current

    var videoSize by remember { mutableStateOf<IntSize?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var starting by remember { mutableStateOf(true) }
    var surfaceReady by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var keyboard by remember { mutableStateOf(true) }
    var retry by remember { mutableStateOf(0) }
    val modifiers = remember { mutableStateOf(setOf<Int>()) }
    val decoder = remember { AtomicReference<DesktopDecoder?>(null) }
    val keyInput = remember { AtomicReference<View?>(null) }

    val listener = remember {
        object : BridgeClient.DesktopListener {
            override fun onVideo(accessUnit: ByteArray) {
                decoder.get()?.decode(accessUnit)
            }

            override fun onStopped(message: String) {
                view.post { error = message }
            }
        }
    }

    // The display size to ask for: a landscape desktop, like a laptop's, above the trackpad
    // and keyboard ("auto": 1600x900, as large as fits this phone's decoder).
    val (width, height) = remember(prefs.resolution) {
        prefs.resolution.split('x').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 }?.let { it[0] to it[1] }
            ?: DesktopDecoder.fit(AUTO_WIDTH, AUTO_HEIGHT)
    }
    val scale = prefs.scale.toFloatOrNull() ?: autoScale(width)

    LaunchedEffect(width, height, scale, prefs.fps, prefs.kbps, prefs.display, surfaceReady, retry) {
        if (!surfaceReady || width <= 0 || height <= 0) return@LaunchedEffect
        delay(250)   // settle after a rotation before resizing the display
        starting = true
        error = null
        try {
            val fields = JSONObject().put("width", width).put("height", height).put("scale", scale.toDouble())
                .put("fps", prefs.fps).put("kbps", prefs.kbps)
            if (prefs.display.isNotEmpty()) fields.put("display", prefs.display)
            client.startDesktop(fields, listener)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.humanMessage("Couldn't show the desktop.")
        } finally {
            starting = false
        }
    }
    DisposableEffect(client) { onDispose { client.stopDesktop(listener) } }

    fun pointer(x: Int, y: Int, buttons: Int) = client.desktopPointer(x, y, buttons)

    /** Presses [keysym] with the sticky modifiers held, then releases them all. */
    fun press(keysym: Int) {
        val held = modifiers.value
        held.forEach { client.desktopKey(it, true) }
        client.desktopKey(keysym, true)
        client.desktopKey(keysym, false)
        held.reversed().forEach { client.desktopKey(it, false) }
        modifiers.value = emptySet()
    }

    fun type(text: String) {
        if (modifiers.value.isEmpty()) {
            client.desktopText(text)
        } else {
            text.codePoints().forEach { cp -> press(if (cp == '\n'.code) Keysym.RETURN else if (cp < 0x100) cp else 0x01000000 + cp) }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Clear of the status bar, rounded corners, camera cutout, navigation bar and keyboard.
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            // Laptop layout: the desktop across the top, the trackpad below it, keys and keyboard last.
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                val size = videoSize ?: IntSize(width.coerceAtLeast(1), height.coerceAtLeast(1))
                val trackpad = prefs.input != "touch"
                val ratio = size.width.toFloat() / size.height
                Column(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxWidth().aspectRatio(ratio, matchHeightConstraintsFirst = ratio < 1f)) {
                    AndroidView(
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(
                                    object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(h: SurfaceHolder) {
                                            android.util.Log.d("DesktopDecoder", "surface created")
                                            decoder.getAndSet(
                                                DesktopDecoder(
                                                    h.surface,
                                                    onSize = { w, hh -> post { videoSize = IntSize(w, hh) } },
                                                    onError = { msg -> post { error = msg } },
                                                ),
                                            )?.release()
                                            surfaceReady = true
                                            retry++   // a new decoder needs a keyframe: restart the stream
                                        }

                                        override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hh: Int) {}

                                        override fun surfaceDestroyed(h: SurfaceHolder) {
                                            surfaceReady = false
                                            decoder.getAndSet(null)?.release()
                                        }
                                    },
                                )
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (!trackpad) {
                        TouchLayer(
                            videoSize = size,
                            onPointer = ::pointer,
                            onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress) },
                        )
                    }
                }
                if (trackpad) {
                    // The trackpad surface; touches on the desktop above move the cursor too.
                    Box(
                        Modifier.weight(1f).fillMaxWidth().padding(12.dp)
                            .clip(RoundedCornerShape(16.dp)).background(Color(0xFF1A1B20)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Trackpad", color = Color(0xFF55565E), fontSize = 13.sp)
                    }
                }
                }
                if (trackpad) TrackpadLayer(videoSize = size, onPointer = ::pointer)
                if (starting && videoSize == null) CircularProgressIndicator(color = BrandCoral)
                error?.let { msg ->
                    Column(
                        Modifier.padding(24.dp).clip(RoundedCornerShape(16.dp)).background(Color(0xEE22232A)).padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(msg, color = TabText, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            TextButton(onClick = onBack) { Text("Back") }
                            Button(onClick = { retry++ }) { Text("Retry") }
                        }
                    }
                }
                if (!connected && error == null && !starting) {
                    Text(
                        "Reconnecting to ${device.displayName}…",
                        color = Color.Black,
                        modifier = Modifier.align(Alignment.TopCenter).background(Color(0xFFE0B04A)).padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                }
            }
            if (keyboard) {
                DesktopKeyBar(modifiers = modifiers.value, onModifier = { m ->
                    modifiers.value = if (m in modifiers.value) modifiers.value - m else modifiers.value + m
                }, onKey = ::press)
            }
        }

        // The phone keyboard's input goes here (an invisible view that has focus while shown).
        AndroidView(
            factory = { ctx ->
                KeyCaptureView(ctx, onText = ::type, onKey = ::press).also { keyInput.set(it) }
            },
            modifier = Modifier.size(1.dp),
        )
        LaunchedEffect(keyboard) {
            delay(300)   // the view must be attached (and the window focused) to show the keyboard
            val v = keyInput.get() ?: return@LaunchedEffect
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (keyboard) {
                v.requestFocus()
                imm.showSoftInput(v, 0)
            } else {
                imm.hideSoftInputFromWindow(v.windowToken, 0)
            }
        }

        // Controls: small, over the desktop; drag them anywhere (the spot is remembered).
        val controlsOffset = remember { mutableStateOf(app.settings.desktopControlsOffset) }
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .safeDrawingPadding()
                .offset { IntOffset(controlsOffset.value.first.roundToInt(), controlsOffset.value.second.roundToInt()) }
                .padding(8.dp)
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { app.settings.desktopControlsOffset = controlsOffset.value }) { change, drag ->
                        change.consume()
                        val (x, y) = controlsOffset.value
                        controlsOffset.value = (x + drag.x) to (y + drag.y)
                    }
                }
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0x99000000)),
        ) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
            IconButton(onClick = { keyboard = !keyboard }) {
                Icon(Icons.Default.Keyboard, if (keyboard) "Hide keyboard" else "Keyboard", tint = if (keyboard) BrandCoral else Color.White)
            }
            IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Display settings", tint = Color.White) }
        }

        if (showSettings) {
            DesktopSettingsDialog(
                client = client,
                prefs = prefs,
                autoSize = DesktopDecoder.fit(AUTO_WIDTH, AUTO_HEIGHT),
                onChange = { change -> app.settings.updateDesktop(change) },
                onDismiss = { showSettings = false },
            )
        }
    }
}

private const val AUTO_WIDTH = 1600
private const val AUTO_HEIGHT = 900

/** Scale for a display [width] pixels wide shown across a phone: 1280 logical pixels wide, in quarter steps. */
private fun autoScale(width: Int): Float = ((width / 1280f) * 4).roundToInt().coerceIn(4, 8) / 4f

/**
 * Touch as a mouse on the desktop: tap clicks, long-press right-clicks, drag drags with the
 * left button, two fingers scroll.
 */
@Composable
private fun TouchLayer(videoSize: IntSize, onPointer: (Int, Int, Int) -> Unit, onLongPress: () -> Unit) {
    var layout by remember { mutableStateOf(IntSize.Zero) }
    val size by rememberUpdatedState(videoSize)
    val send by rememberUpdatedState(onPointer)
    val buzz by rememberUpdatedState(onLongPress)
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { layout = it }
            .pointerInput(Unit) {
                fun map(p: Offset): Pair<Int, Int> {
                    val w = layout.width.coerceAtLeast(1)
                    val h = layout.height.coerceAtLeast(1)
                    return (p.x / w * size.width).roundToInt().coerceIn(0, size.width - 1) to
                        (p.y / h * size.height).roundToInt().coerceIn(0, size.height - 1)
                }
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val start = down.position
                    val (sx, sy) = map(start)
                    var mode = 0             // 0 undecided, 1 drag, 2 scroll, 3 done (long press)
                    var last = start
                    var scrollY = 0f
                    while (true) {
                        val event = if (mode == 0) {
                            withTimeoutOrNull(LONG_PRESS_MS) { awaitPointerEvent() }
                        } else {
                            awaitPointerEvent()
                        }
                        if (event == null) {
                            // Held still: right click.
                            send(sx, sy, 0)
                            send(sx, sy, Buttons.RIGHT)
                            send(sx, sy, 0)
                            buzz()
                            mode = 3
                            continue
                        }
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) {
                            val (x, y) = map(last)
                            when (mode) {
                                0 -> { send(sx, sy, 0); send(sx, sy, Buttons.LEFT); send(sx, sy, 0) }
                                1 -> send(x, y, 0)
                            }
                            break
                        }
                        if (pressed.size >= 2 && mode != 1 && mode != 3) {
                            // Two fingers: scroll by their average movement.
                            if (mode != 2) send(sx, sy, 0)
                            mode = 2
                            scrollY += pressed.map { it.positionChange().y }.average().toFloat()
                            while (abs(scrollY) >= SCROLL_STEP_PX) {
                                // Fingers up = content down, like a phone.
                                val wheel = if (scrollY < 0) Buttons.WHEEL_DOWN else Buttons.WHEEL_UP
                                send(sx, sy, wheel)
                                send(sx, sy, 0)
                                scrollY -= if (scrollY < 0) -SCROLL_STEP_PX else SCROLL_STEP_PX
                            }
                            pressed.forEach { it.consume() }
                            continue
                        }
                        val p = pressed.first().position
                        if (mode == 0 && hypot(p.x - start.x, p.y - start.y) > slop) {
                            mode = 1
                            send(sx, sy, 0)
                            send(sx, sy, Buttons.LEFT)
                        }
                        if (mode == 1) {
                            val (x, y) = map(p)
                            send(x, y, Buttons.LEFT)
                        }
                        last = p
                        pressed.forEach { it.consume() }
                    }
                }
            },
    )
}

/**
 * The screen as a laptop trackpad: one finger moves the cursor (faster when quick), tap
 * clicks, two-finger tap right-clicks, two fingers scroll, double-tap and hold to drag.
 */
@Composable
private fun TrackpadLayer(videoSize: IntSize, onPointer: (Int, Int, Int) -> Unit) {
    var layout by remember { mutableStateOf(IntSize.Zero) }
    val size by rememberUpdatedState(videoSize)
    val send by rememberUpdatedState(onPointer)
    // The cursor, in desktop pixels; starts in the middle.
    val cursor = remember { floatArrayOf(-1f, -1f) }
    val scope = rememberCoroutineScope()
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { layout = it }
            .pointerInput(Unit) {
                val slop = viewConfiguration.touchSlop
                var lastTapUp = 0L
                var lastTap = Offset.Zero
                // A tap's click waits a moment: touching again in time turns it into a drag
                // (or, tapped again, a double-click) instead of click + press.
                var pendingClick: Job? = null
                fun at(buttons: Int) {
                    if (cursor[0] < 0) { cursor[0] = size.width / 2f; cursor[1] = size.height / 2f }
                    cursor[0] = cursor[0].coerceIn(0f, size.width - 1f)
                    cursor[1] = cursor[1].coerceIn(0f, size.height - 1f)
                    send(cursor[0].roundToInt(), cursor[1].roundToInt(), buttons)
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val t0 = down.uptimeMillis
                    // Down again right after a tap, in about the same place: drag (or double-click).
                    val armed = pendingClick?.isActive == true && t0 - lastTapUp < DOUBLE_TAP_MS && (down.position - lastTap).getDistance() < 120f
                    pendingClick?.cancel()
                    pendingClick = null
                    var dragging = false
                    var moved = 0f
                    var speed = 0f
                    var lastSent = -1 to -1
                    var fingers = 1
                    var scrollY = 0f
                    // Desktop pixels per finger pixel: a swipe across the pad crosses about the desktop.
                    val base = size.width.toFloat() / layout.width.coerceAtLeast(1)
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        fingers = maxOf(fingers, pressed.size)
                        if (pressed.isEmpty()) {
                            val up = event.changes.first().uptimeMillis
                            when {
                                dragging -> at(0)
                                moved < slop && up - t0 < TAP_MS && fingers >= 2 -> { at(Buttons.RIGHT); at(0) }
                                // Second tap: the double-click (the first click was held back).
                                armed && moved < slop -> { at(Buttons.LEFT); at(0); at(Buttons.LEFT); at(0) }
                                moved < slop && up - t0 < TAP_MS -> {
                                    lastTapUp = up
                                    lastTap = down.position
                                    pendingClick = scope.launch {
                                        delay(DOUBLE_TAP_MS)
                                        at(Buttons.LEFT)
                                        at(0)
                                    }
                                }
                            }
                            break
                        }
                        if (pressed.size >= 2 && !dragging) {
                            val dy = pressed.map { it.positionChange().y }.average().toFloat()
                            moved += abs(dy)
                            scrollY += dy
                            while (abs(scrollY) >= SCROLL_STEP_PX) {
                                at(if (scrollY < 0) Buttons.WHEEL_DOWN else Buttons.WHEEL_UP)
                                at(0)
                                scrollY -= if (scrollY < 0) -SCROLL_STEP_PX else SCROLL_STEP_PX
                            }
                        } else if (pressed.size == 1 && fingers == 1) {
                            val change = pressed.first()
                            val d = change.positionChange()
                            val dist = d.getDistance()
                            moved += dist
                            // Still within a tap's wobble: don't move the cursor (taps land where aimed).
                            if (dist > 0f && moved > slop) {
                                // Speed smoothed over a few events (single events are spiky), then
                                // slow = precise (0.8x), fast = further (up to 3x), like a laptop.
                                val dt = (change.uptimeMillis - change.previousUptimeMillis).coerceAtLeast(4)
                                speed = speed * 0.7f + (dist / dt) * 0.3f   // px per ms
                                val accel = 0.8f + ((speed - 0.4f) * 1.2f).coerceIn(0f, 2.2f)
                                if (cursor[0] < 0) { cursor[0] = size.width / 2f; cursor[1] = size.height / 2f }
                                // Tap, then touch and move: hold the button down and drag.
                                if (armed && !dragging) {
                                    dragging = true
                                    at(Buttons.LEFT)
                                }
                                cursor[0] += d.x * base * accel
                                cursor[1] += d.y * base * accel
                                // Only when it lands on another pixel: no stream of identical events.
                                val px = cursor[0].roundToInt() to cursor[1].roundToInt()
                                if (px != lastSent) {
                                    lastSent = px
                                    at(if (dragging) Buttons.LEFT else 0)
                                }
                            }
                        }
                        pressed.forEach { it.consume() }
                    }
                }
            },
    )
}

private const val TAP_MS = 250L
private const val DOUBLE_TAP_MS = 250L
private const val LONG_PRESS_MS = 450L
private const val SCROLL_STEP_PX = 48f

/** Esc, Tab, modifiers, arrows... for desktop apps; modifiers apply to the next key. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopKeyBar(modifiers: Set<Int>, onModifier: (Int) -> Unit, onKey: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF1C1D22)).horizontalScroll(rememberScrollState()).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        @Composable
        fun key(label: String, active: Boolean = false, onClick: () -> Unit) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (active) BrandCoral else Color(0xFF2A2B31))
                    .clickable(onClick = onClick)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = TabText, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
        key("Esc") { onKey(Keysym.ESCAPE) }
        key("Tab") { onKey(Keysym.TAB) }
        key("Ctrl", Keysym.CTRL in modifiers) { onModifier(Keysym.CTRL) }
        key("Alt", Keysym.ALT in modifiers) { onModifier(Keysym.ALT) }
        key("Super", Keysym.SUPER in modifiers) { onModifier(Keysym.SUPER) }
        key("Shift", Keysym.SHIFT in modifiers) { onModifier(Keysym.SHIFT) }
        key("←") { onKey(Keysym.LEFT) }
        key("↑") { onKey(Keysym.UP) }
        key("↓") { onKey(Keysym.DOWN) }
        key("→") { onKey(Keysym.RIGHT) }
        key("Home") { onKey(Keysym.HOME) }
        key("End") { onKey(Keysym.END) }
        key("PgUp") { onKey(Keysym.PAGE_UP) }
        key("PgDn") { onKey(Keysym.PAGE_DOWN) }
        key("Del") { onKey(Keysym.DELETE) }
    }
}

/**
 * Receives the soft keyboard's typing: committed text goes out as text, backspace and enter
 * as keys. A password-style field, so the keyboard sends characters as typed (no composing).
 */
private class KeyCaptureView(context: Context, val onText: (String) -> Unit, val onKey: (Int) -> Unit) : View(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                if (text.isNotEmpty()) onText(text.toString())
                return true
            }

            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
                // Some keyboards compose anyway: send it straight away.
                if (text.isNotEmpty()) onText(text.toString())
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtMost(64)) { onKey(Keysym.BACKSPACE) }
                repeat(afterLength.coerceAtMost(64)) { onKey(Keysym.DELETE) }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action != KeyEvent.ACTION_DOWN) return true
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DEL -> onKey(Keysym.BACKSPACE)
                    KeyEvent.KEYCODE_FORWARD_DEL -> onKey(Keysym.DELETE)
                    KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> onKey(Keysym.RETURN)
                    KeyEvent.KEYCODE_TAB -> onKey(Keysym.TAB)
                    KeyEvent.KEYCODE_DPAD_LEFT -> onKey(Keysym.LEFT)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> onKey(Keysym.RIGHT)
                    KeyEvent.KEYCODE_DPAD_UP -> onKey(Keysym.UP)
                    KeyEvent.KEYCODE_DPAD_DOWN -> onKey(Keysym.DOWN)
                    else -> event.unicodeChar.takeIf { it != 0 }?.let { onText(String(Character.toChars(it))) }
                }
                return true
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                onKey(Keysym.RETURN)
                return true
            }
        }
    }
}

/** Resolution, scale, frame rate and quality of the phone's display. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DesktopSettingsDialog(
    client: BridgeClient,
    prefs: DesktopSettings,
    autoSize: Pair<Int, Int>,
    onChange: ((DesktopSettings) -> DesktopSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Display") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                @Composable
                fun <T> choices(label: String, options: List<Pair<T, String>>, selected: T, pick: (T) -> Unit) {
                    SectionLabel(label, Modifier.padding(top = 12.dp, bottom = 4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        options.forEach { (value, text) ->
                            FilterChip(selected = value == selected, onClick = { pick(value) }, label = { Text(text) })
                        }
                    }
                }
                // What this computer can show: its displays (to mirror) and, maybe, a separate one.
                var displays by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
                LaunchedEffect(client) {
                    runCatching {
                        val r = client.request("desktop_info")
                        val list = r.optJSONArray("displays")
                        displays = buildList {
                            for (i in 0 until (list?.length() ?: 0)) {
                                val d = list!!.getJSONObject(i)
                                val size = if (d.isNull("width")) "" else " · ${d.optInt("width")}×${d.optInt("height")}"
                                add(d.optString("id") to "Mirror ${d.optString("name")}$size")
                            }
                            if (r.optBoolean("separate")) add("separate" to "Separate display")
                        }
                    }
                }
                if (displays.isNotEmpty()) {
                    val selected = prefs.display.ifEmpty { displays.first().first }
                    choices("Display", displays, selected) { v -> onChange { it.copy(display = v) } }
                }
                val (aw, ah) = autoSize
                choices(
                    "Resolution",
                    listOf("auto" to "Auto (${aw}×$ah)", "1280x720" to "1280×720", "1600x900" to "1600×900", "1920x1080" to "1920×1080", "2560x1440" to "2560×1440"),
                    prefs.resolution,
                ) { v -> onChange { it.copy(resolution = v) } }
                choices(
                    "Scale",
                    listOf("auto" to "Auto", "1" to "100%", "1.25" to "125%", "1.5" to "150%", "2" to "200%"),
                    prefs.scale,
                ) { v -> onChange { it.copy(scale = v) } }
                choices("Input", listOf("trackpad" to "Trackpad", "touch" to "Direct touch"), prefs.input) { v -> onChange { it.copy(input = v) } }
                choices("Frame rate", listOf(30 to "30 fps", 60 to "60 fps"), prefs.fps) { v -> onChange { it.copy(fps = v) } }
                choices(
                    "Quality",
                    listOf(3000 to "Data saver", 6000 to "Balanced", 12000 to "High", 20000 to "Best"),
                    prefs.kbps,
                ) { v -> onChange { it.copy(kbps = v) } }
                Text(
                    "Auto fits the display to this phone's screen, turning with it. The phone has a display of its own on the computer: other screens aren't changed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}
