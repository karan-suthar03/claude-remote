package me.karansuthar.clauderemote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.karansuthar.clauderemote.bridge.TermInfo

private val BarColor = Color(0xFF1C1D22)
private val TabSelected = Color(0xFF2E2F36)
internal val TabText = Color(0xFFE6E4DF)
private val TabTextDim = Color(0xFF9A9AA3)
private val Running = Color(0xFF6BC46D)
private val Ended = Color(0xFF6E6F78)

/** Top bar of the terminal screen: back, a tab per terminal (scrolls), new tab, and [menu]. */
@Composable
fun TerminalTabs(
    terms: List<TermInfo>,
    selected: String?,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNew: () -> Unit,
    opening: Boolean,
    menu: @Composable () -> Unit,
) {
    val list = rememberLazyListState()
    LaunchedEffect(selected, terms.size) {
        val i = terms.indexOfFirst { it.id == selected }
        if (i >= 0) list.animateScrollToItem(i)
    }
    Row(
        Modifier.fillMaxWidth().height(52.dp).background(BarColor),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = TabText) }
        LazyRow(
            state = list,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(terms, key = { it.id }) { t ->
                val isSelected = t.id == selected
                Row(
                    Modifier
                        .height(36.dp)
                        .widthIn(max = 180.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) TabSelected else Color.Transparent)
                        .clickable { onSelect(t.id) }
                        .padding(start = 10.dp, end = if (isSelected) 2.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(if (t.alive) Running else Ended))
                    Text(
                        t.label,
                        color = if (isSelected) TabText else TabTextDim,
                        fontFamily = MonoFamily,
                        fontSize = 13.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = 8.dp).weight(1f, fill = false),
                    )
                    if (isSelected) {
                        IconButton(onClick = { onClose(t.id) }, modifier = Modifier.size(30.dp)) {
                            Icon(Icons.Default.Close, "Close ${t.label}", tint = TabTextDim, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }
        IconButton(onClick = onNew, enabled = !opening) {
            if (opening) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = BrandCoral)
            } else {
                Icon(Icons.Default.Add, "New terminal", tint = TabText)
            }
        }
        menu()
    }
}
