package anyfree.tools.wlan.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.flow.StateFlow

/** 高频流只在当前页且界面可见时收集；切页/进后台/息屏都停。 */
internal fun shouldCollect(active: Boolean, started: Boolean): Boolean =
    active && started

/**
 * 密码框和待确认动作（删除/导出/重启）只在当前页且界面可见时保留：
 * 切页、进后台、息屏都清掉解除。原先只在切页时清，进后台再回来
 * 密码还填着、删除还停在「确认删除」，隔了多久都算数——页面保活
 * 不等于把密码和已武装的危险动作一直留着。
 */
internal fun shouldDisarm(active: Boolean, started: Boolean): Boolean =
    !active || !started

/**
 * 页面首次数据等真切到该页再读：四页预热组合时就读，
 * 只看首页也要白解析几十份配置和规则。加载被切页取消时
 * 调用方不标记 loaded，下次切回来重读，不留空列表。
 */
internal fun shouldLoadOnActive(active: Boolean, loaded: Boolean): Boolean =
    active && !loaded

@Composable
internal fun rememberResumeTick(): Int {
    val activity = LocalContext.current as? ComponentActivity
    var tick by remember(activity) { mutableStateOf(0) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) tick++ }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }
    return tick
}

@Composable
internal fun rememberStarted(): Boolean {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    var started by remember(activity) {
        mutableStateOf(
            activity?.lifecycle?.currentState?.isAtLeast(Lifecycle.State.STARTED) ?: true
        )
    }
    DisposableEffect(activity) {
        val lifecycle = activity?.lifecycle
        if (lifecycle == null) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> started = true
                    Lifecycle.Event.ON_STOP -> started = false
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose { lifecycle.removeObserver(observer) }
        }
    }
    return started
}

/**
 * 切页不销毁页面后，隐藏页还订阅高频流（流量每秒一报、抓包条条进）
 * 就是白白重组看不见的界面；整 app 进后台同理，当前页的订阅原来照跑，
 * 抓包记录和流量数字在息屏时还一条条往界面状态里写。
 * 只在当前页且可见时收集，切回来/回前台立刻拿到最新值；
 * 停收期间留着旧值不闪空。
 */
@Composable
fun <T> StateFlow<T>.collectAsStateWhenActive(active: Boolean): State<T> {
    val started = rememberStarted()
    val state = remember(this) { mutableStateOf(value) }
    LaunchedEffect(this, active, started) {
        if (shouldCollect(active, started)) collect { state.value = it }
    }
    return state
}
