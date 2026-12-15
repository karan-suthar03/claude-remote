package me.karansuthar.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.karansuthar.clauderemote.bridge.TermInfo

/** Opens a new shell on the computer. */
@Composable
internal fun NewTerminalButton(onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.height(56.dp),
    ) {
        Icon(Icons.Default.Terminal, null, Modifier.padding(end = 8.dp))
        Text("Terminal", style = MaterialTheme.typography.titleSmall)
    }
}

/** Opens the computer's desktop: an icon button beside New session and Terminal. */
@Composable
internal fun DesktopButton(onClick: () -> Unit) {
    FilledTonalIconButton(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.size(56.dp),
    ) {
        Icon(Icons.Default.DesktopWindows, "Desktop")
    }
}

/** A terminal running on the computer, in the home list. */
@Composable
internal fun TerminalRow(t: TermInfo, onClick: () -> Unit) {
    Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                Modifier.clickable(onClick = onClick).padding(start = 12.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(36.dp).clip(CircleShape).background(Color(0xFF15161A)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Terminal, null, tint = if (t.alive) Color(0xFF6BC46D) else Color(0xFF6E6F78), modifier = Modifier.size(20.dp))
                }
                Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        t.process ?: t.title.ifBlank { t.shell },
                        style = MaterialTheme.typography.titleSmall,
                        fontFamily = MonoFamily,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (t.alive) "${t.shell} · ${relativeTime(t.lastActive)}" else "ended · ${relativeTime(t.lastActive)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
