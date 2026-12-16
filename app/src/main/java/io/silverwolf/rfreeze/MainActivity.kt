package io.silverwolf.rfreeze

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebView
import android.webkit.WebViewClient

/** WebView 承载 GUI；业务请求只走 http://127.0.0.1:8790 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private var appearancePort: WebMessagePort? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 顺手把前台服务拉起来（点图标也保活）
        startForegroundService(Intent(this, FreezeService::class.java))

        // Android 13+ 通知权限：常驻通知需要
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true // 外观偏好只存页面 localStorage
            // file:// 页面要 fetch 127.0.0.1:8790，必须放开跨源，否则响应被 WebView 静默拦掉
            setAllowFileAccess(true)
            setAllowUniversalAccessFromFileURLs(true)
            setAllowFileAccessFromFileURLs(true)
            // file:// 页面访问 http://127.0.0.1 需要
        }
        // 明暗色由页面在首帧前确定，不让系统二次反色。
        if (Build.VERSION.SDK_INT >= 29) {
            web.isForceDarkAllowed = false
        }
        // WebView 不会像浏览器那样自动把 theme-color 映射到系统栏。
        // 只向本地页面交付外观端口，不暴露任何原生方法或业务操作。
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (url != "file:///android_asset/index.html" || view.url != url) return
                appearancePort?.close()
                val ports = view.createWebMessageChannel()
                appearancePort = ports[0]
                ports[0].setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                    override fun onMessage(port: WebMessagePort, message: WebMessage) {
                        when (message.data) {
                            "dark" -> tintBars(true)
                            "light" -> tintBars(false)
                        }
                    }
                })
                view.postWebMessage(WebMessage("rfreeze:appearance", arrayOf(ports[1])), Uri.EMPTY)
            }
        }
        // 没有它 JS 的 confirm/alert 会静默返回 false——冻结按钮点了没反应的根因
        web.webChromeClient = object : android.webkit.WebChromeClient() {
            override fun onJsAlert(v: WebView, url: String, msg: String, r: android.webkit.JsResult): Boolean {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setMessage(msg)
                    .setPositiveButton("好") { _, _ -> r.confirm() }
                    .setOnCancelListener { r.cancel() }
                    .show()
                return true
            }
            override fun onJsConfirm(v: WebView, url: String, msg: String, r: android.webkit.JsResult): Boolean {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setMessage(msg)
                    .setPositiveButton("确定") { _, _ -> r.confirm() }
                    .setNegativeButton("取消") { _, _ -> r.cancel() }
                    .setOnCancelListener { r.cancel() }
                    .show()
                return true
            }
        }
        web.loadUrl("file:///android_asset/index.html")
    }

    @Suppress("DEPRECATION")
    private fun tintBars(dark: Boolean) {
        window.statusBarColor = if (dark) Color.BLACK else Color.rgb(242, 242, 247)
        window.navigationBarColor = if (dark) Color.rgb(20, 20, 22) else Color.rgb(250, 250, 250)
        val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val flags = window.decorView.systemUiVisibility
        window.decorView.systemUiVisibility = if (dark) flags and mask.inv() else flags or mask
    }

    override fun onBackPressed() {
        // 单页应用无历史栈，直接回桌面
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        appearancePort?.close()
        web.destroy()
        super.onDestroy()
    }
}
