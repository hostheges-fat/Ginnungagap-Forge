package anyfree.tools.wlan.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.heightIn
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun AdaptivePair(
    modifier: Modifier = Modifier,
    equalColumns: Boolean = false,
    leading: @Composable () -> Unit,
    trailing: @Composable () -> Unit
) {
    Layout(
        modifier = modifier.fillMaxWidth(),
        content = {
            Box { leading() }
            Box { trailing() }
        }
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val first = children[0].measure(loose)
        val second = children[1].measure(loose)
        val width = constraints.maxWidth
        val gap = 12.dp.roundToPx()
        val required = if (equalColumns) maxOf(first.width, second.width) * 2 else first.width + second.width
        val stacked = required + gap > width
        val height = if (stacked) first.height + 4.dp.roundToPx() + second.height
            else maxOf(first.height, second.height)
        layout(width, height) {
            if (stacked) {
                first.placeRelative(0, 0)
                second.placeRelative(0, height - second.height)
            } else {
                first.placeRelative(0, (height - first.height) / 2)
                val secondStart = if (equalColumns) (width + gap) / 2 else width - second.width
                second.placeRelative(secondStart, (height - second.height) / 2)
            }
        }
    }
}

@Composable
fun AppCard(
    modifier: Modifier = Modifier,
    color: Color? = null,
    contentPadding: Dp = 0.dp,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(25.dp),
        color = color ?: Card,
        tonalElevation = 0.dp
    ) {
        Column(Modifier.fillMaxWidth().padding(contentPadding)) { content() }
    }
}

@Composable
fun ActionButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    container: Color = Primary,
    foreground: Color = OnPrimary
) {
    val presses = remember { MutableInteractionSource() }
    val fill = animateColorAsState(container, InkMotion, label = "actionFill")
    val text = animateColorAsState(foreground, InkMotion, label = "actionText")
    Button(
        onClick = onClick,
        interactionSource = presses,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = fill.value, contentColor = text.value,
            disabledContainerColor = Chip, disabledContentColor = Muted
        ),
        shape = CircleShape,
        modifier = modifier.bouncy(presses).fillMaxWidth().heightIn(min = 48.dp)
    ) {
        Text(label, fontSize = 16.sp, lineHeight = 22.sp, textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun ModePicker(direct: Boolean, change: (Boolean) -> Unit) {
    val selection = animateFloatAsState(if (direct) 1f else 0f, PageMotion, label = "routeChoice")
    Box(Modifier.fillMaxWidth().selectableGroup().background(Chip, CircleShape).padding(4.dp)) {
        Box(Modifier.matchParentSize().layout { child, constraints ->
            val width = constraints.maxWidth
            val half = width / 2
            val pill = child.measure(constraints.copy(minWidth = half, maxWidth = half))
            layout(width, pill.height) {
                pill.placeRelative(((width - half) * selection.value).toInt(), 0)
            }
        }.background(Primary, CircleShape))
        Row(Modifier.fillMaxWidth()) {
            listOf("智能分流", "仅用直连").forEachIndexed { index, label ->
                val selected = direct == (index == 1)
                val tint = animateColorAsState(if (selected) OnPrimary else Muted, InkMotion, label = "routeText")
                val presses = remember { MutableInteractionSource() }
                Box(Modifier.weight(1f).bouncy(presses).clip(CircleShape)
                    .selectable(selected, interactionSource = presses, indication = null, role = Role.RadioButton) { change(index == 1) }
                    .heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center) {
                    Text(label, color = tint.value, fontSize = 15.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
fun AppSectionTitle(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = Ink,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold
        )
        if (trailing != null) {
            Spacer(Modifier.weight(1f))
            trailing()
        }
    }
}

@Composable
fun StatusPill(
    label: String,
    positive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val tint = if (positive) Primary else WarmText
    Row(
        modifier = modifier
            .background(if (positive) Chip else Orange.copy(alpha = 0.16f), CircleShape)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(Modifier.size(7.dp).background(tint, CircleShape))
        Text(label, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun MetricGrid(
    items: List<MetricItem>,
    modifier: Modifier = Modifier
) {
    require(items.size == 4) { "MetricGrid requires exactly four items" }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val compact = maxWidth / 2 < with(LocalDensity.current) { 32.dp + 13.sp.toDp() * 7.5f }
        Column {
            repeat(2) { row ->
                Row(Modifier.fillMaxWidth()) {
                    MetricCell(items[row * 2], compact, Modifier.weight(1f))
                    MetricCell(items[row * 2 + 1], compact, Modifier.weight(1f))
                }
            }
        }
    }
}

data class MetricItem(
    val icon: NetworkSymbol,
    val label: String,
    val value: String,
    val unit: String = ""
)

@Composable
private fun MetricCell(item: MetricItem, compact: Boolean, modifier: Modifier) {
    Column(modifier.padding(start = 15.dp, end = if (compact) 4.dp else 12.dp, top = 9.dp, bottom = 9.dp)) {
        Text(item.label, color = Muted, fontSize = 13.sp)
        val secondary = Muted
        Text(
            buildAnnotatedString {
                append(item.value)
                if (item.unit.isNotEmpty() && item.value != "—") {
                    withStyle(SpanStyle(color = secondary, fontSize = 13.sp, fontWeight = FontWeight.Normal)) {
                        append(" ${item.unit}")
                    }
                }
            },
            color = if (item.value == "—") Faint else Ink,
            fontSize = if (compact) 18.sp else 21.sp, letterSpacing = 0.sp, fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
internal fun SettingSwitch(
    title: String,
    caption: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 56.dp).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 16.sp, color = Ink)
            Spacer(Modifier.height(3.dp))
            SectionCaption(caption)
        }
        Switch(
            checked = checked, enabled = enabled, onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedTrackColor = Primary, checkedThumbColor = OnPrimary)
        )
    }
}

@Composable
fun SectionCaption(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        modifier = modifier,
        color = Muted,
        fontSize = 13.sp,
        lineHeight = 18.sp
    )
}
