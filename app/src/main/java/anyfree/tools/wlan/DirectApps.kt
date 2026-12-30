package anyfree.tools.wlan

import android.content.Context
import android.content.Intent

/** 一个可勾选直连的应用。只记名字和包名，不读应用数据。 */
data class DirectApp(val label: String, val packageName: String)

/** 已选的排前面，其余按名字排，找起来快。 */
fun sortDirectApps(apps: List<DirectApp>, selected: Set<String>): List<DirectApp> =
    apps.sortedWith(
        compareByDescending<DirectApp> { it.packageName in selected }
            .thenBy { it.label.lowercase() }
            .thenBy { it.packageName }
    )

/** 按应用名或包名搜，空搜返回全部。 */
fun filterDirectApps(apps: List<DirectApp>, query: String): List<DirectApp> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return apps
    return apps.filter {
        it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
    }
}

/**
 * 指定直连的应用：全开时这些应用不走 VPN 出口（支付、游戏怕异地 IP），
 * 但仍进通道过广告拦截。只在全开模式有意义，直连模式本来就全直连。
 */
object DirectApps {

    private fun prefs(context: Context) =
        context.getSharedPreferences("anyfree", Context.MODE_PRIVATE)

    // 名单内存缓存：勾选后界面立刻重读、引擎重载立刻用新名单，
    // 都只读缓存；commit 排后台串行写（见 PrefsWriter），
    // 勾选点击不在主线程 fsync
    private val cache = CachedPref<Set<String>>()

    fun packages(context: Context): Set<String> = cache.get {
        prefs(context).getStringSet("direct_packages", emptySet())
            ?.toSet() ?: emptySet()
    }

    // 读-改-写持锁：快速连勾两个应用时后写不能盖掉先勾的
    private val lock = Any()

    private fun persist(context: Context, next: Set<String>) {
        cache.set(next)
        val app = context.applicationContext
        PrefsWriter.enqueue("direct_packages") {
            prefs(app).edit().putStringSet("direct_packages", next).commit()
        }
    }

    fun setSelected(context: Context, packageName: String, selected: Boolean) {
        synchronized(lock) {
            val next = packages(context).toMutableSet()
            if (selected) next += packageName else next -= packageName
            persist(context, next)
        }
    }

    /** 批量并入（备份恢复）：整批只排一次落盘，不逐个 commit。 */
    fun addAll(context: Context, packageNames: Collection<String>) {
        if (packageNames.isEmpty()) return
        synchronized(lock) {
            persist(context, packages(context) + packageNames)
        }
    }

    /**
     * 桌面上能打开的应用（清单里声明了 queries，不用申请全部应用权限）。
     * 排除自己：本 app 本来就不进自己的通道。
     */
    fun installed(context: Context): List<DirectApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching { pm.queryIntentActivities(intent, 0) }
            .getOrDefault(emptyList())
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                DirectApp(
                    label = info.loadLabel(pm).toString().ifBlank { pkg },
                    packageName = pkg
                )
            }
            .distinctBy { it.packageName }
    }
}
