package anyfree.tools.wlan

/**
 * 界面异步读的最新赢门：同一份状态的多次 IO 读取并发在途时，
 * 只许最后发起的那次把结果写回界面。
 *
 * 连接页配置列表就是这样：导入后刷新、删配置后刷新、选最快后
 * 刷新各起一个协程，IO 完成顺序不保证与发起顺序一致。旧刷新
 * 晚回来会把已删的配置盖回列表、把用户刚点的节点（删除目标）
 * 换回旧的，点删除就删错配置。begin 领令牌，写回前验令牌，
 * 被更新的读取取代的旧结果直接丢弃。
 *
 * invalidate 给「本地状态已被用户手动改过」用：不发起新读取，
 * 只作废在途旧结果，免得它回来盖掉手动选择。令牌 0 是初始
 * 代次，没人 begin/invalidate 过时算当前，手动改过一次就作废。
 */
internal class LatestWinsGate {
    private var current = 0L

    /** 发起一次新读取：领令牌，之前在途的全部作废。 */
    @Synchronized
    fun begin(): Long = ++current

    /** 本地状态已手动改过：在途旧结果不许再写回。 */
    @Synchronized
    fun invalidate() {
        current++
    }

    /** 当前代次令牌，供「读取期间没人手动改过」这类比对。 */
    @Synchronized
    fun currentToken(): Long = current

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == current
}
