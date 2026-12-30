package anyfree.tools.wlan.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import anyfree.tools.wlan.UserRule
import anyfree.tools.wlan.RootBlock
import anyfree.tools.wlan.RootHosts
import anyfree.tools.wlan.RootStage
import anyfree.tools.wlan.UserRuleAction
import anyfree.tools.wlan.UserRuleIndex
import anyfree.tools.wlan.normalizeUserHost
import anyfree.tools.wlan.userRulesSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal const val CUSTOM_RULES = "自定义规则"
private const val PAGE_SIZE = 30

@Composable
internal fun RuleEditor(
    rules: List<UserRule>, input: String, saving: Boolean, notice: String,
    change: (String) -> Unit, save: (String, UserRuleAction?) -> Unit
) {
    val host = remember(input) { normalizeUserHost(input) }
    val index = remember(rules) { UserRuleIndex(rules) }
    val sorted = remember(rules) { rules.sortedBy { it.host } }
    val results = remember(sorted, input) {
        val query = host ?: input.trim()
        if (query.isEmpty()) sorted else sorted.filter { it.host.contains(query, ignoreCase = true) }
    }
    var page by rememberSaveable(input) { mutableIntStateOf(0) }
    val last = (results.size - 1).coerceAtLeast(0) / PAGE_SIZE
    val current = page.coerceAtMost(last)
    Group {
        OutlinedTextField(value = input, onValueChange = { raw ->
            change(if ("://" in raw) normalizeUserHost(raw).orEmpty() else raw.take(512))
        }, singleLine = true, label = { Text("添加或搜索域名") }, placeholder = { Text("example.org") },
            trailingIcon = if (input.isBlank()) null else ({ TextButton(onClick = { change("") }) { Text("清空") } }),
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
        if (host != null) {
            RuleScope(host, index.match(host))
            val root by RootBlock.status.collectAsState()
            if (root.stage == RootStage.ACTIVE || root.stage == RootStage.UNVERIFIED) key(host, root, rules) {
                val detail by produceState("正在核对系统 Hosts…") {
                    delay(250)
                    value = when (withContext(Dispatchers.IO) { RootHosts.exactLiveBlock(RootHosts.readDevice(), host) }) {
                        true -> "Root Hosts：此域名已指向本机空地址"
                        false -> "Root Hosts：无此域名，通道规则仍可拦截"
                        null -> "Root Hosts：未能核对当前文件"
                    }
                }
                SectionCaption(detail, Modifier.padding(bottom = 10.dp))
            }
        }
        else SectionCaption(if (input.isBlank()) "可粘贴网址。规则包含子域名，更具体的规则优先。"
            else "正在搜索。添加时请输入完整域名，不支持 IP 地址。", Modifier.padding(bottom = 10.dp))
        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton("拦截", { if (host != null) save(host, UserRuleAction.BLOCK) }, Modifier.weight(1f),
                enabled = host != null && !saving)
            ActionButton("放行", { if (host != null) save(host, UserRuleAction.ALLOW) }, Modifier.weight(1f),
                enabled = host != null && !saving, container = Chip, foreground = Primary)
        }
        if (notice.isNotBlank() || saving) SectionCaption(if (saving) "正在保存…" else notice, Modifier.padding(bottom = 8.dp))
    }
    Section(if (rules.isEmpty()) "我的规则" else userRulesSummary(rules)) {
        if (results.isEmpty()) SectionCaption(if (rules.isEmpty()) "暂无自定义规则" else "没有匹配的规则",
            Modifier.padding(vertical = 12.dp))
        results.subList(current * PAGE_SIZE, minOf((current + 1) * PAGE_SIZE, results.size)).forEachIndexed { position, rule ->
            key(rule.host) {
                if (position > 0) HorizontalDivider(color = Line)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(rule.host, fontSize = 15.sp, color = Ink, modifier = Modifier.weight(1f).padding(end = 6.dp))
                    Text(if (rule.action == UserRuleAction.ALLOW) "放行" else "拦截", fontSize = 14.sp,
                        color = if (rule.action == UserRuleAction.ALLOW) Primary else Ink)
                    TextButton(onClick = { save(rule.host, null) }, enabled = !saving) { Text("删除", color = Danger) }
                }
            }
        }
        if (last > 0) {
            HorizontalDivider(color = Line)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton({ page = current - 1 }, enabled = current > 0) { Text("上一页") }
                SectionCaption("${current + 1} / ${last + 1}")
                TextButton({ page = current + 1 }, enabled = current < last) { Text("下一页") }
            }
        }
    }
}
