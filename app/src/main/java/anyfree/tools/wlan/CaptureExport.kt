package anyfree.tools.wlan

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 抓包导出：把当前筛选出的记录写成 CSV，存到用户选的位置。
 * 只导出界面上已有的域名级信息，不含包内容、不含任何配置。
 */
object CaptureExport {

    fun fileName(nowMs: Long): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date(nowMs))
        return "anyfree-capture-$stamp.csv"
    }

    /**
     * 界面列表是最新在前，导出按时间正序，方便对着时间看。
     * 带 BOM，Excel 打开中文不乱码；CRLF 行尾同理。
     */
    fun toCsv(entries: List<CaptureEntry>): String {
        val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        val out = StringBuilder()
        out.append('﻿')
        out.append("时间,域名,应用,类型,路线,原因,结果,上游或目标,耗时ms,应答,下载字节,上传字节\r\n")
        for (entry in entries.asReversed()) {
            val fields = listOf(
                timeFormat.format(Date(entry.timeMs)),
                entry.host,
                entry.app,
                entry.qtype,
                entry.route,
                entry.reason,
                entry.result.label,
                entry.upstream,
                if (entry.latencyMs >= 0) entry.latencyMs.toString() else "",
                entry.answers.joinToString(" "),
                if (entry.downBytes > 0) entry.downBytes.toString() else "",
                if (entry.upBytes > 0) entry.upBytes.toString() else ""
            )
            out.append(fields.joinToString(",") { escape(it) }).append("\r\n")
        }
        return out.toString()
    }

    /** CSV 转义；首字符是 = + - @ 的加单引号，防表格软件把域名当公式执行。 */
    private fun escape(field: String): String {
        val safe = if (field.firstOrNull() in listOf('=', '+', '-', '@')) "'$field" else field
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + safe.replace("\"", "\"\"") + "\""
        } else {
            safe
        }
    }
}
