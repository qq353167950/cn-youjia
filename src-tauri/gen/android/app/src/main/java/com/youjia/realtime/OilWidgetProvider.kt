package com.youjia.realtime

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 桌面小组件：显示所选省市的 92# / 95# / 98# / 0# 柴油价格及下次调价倒计时。
 *
 * 说明：
 * - 小组件运行在独立的 AppWidget 广播进程里，拿不到 Tauri WebView 中的 Rust 后端，
 *   因此直接请求省份页，一并提取油价与页面上的「下次油价M月D日24时调整」日期。
 * - 目标调价日期以 YYYY-MM-DD 持久化，每次渲染按设备当天本地日期动态计算剩余天数，
 *   即使多天未打开主 App，倒计时也会每天自动更新，且断网时可离线展示缓存价格。
 */
class OilWidgetProvider : AppWidgetProvider() {

    private data class FetchResult(
        val prices: Map<String, Double>,
        val nextAdjustDate: String?
    )

    companion object {
        const val ACTION_REFRESH = "com.youjia.realtime.WIDGET_REFRESH"

        private const val PREFS = "yj_widget"
        private const val UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        /** 小组件只关心的四个标号，顺序固定 */
        private val GRADES = listOf("92#", "95#", "98#", "0#")

        private val executor = Executors.newSingleThreadExecutor()

        /**
         * 供外部（主 Activity / 前端桥接）调用：立刻刷新所有小组件。
         * 直接复用内部刷新逻辑，不依赖广播是否被系统冻结。
         */
        fun requestRefresh(context: Context) {
            val app = context.applicationContext
            executor.execute {
                doRefresh(app)
            }
        }

        /**
         * 只重绘，不联网。用于前端推送了新调价日期或文案后的即时刷新。
         */
        fun requestRenderOnly(context: Context) {
            val app = context.applicationContext
            Handler(Looper.getMainLooper()).post {
                val mgr = AppWidgetManager.getInstance(app)
                val ids = mgr.getAppWidgetIds(
                    ComponentName(app, OilWidgetProvider::class.java)
                )
                ids.forEach { id -> render(app, mgr, id) }
            }
        }

        /**
         * 真正的刷新体：拉数据 → 写缓存 → 重绘所有实例。
         * 调用方需保证运行在后台线程。
         */
        private fun doRefresh(app: Context) {
            try {
                val slug = prefs(app).getString("slug", "beijing") ?: "beijing"
                val fetched = fetchPrices(slug)
                if (fetched.prices.isNotEmpty()) {
                    val p = prefs(app).edit()
                    GRADES.forEach { g ->
                        fetched.prices[g]?.let { p.putString(g, it.toString()) }
                    }
                    if (!fetched.nextAdjustDate.isNullOrEmpty()) {
                        p.putString("adjustDate", fetched.nextAdjustDate)
                    }
                    p.putString(
                        "updated",
                        SimpleDateFormat("HH:mm", Locale.CHINA).format(Date())
                    )
                    p.putString("error", "0")
                    p.apply()
                } else {
                    prefs(app).edit().putString("error", "1").apply()
                }
            } catch (_: Exception) {
                prefs(app).edit().putString("error", "1").apply()
            }

            // 回到主线程重绘
            Handler(Looper.getMainLooper()).post {
                val mgr = AppWidgetManager.getInstance(app)
                val ids = mgr.getAppWidgetIds(
                    ComponentName(app, OilWidgetProvider::class.java)
                )
                ids.forEach { id -> render(app, mgr, id) }
            }
        }

        private fun prefs(ctx: Context): SharedPreferences =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        /**
         * 抓取并解析省份页的 <div id="youjia"> 区块以及「下次油价M月D日24时调整」日期。
         */
        private fun fetchPrices(slug: String): FetchResult {
            val url = URL("http://www.qiyoujiage.com/$slug.shtml")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                requestMethod = "GET"
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Referer", "http://www.qiyoujiage.com/")
            }
            val html = try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    return FetchResult(emptyMap(), null)
                }
                conn.inputStream.use { s ->
                    BufferedReader(InputStreamReader(s, Charsets.UTF_8)).readText()
                }
            } finally {
                conn.disconnect()
            }

            val nextAdjust = parseNextAdjustDate(html)

            val out = LinkedHashMap<String, Double>()
            val start = html.indexOf("id=\"youjia\"")
            if (start < 0) return FetchResult(out, nextAdjust)
            val block = html.substring(start)

            val dlRegex = Regex("<dt>(.*?)</dt>\\s*<dd>(.*?)</dd>", RegexOption.DOT_MATCHES_ALL)
            for (m in dlRegex.findAll(block)) {
                val label = m.groupValues[1]
                val raw = m.groupValues[2]
                val num = raw.filter { it.isDigit() || it == '.' }
                if (num.isEmpty()) continue
                val price = num.toDoubleOrNull() ?: continue
                if (price <= 0.5 || price >= 30.0) continue

                // 从「北京92#汽油」里取出 92#
                val g = Regex("(\\d+)\\s*#").find(label) ?: continue
                val grade = g.groupValues[1] + "#"
                if (GRADES.contains(grade)) out[grade] = price
                if (out.size >= GRADES.size) break
            }
            return FetchResult(out, nextAdjust)
        }

        /**
         * 解析页面中的「下次油价12月24日24时调整」或「下次油价2027年1月8日24时调整」，
         * 返回合法且落在 [今天, 今天+45天] 内的 YYYY-MM-DD。
         */
        private fun parseNextAdjustDate(html: String): String? {
            val m = Regex("下次油价\\s*(?:(\\d{4})年)?\\s*(\\d{1,2})月(\\d{1,2})[日号]").find(html)
                ?: return null
            val yearStr = m.groupValues[1]
            val month = m.groupValues[2].toIntOrNull() ?: return null
            val day = m.groupValues[3].toIntOrNull() ?: return null
            if (month !in 1..12 || day !in 1..31) return null

            val today = todayMidnight()
            val curYear = today.get(Calendar.YEAR)

            val targetYear = if (yearStr.isNotEmpty()) {
                val y = yearStr.toIntOrNull() ?: return null
                if (!isValidDate(y, month, day)) return null
                y
            } else {
                var bestYear: Int? = null
                var bestAbs = Long.MAX_VALUE
                for (cand in intArrayOf(curYear - 1, curYear, curYear + 1)) {
                    if (!isValidDate(cand, month, day)) continue
                    val diff = abs(daysBetween(today, midnightOf(cand, month, day)))
                    if (diff < bestAbs) {
                        bestAbs = diff
                        bestYear = cand
                    }
                }
                bestYear ?: return null
            }

            val delta = daysBetween(today, midnightOf(targetYear, month, day))
            if (delta !in 0L..45L) return null
            return String.format(Locale.US, "%04d-%02d-%02d", targetYear, month, day)
        }

        private fun todayMidnight(): Calendar =
            Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }

        private fun midnightOf(year: Int, month: Int, day: Int): Calendar =
            Calendar.getInstance().apply {
                clear()
                set(year, month - 1, day, 0, 0, 0)
            }

        private fun isValidDate(year: Int, month: Int, day: Int): Boolean {
            if (month !in 1..12 || day < 1) return false
            val cal = Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(year, month - 1, 1)
            }
            return day <= cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        }

        private fun daysBetween(from: Calendar, to: Calendar): Long {
            val ms = to.timeInMillis - from.timeInMillis
            return Math.round(ms / 86_400_000.0)
        }

        /**
         * 生成右上角调价倒计时文案：
         * 1. 优先用 adjustDate（YYYY-MM-DD）按今天实时算剩余天数；
         * 2. 若无有效 adjustDate，回退到前端同步的 adjust 文案；
         * 3. 仍无时回退到最近刷新时间「更新 HH:mm」。
         */
        private fun buildAdjustDisplay(p: SharedPreferences): String {
            val ymd = p.getString("adjustDate", null)?.trim() ?: ""
            val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").find(ymd)
            if (m != null) {
                val y = m.groupValues[1].toIntOrNull()
                val mo = m.groupValues[2].toIntOrNull()
                val d = m.groupValues[3].toIntOrNull()
                if (y != null && mo != null && d != null && isValidDate(y, mo, d)) {
                    val days = daysBetween(todayMidnight(), midnightOf(y, mo, d))
                    if (days in 0L..45L) {
                        return when {
                            days > 1L -> "调价 ${mo}/${d} · ${days}天"
                            days == 1L -> "调价 明日24时"
                            else -> "调价 今日24时"
                        }
                    }
                }
            }

            // adjustDate 缺失或已过期时，尝试使用前端推送的文案（且非过期）
            val pushed = p.getString("adjust", null)?.trim() ?: ""
            if (pushed.isNotEmpty() && ymd.isEmpty()) {
                return pushed
            }

            val updated = p.getString("updated", null)?.trim() ?: ""
            return if (updated.isNotEmpty()) "更新 $updated" else ""
        }

        /** 渲染一个小组件实例 */
        private fun render(
            context: Context,
            manager: AppWidgetManager,
            widgetId: Int
        ) {
            val p = prefs(context)
            val cityName = p.getString("cityName", "北京") ?: "北京"
            val adjust = buildAdjustDisplay(p)

            val views = RemoteViews(context.packageName, R.layout.widget_oil)
            views.setTextViewText(R.id.w_city, cityName)
            views.setTextViewText(R.id.w_time, adjust)
            views.setViewVisibility(
                R.id.w_time,
                if (adjust.isEmpty()) View.GONE else View.VISIBLE
            )

            val idMap = mapOf(
                "92#" to R.id.w_p92,
                "95#" to R.id.w_p95,
                "98#" to R.id.w_p98,
                "0#" to R.id.w_p0
            )
            GRADES.forEach { g ->
                val num = p.getString(g, null)?.toDoubleOrNull()
                views.setTextViewText(
                    idMap[g] ?: R.id.w_p92,
                    if (num != null) String.format(Locale.CHINA, "%.2f", num) else "--"
                )
            }
            views.setTextViewText(R.id.w_p0_label, "0# 柴油")

            // 点击整块 → 打开 App
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (launch != null) {
                launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                val pi = PendingIntent.getActivity(
                    context,
                    0,
                    launch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.w_root, pi)
            }

            manager.updateAppWidget(widgetId, views)
        }
    }

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        ids.forEach { id ->
            // 先用手上已有的缓存立刻渲染，避免出现空白/加载态
            render(context, manager, id)
        }
        refreshAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_REFRESH -> refreshAll(context)
            Intent.ACTION_DATE_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> requestRenderOnly(context)
        }
    }

    override fun onEnabled(context: Context) {
        refreshAll(context)
    }

    /** 后台拉一次最新价，然后重绘所有实例 */
    private fun refreshAll(context: Context) {
        val app = context.applicationContext
        executor.execute { doRefresh(app) }
    }
}
