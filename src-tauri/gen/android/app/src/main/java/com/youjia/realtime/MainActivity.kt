package com.youjia.realtime

import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebView

/**
 * 主 Activity。
 *
 * 职责：
 * 1) 向 WebView 注入桥接（城市同步 + 主题同步）；
 * 2) 根据主题切换系统状态栏图标颜色。
 *
 * 注入时机的坑：
 *   addJavascriptInterface 必须在页面开始加载前后尽早调用，且 WebView 可能
 *   在 onCreate 之后才被 Wry 创建。只在 onResume 里试一次容易拿不到，
 *   那样前端永远看不到 window.YoujiaNative，城市就同步不到小组件。
 *   这里改为：onCreate / onResume / onWindowFocusChanged 都尝试注入，
 *   注入成功后打标记，避免重复注入。
 */
class MainActivity : TauriActivity() {

  private var bridgeInjected = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    applySystemBarStyle(true)
    window.decorView.post { tryInjectBridge() }
  }

  override fun onResume() {
    super.onResume()
    tryInjectBridge()
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) tryInjectBridge()
  }

  /** 找到 WebView 并注入桥接；成功后通知前端立即补推一次状态，避免冷启动竞态 */
  private fun tryInjectBridge() {
    if (bridgeInjected) return
    try {
      val wv = findWebView(window.decorView) ?: return
      // 同一个 name 重复 add 会覆盖，安全
      wv.addJavascriptInterface(WidgetBridge(this), "YoujiaNative")
      bridgeInjected = true
      Log.i("YoujiaBridge", "YoujiaNative injected")
      wv.post {
        try {
          wv.evaluateJavascript(
            "window.__onYoujiaNativeReady && window.__onYoujiaNativeReady()",
            null
          )
        } catch (_: Throwable) {
        }
      }
    } catch (t: Throwable) {
      Log.w("YoujiaBridge", "inject failed: ${t.message}")
    }
  }

  private fun findWebView(view: View): WebView? {
    if (view is WebView) return view
    if (view is ViewGroup) {
      for (i in 0 until view.childCount) {
        val found = findWebView(view.getChildAt(i))
        if (found != null) return found
      }
    }
    return null
  }

  /**
   * 设置系统栏样式。
   * @param dark true = 深色主题（浅色图标）
   */
  internal fun applySystemBarStyle(dark: Boolean) {
    runOnUiThread {
      try {
        val window = window ?: return@runOnUiThread
        val bg = if (dark) Color.parseColor("#0A0C11") else Color.parseColor("#EEF1F6")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
          window.insetsController?.let { ctrl ->
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
              WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            if (dark) {
              ctrl.setSystemBarsAppearance(0, mask)
            } else {
              ctrl.setSystemBarsAppearance(mask, mask)
            }
          }
        } else {
          @Suppress("DEPRECATION")
          var flags = window.decorView.systemUiVisibility
          flags = if (dark) {
            flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
          } else {
            flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
          }
          @Suppress("DEPRECATION")
          window.decorView.systemUiVisibility = flags
        }

        window.statusBarColor = bg
        window.navigationBarColor = bg
      } catch (_: Throwable) {
      }
    }
  }

  /** 暴露给 JS：window.YoujiaNative.* */
  inner class WidgetBridge(private val ctx: MainActivity) {

    @JavascriptInterface
    fun setCity(slug: String?, name: String?) {
      val s = (slug ?: "").trim()
      if (s.isEmpty()) return
      val sp = ctx.getSharedPreferences("yj_widget", MODE_PRIVATE)
      val old = sp.getString("slug", null)
      sp.edit()
        .putString("slug", s)
        .putString("cityName", (name ?: "").trim().ifEmpty { s })
        .apply()
      Log.i("YoujiaBridge", "setCity: $old -> $s")

      // 城市变了才唤醒小组件刷新
      if (old != s) {
        try {
          OilWidgetProvider.requestRefresh(ctx.applicationContext)
        } catch (t: Throwable) {
          Log.w("YoujiaBridge", "refresh failed: ${t.message}")
        }
      }
    }

    /**
     * 前端推送下次调价目标日期（YYYY-MM-DD）。
     * 小组件保存日期后在每次渲染时按本地当天实时计算剩余天数，跨天自动减 1。
     */
    @JavascriptInterface
    fun setAdjustDate(ymd: String?) {
      val raw = (ymd ?: "").trim()
      val v = if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(raw)) raw else ""
      val sp = ctx.getSharedPreferences("yj_widget", MODE_PRIVATE)
      val old = sp.getString("adjustDate", null) ?: ""
      if (v.isEmpty()) {
        // 仅在原值本来就为空时无需覆盖小组件自己从页面解析出的有效日期
        return
      }
      sp.edit().putString("adjustDate", v).apply()
      if (old != v) {
        try {
          OilWidgetProvider.requestRenderOnly(ctx.applicationContext)
        } catch (t: Throwable) {
          Log.w("YoujiaBridge", "render failed: ${t.message}")
        }
      }
    }

    /**
     * 前端把调价倒计时文案算好后推过来（作为未解析到 adjustDate 时的兜底文案）。
     * 文案例：「调价 1/8 · 14天」「调价 今日24时」。
     * 传空字符串表示不覆盖。
     */
    @JavascriptInterface
    fun setAdjust(text: String?) {
      val v = (text ?: "").trim()
      val sp = ctx.getSharedPreferences("yj_widget", MODE_PRIVATE)
      val old = sp.getString("adjust", null) ?: ""
      sp.edit().putString("adjust", v).apply()

      // 文案变了才重绘，避免无谓刷新
      if (old != v) {
        try {
          OilWidgetProvider.requestRenderOnly(ctx.applicationContext)
        } catch (t: Throwable) {
          Log.w("YoujiaBridge", "render failed: ${t.message}")
        }
      }
    }

    @JavascriptInterface
    fun setTheme(theme: String?) {
      ctx.applySystemBarStyle(theme != "light")
    }
  }

  private companion object {
    const val MODE_PRIVATE = android.content.Context.MODE_PRIVATE
  }
}
