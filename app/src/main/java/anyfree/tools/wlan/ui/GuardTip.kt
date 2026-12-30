package anyfree.tools.wlan.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.GuardHint

@Composable
internal fun GuardTip(hint: GuardHint?, onOpen: (GuardHint) -> Unit) {
    if (hint == null) return
    AppCard(color = Orange.copy(alpha = 0.12f), contentPadding = 14.dp) {
        Column {
            Text(hint.title, color = WarmText, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(5.dp))
            Text(hint.detail, color = Muted, fontSize = 13.sp, lineHeight = 18.sp)
            Spacer(Modifier.height(2.dp))
            TextButton(onClick = { onOpen(hint) }) {
                Text("去处理", color = WarmText)
            }
        }
    }
}
