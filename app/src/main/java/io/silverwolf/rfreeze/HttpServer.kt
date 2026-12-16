package io.silverwolf.rfreeze

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 极简 HTTP server：手写解析，零三方依赖。
 * 只监听 127.0.0.1:8790（回环，外部不可达）。
 * 路由和字段见仓库根目录 API.md。
 */
class HttpServer(private val ctx: Context) {

    private val pool = Executors.newCachedThreadPool()
    private val logFile = File(ctx.filesDir, "rfreeze.log")
    private val audit = ctx.getSharedPreferences("freeze_audit", Context.MODE_PRIVATE)

    // /api/list 的 5 秒缓存，防止页面刷新打爆 su
    private var cacheAt: Long = 0
    private var cacheBody: String = ""

    /** 常驻服务入口 */
    fun serveForever() {
        ServerSocket(8790, 64, InetAddress.getByName("127.0.0.1")).use { ss ->
            while (true) {
                val sock = ss.accept()
                pool.execute { runCatching { handle(sock) }.onFailure { runCatching { sock.close() } } }
            }
        }
    }

    private fun handle(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 15000
            // Content-Length 按字节计数。先一对一读取字节，再把完整请求体解为 UTF-8。
            val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val reqLine = reader.readLine() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')

            // 读 headers，取 Content-Length 与来源标记
            var contentLen = 0
            var fromGui = false
            while (true) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                val low = h.lowercase()
                if (low.startsWith("content-length:")) contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                if (low.startsWith("x-from:") && h.substringAfter(':').trim() == "gui") fromGui = true
            }
            val body = if (contentLen > 0) {
                val buf = CharArray(contentLen)
                var read = 0
                while (read < contentLen) {
                    val n = reader.read(buf, read, contentLen - read)
                    if (n < 0) break
                    read += n
                }
                String(buf, 0, read).toByteArray(Charsets.ISO_8859_1).toString(Charsets.UTF_8)
            } else ""
            val query = if ('?' in parts[1]) parts[1].substringAfter('?') else ""

            val (status, contentType, payload) = route(method, path, query, body, fromGui)
            val bytes: ByteArray = when (payload) {
                is ByteArray -> payload
                else -> (payload as String).toByteArray(Charsets.UTF_8)
            }
            val head = buildString {
                append("HTTP/1.1 $status\r\n")
                append("Content-Type: $contentType\r\n")
                append("Cache-Control: no-store\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Access-Control-Allow-Headers: X-From, Content-Type\r\n")
                append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = s.getOutputStream()
            out.write(head.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    /** 路由分发；payload 为 String(JSON/HTML) 或 ByteArray(图标二进制) */
    private fun route(method: String, path: String, query: String, body: String, fromGui: Boolean): Triple<Int, String, Any> {
        val who = if (fromGui) "gui" else "api"
        return try {
            when {
                method == "OPTIONS" -> Triple(204, "text/plain", "")
                method == "GET" && path == "/" ->
                    Triple(200, "text/html; charset=utf-8", readAsset("index.html"))
                method == "GET" && path == "/api/list" ->
                    Triple(200, "application/json; charset=utf-8", apiList())
                method == "POST" && path == "/api/freeze" ->
                    Triple(200, "application/json; charset=utf-8", apiToggle(body, who, "freeze"))
                method == "POST" && path == "/api/unfreeze" ->
                    Triple(200, "application/json; charset=utf-8", apiToggle(body, who, "unfreeze"))
                method == "POST" && path == "/api/batch" ->
                    Triple(200, "application/json; charset=utf-8", apiBatch(body, who))
                method == "GET" && path == "/api/mem" ->
                    Triple(200, "application/json; charset=utf-8", apiMem())
                method == "POST" && path == "/api/kill" ->
                    Triple(200, "application/json; charset=utf-8", apiKill(body, who))
                method == "GET" && path == "/api/log" ->
                    Triple(200, "application/json; charset=utf-8", apiLog())
                method == "GET" && path == "/api/diag" ->
                    Triple(200, "application/json; charset=utf-8", Pm.diag())
                // 保留旧路由，不再读写开关；外观只存 WebView 本地。
                method == "GET" && path == "/api/settings" ->
                    Triple(200, "application/json; charset=utf-8", """{"freezeMode":"hide"}""")
                method == "POST" && path == "/api/settings" -> {
                    val reply = if (runCatching { JSONObject(body) }.isSuccess) {
                        """{"ok":true,"freezeMode":"hide"}"""
                    } else """{"error":"bad json"}"""
                    Triple(200, "application/json; charset=utf-8", reply)
                }
                method == "GET" && path == "/api/icon" -> apiIcon(query)
                else ->
                    Triple(404, "application/json; charset=utf-8", "{\"error\":\"not found\"}")
            }
        } catch (e: Exception) {
            Triple(500, "application/json; charset=utf-8", JSONObject().put("error", e.message ?: "unknown").toString())
        }
    }

    /** 快照和单包写操作互斥，防止写入前启动的慢查询把旧状态放回缓存。 */
    @Synchronized
    private fun apiList(): String {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - cacheAt < 5000 && cacheBody.isNotEmpty()) return cacheBody

        val shellPkgs = Pm.listThirdParty().toSet()
        val apiPkgs = runCatching {
            ctx.packageManager.getInstalledPackages(0).asSequence()
                .filter { it.applicationInfo != null }
                .filter {
                    val f = it.applicationInfo.flags
                    (f and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 &&
                        (f and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                }
                .map { it.packageName }
                .toList()
        }.getOrDefault(emptyList())
        // hidden 判定：dumpsys 是唯一全量源（Android 16 上 shell list 和 API 都过滤 hidden 包）
        val hiddenSet = Pm.hiddenPackages()
        // 必须并入 hiddenSet，否则被隐藏的包根本没有恢复入口。
        val all = (shellPkgs + apiPkgs + hiddenSet)
            .filter { it != "io.silverwolf.rfreeze" && Pm.PKG_RE.matches(it) }
        val records = audit.all
        // 手动 unhide 的包不能再沿用上一次的来源。仅在 shell 确认重新可见时清理。
        val stale = records.keys.intersect(shellPkgs) - hiddenSet
        if (stale.isNotEmpty()) {
            val editor = audit.edit()
            for (pkg in stale) editor.remove(pkg)
            editor.apply()
        }

        val pm = ctx.packageManager
        val arr = JSONArray()
        for (pkg in all) {
            val hidden = pkg in hiddenSet
            val record = if (hidden) (records[pkg] as? String)?.let {
                runCatching { JSONObject(it) }.getOrNull()
            } else null
            val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            // hidden 包对 PackageManager 不可见（NameNotFound），显示名退回审计记录里冻结时缓存的名字。
            val name = ai?.let { pm.getApplicationLabel(it).toString() }
                ?: record?.optString("name", "")?.takeIf { it.isNotEmpty() }
                ?: pkg
            // 隐藏后的 NameNotFound 不代表曾由本服务冻结。保留旧版仅暂停包的解冻入口。
            val frozen = if (hidden) record != null else
                runCatching { pm.isPackageSuspended(pkg) }.getOrDefault(false) || ai?.enabled == false
            arr.put(JSONObject().put("pkg", pkg).put("name", name)
                .put("frozen", frozen).put("hidden", hidden)
                .put("frozenAt", record?.opt("frozenAt") ?: JSONObject.NULL)
                .put("frozenBy", record?.opt("frozenBy") ?: JSONObject.NULL))
        }
        cacheBody = JSONObject().put("apps", arr).toString()
        cacheAt = android.os.SystemClock.elapsedRealtime()
        return cacheBody
    }

    /** 单发和批量共用白名单、执行、审计、日志和缓存失效；每次只锁一项。 */
    @Synchronized
    private fun toggle(pkg: String, op: String, who: String): JSONObject {
        fun failed(error: String, reason: String = "failed"): JSONObject {
            appendLog(who, pkg, op, reason)
            return JSONObject().put("ok", false).put("error", error)
        }
        if (op != "freeze" && op != "unfreeze") return failed("unsupported op", "rejected:unsupported op")
        if (!Pm.PKG_RE.matches(pkg)) return failed("illegal pkg", "rejected:illegal pkg")
        val freeze = op == "freeze"
        cacheBody = ""
        try {
            // 显示名和图标必须在 pm hide 之前抓取：hide 生效后普通查询一律 NameNotFound。
            val pm0 = ctx.packageManager
            val namePre = if (freeze) runCatching {
                pm0.getApplicationLabel(pm0.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull() else null
            val iconPre = if (freeze) runCatching {
                val dr = pm0.getApplicationIcon(pkg)
                val size = 96
                val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                val cv = android.graphics.Canvas(bmp)
                dr.setBounds(0, 0, size, size)
                dr.draw(cv)
                val bos = java.io.ByteArrayOutputStream()
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
                bmp.recycle()
                val bytes = bos.toByteArray()
                bos.close()
                bytes
            }.getOrNull() else null

            val ok = if (freeze) Pm.freeze(pkg) else Pm.unfreeze(pkg) && Pm.verifyState(pkg, hidden = false)
            if (!ok) return failed(if (freeze) "pm hide failed" else "pm command failed")

            val editor = audit.edit()
            if (freeze) {
                val record = JSONObject().put("frozenAt", System.currentTimeMillis()).put("frozenBy", who)
                namePre?.let { record.put("name", it) }
                iconPre?.let { bytes ->
                    runCatching {
                        val dir = java.io.File(ctx.filesDir, "icon_cache").apply { mkdirs() }
                        java.io.File(dir, pkg).writeBytes(bytes)
                    }
                }
                editor.putString(pkg, record.toString())
            } else {
                editor.remove(pkg)
                runCatching {
                    java.io.File(java.io.File(ctx.filesDir, "icon_cache"), pkg).delete()
                }
            }
            if (!editor.commit()) return failed("pm succeeded but audit save failed")
        } catch (e: Exception) {
            // 一项异常不能抹掉已经完成的结果，或阻断后续包的恢复。
            return failed("operation failed: ${e.javaClass.simpleName}")
        }
        appendLog(who, pkg, op, "ok")
        return JSONObject().put("ok", true)
    }

    private fun apiToggle(body: String, who: String, op: String): String {
        val pkg = runCatching { JSONObject(body).opt("pkg") as? String }.getOrNull().orEmpty()
        return toggle(pkg, op, who).toString()
    }

    private fun apiBatch(body: String, who: String): String {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return """{"error":"bad json"}"""
        val ops = obj.optJSONArray("ops") ?: return """{"error":"missing ops array"}"""
        if (ops.length() > 50) return """{"error":"too many ops (max 50)"}"""
        val results = JSONArray()
        var done = 0
        for (i in 0 until ops.length()) {
            val item = ops.optJSONObject(i)
            val pkg = item?.opt("pkg") as? String ?: ""
            val op = item?.opt("op") as? String ?: ""
            val result = toggle(pkg, op, who)
            if (result.getBoolean("ok")) done++
            results.put(result.put("pkg", pkg).put("op", op))
        }
        val summary = JSONObject().put("done", done).put("failed", ops.length() - done)
        return JSONObject().put("results", results).put("summary", summary).toString()
    }

    /** 内存视图：dumpsys meminfo 摘要段解析，全部进程按 RSS 降序；5 秒缓存 */
    @Volatile private var memCacheAt: Long = 0
    @Volatile private var memCacheBody: String = ""

    private fun apiMem(): String {
        val now = System.currentTimeMillis()
        memCacheBody.let { if (now - memCacheAt < 5000 && it.isNotEmpty()) return it }

        val (_, out) = Pm.su("dumpsys meminfo")
        val re = Regex("""^\s*([\d,]+)K:\s+(.+?)\s+\(pid (\d+)( / activities)?\)\s*$""")
        // 进程名映射包名（去掉 :子进程 后缀），供前端拉图标；native 进程映射不到保持 null。
        data class Proc(val name: String, val rss: Long, val pid: Long, val fg: Boolean, val pkg: String?)
        fun pkgOf(name: String): String? {
            val base = name.substringBefore(':')
            return if (Pm.PKG_RE.matches(base) && base.contains('.')) base else null
        }
        val procs = mutableListOf<Proc>()
        var inSec = false
        for (raw in out.lineSequence()) {
            val t = raw.trim()
            if (t == "Total RSS by process:") { inSec = true; continue }
            if (!inSec) continue
            val m = re.find(raw)
            if (m == null) { if (t.isEmpty()) continue; if (procs.isNotEmpty()) break; continue }
            val pname = m.groupValues[2]
            procs.add(Proc(pname, m.groupValues[1].replace(",", "").toLong(),
                m.groupValues[3].toLong(), m.groupValues[4].isNotEmpty(), pkgOf(pname)))
        }
        // 系统内存概览：/proc/meminfo 免 root 可读，单位 KB。
        val mi = runCatching {
            val map = java.io.File("/proc/meminfo").readText().lineSequence()
                .mapNotNull { l ->
                    val i = l.indexOf(':')
                    if (i <= 0) return@mapNotNull null
                    l.substring(0, i) to l.substring(i + 1).trim().split(' ')[0].toLongOrNull()
                }.toMap()
            map["MemTotal"] to map["MemAvailable"]
        }.getOrNull()
        val mem = mi?.let { (total, avail) ->
            if (total == null || avail == null || total <= 0 || avail < 0) null
            else JSONObject().put("total", total).put("avail", avail).put("used", total - avail)
        } ?: JSONObject.NULL
        val arr = JSONArray()
        for (p in procs) arr.put(JSONObject()
            .put("name", p.name).put("rss", p.rss).put("pid", p.pid).put("fg", p.fg)
            .put("pkg", p.pkg ?: JSONObject.NULL))
        val body = JSONObject().put("procs", arr).put("mem", mem).toString()
        memCacheAt = System.currentTimeMillis()
        memCacheBody = body
        return body
    }

    /** 应用图标：PackageManager 本地抠图 → 96px PNG → 内存缓存；零联网零生成 */
    private val iconCache = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    private fun apiIcon(query: String): Triple<Int, String, Any> {
        val pkg = query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0] == "pkg" }?.get(1) ?: ""
        if (!Pm.PKG_RE.matches(pkg)) return Triple(404, "image/png", ByteArray(0))
        iconCache[pkg]?.let { return Triple(200, "image/png", it) }
        // hidden 包 getApplicationIcon 会 NameNotFound，先读冻结时缓存的图标文件。
        runCatching {
            val f = java.io.File(java.io.File(ctx.filesDir, "icon_cache"), pkg)
            if (f.exists()) {
                val bytes = f.readBytes()
                if (bytes.isNotEmpty()) {
                    iconCache[pkg] = bytes
                    return Triple(200, "image/png", bytes)
                }
            }
        }
        return runCatching {
            val pm = ctx.packageManager
            val dr = pm.getApplicationIcon(pkg)
            val size = 96
            val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val cv = android.graphics.Canvas(bmp)
            dr.setBounds(0, 0, size, size)
            dr.draw(cv)
            val bos = java.io.ByteArrayOutputStream()
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
            bmp.recycle()
            bos.toByteArray()
        }.fold(
            onSuccess = { bytes ->
                if (bytes.isEmpty()) Triple(404, "image/png", bytes)
                else { iconCache[pkg] = bytes; Triple(200, "image/png", bytes) }
            },
            onFailure = { Triple(404, "image/png", ByteArray(0)) }
        )
    }

    /** 杀进程：force-stop。非法包名拒，黑名单拒，都落日志 */
    private fun apiKill(body: String, who: String): String {
        val pkg = runCatching { JSONObject(body).optString("pkg") }.getOrDefault("")
        if (!Pm.PKG_RE.matches(pkg)) {
            appendLog(who, pkg, "kill", "rejected:illegal pkg")
            return "{\"error\":\"illegal pkg\"}"
        }
        val denied = pkg in Pm.KILL_DENY
        val ok = if (denied) false else Pm.kill(pkg)
        appendLog(who, pkg, "kill", when {
            denied -> "rejected:blacklist"
            ok -> "ok"
            else -> "failed"
        })
        return if (ok) "{\"ok\":true}" else "{\"error\":\"kill failed or denied\"}"
    }

    /** 最近 50 条操作日志 */
    private fun apiLog(): String {
        val lines = if (logFile.exists()) logFile.readLines().takeLast(50) else emptyList()
        val arr = JSONArray()
        for (l in lines) runCatching { arr.put(JSONObject(l)) }
        return JSONObject().put("log", arr).toString()
    }

    /** JSONL 追加：时间/who/pkg/动作/结果 */
    private fun appendLog(who: String, pkg: String, action: String, result: String) {
        runCatching {
            val line = JSONObject()
                .put("time", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
                .put("who", who)
                .put("pkg", pkg)
                .put("action", action)
                .put("result", result)
            logFile.appendText(line.toString() + "\n")
        }
    }

    private fun readAsset(name: String): String =
        ctx.assets.open(name).bufferedReader().use { it.readText() }
}
