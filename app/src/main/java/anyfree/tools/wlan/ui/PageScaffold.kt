package anyfree.tools.wlan.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class LaunchBounds(val container: Rect, val label: Rect?)

internal class LaunchSite {
    private var destination: String? = null
    private var bounds: LaunchBounds? = null

    fun capture(title: String, location: LayoutCoordinates?, label: LayoutCoordinates?) {
        fun LayoutCoordinates?.bounds() = this?.takeIf { it.isAttached }?.boundsInRoot()?.takeUnless { it.isEmpty }
        destination = title
        bounds = location.bounds()?.let { LaunchBounds(it, label.bounds()) }
    }

    fun take(title: String): LaunchBounds? {
        if (title != destination) return null
        destination = null
        return bounds.also { bounds = null }
    }
}

internal val LocalLaunchSite = compositionLocalOf<LaunchSite?> { null }

internal class SheetEntry(private val destination: String, private val site: LaunchSite?) {
    private var location: LayoutCoordinates? = null
    private var label: LayoutCoordinates? = null
    val modifier = Modifier.onGloballyPositioned { location = it }
    val heading = Modifier.onGloballyPositioned { label = it }

    fun open(action: () -> Unit) {
        site?.capture(destination, location, label)
        action()
    }
}

@Composable
internal fun rememberEntry(title: String): SheetEntry {
    val site = LocalLaunchSite.current
    return remember(title, site) { SheetEntry(title, site) }
}

@Composable
internal fun Page(title: String, content: @Composable () -> Unit) {
    ElasticColumn(Modifier.fillMaxSize(),
        Modifier.padding(horizontal = 16.dp)
            .padding(top = 22.dp, bottom = LocalDockInset.current + 16.dp)
    ) {
        val arrival = LocalArrival.current
        Text(title, Modifier.arrive(arrival, 0f, 8f).padding(start = 4.dp), fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, color = Ink)
        Spacer(Modifier.height(18.dp))
        Column(Modifier.arrive(arrival, 0.18f, 19f)) { content() }
    }
}

@Composable
internal fun RowItem(title: String, value: String, tone: Color = Ink, sheet: String? = null, onClick: (() -> Unit)? = null) {
    val entry = sheet?.let { rememberEntry(it) }
    val action = if (onClick != null) {
        val presses = remember { MutableInteractionSource() }
        (entry?.modifier ?: Modifier).bouncy(presses, 0.983f).clickable(
            interactionSource = presses, indication = null
        ) { if (entry != null) entry.open(onClick) else onClick() }
    } else Modifier
    Row(
        Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (value.isNotBlank()) {
            AdaptivePair(
                modifier = Modifier.weight(1f),
                leading = { Text(title, entry?.heading ?: Modifier, fontSize = 16.sp, color = tone) },
                trailing = { Text(value, fontSize = 14.sp, color = Muted) }
            )
        } else {
            Text(title, fontSize = 16.sp, color = tone, modifier = Modifier.weight(1f).then(entry?.heading ?: Modifier))
        }
        if (onClick != null) {
            Spacer(Modifier.width(9.dp))
            NetworkIcon(NetworkSymbol.Next, Muted, Muted, Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun Group(content: @Composable () -> Unit) {
    AppCard { Column(Modifier.padding(horizontal = 15.dp, vertical = 4.dp)) { content() } }
}

@Composable
internal fun Section(title: String, content: @Composable () -> Unit) {
    Spacer(Modifier.height(16.dp))
    AppSectionTitle(title)
    Spacer(Modifier.height(7.dp))
    Group(content)
}

@Composable
internal fun SummaryCard(
    title: String,
    status: String,
    positive: Boolean,
    details: @Composable () -> Unit = {}
) {
    AppCard(contentPadding = 18.dp) {
        AdaptivePair(
            leading = { Text(title, fontWeight = FontWeight.Bold, fontSize = 20.sp, color = Ink) },
            trailing = { StatusPill(status, positive) }
        )
        details()
    }
}

@Composable
internal fun Notice(text: String) {
    if (text.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        SectionCaption(text, Modifier.padding(horizontal = 4.dp))
    }
}
