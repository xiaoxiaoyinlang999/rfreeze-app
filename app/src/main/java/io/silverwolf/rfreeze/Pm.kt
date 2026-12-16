package io.silverwolf.rfreeze

/**
 * pm 命令封装（root 路径）。
 * 设备为 KernelSU root，su 对本 app 已授权，直接 Runtime.exec("su -c ...")。
 *
 * 安全红线：所有包名在拼进 shell 前必须过 PKG_RE 白名单正则，
 * 杜绝 su -c 命令注入——无条件保留，不许删。
 *
 * 注意：应用名/冻结状态的读取不走 shell（pm dump 每包 1-3 秒，109 包串行约 90 秒），
 * 统一走 PackageManager API（见 HttpServer.apiList），隐藏状态用一份全局 dumpsys 补全。
 */
object Pm {

    /** 包名白名单：字母/数字/下划线/点，禁止 shell 元字符 */
    val PKG_RE = Regex("^[A-Za-z0-9_.]+$")

    /** 执行 su -c 命令，返回 (退出码, 合并输出)。绝对路径 + 12s 超时 + 异常透传
     *  读流必须在 waitFor 之前并行进行：大输出（如 dumpsys meminfo 数百 KB）
     *  超过 pipe 缓冲区时，先等后读会让子进程写阻塞到超时。 */
    fun su(cmd: String): Pair<Int, String> {
        return try {
            val p: java.lang.Process = ProcessBuilder("/system/bin/su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            val reader: java.io.BufferedReader = p.inputStream.bufferedReader()
            // 批量操作也只在命令执行期间占用读线程，不为每次 su 留下一个线程池。
            val fut = java.util.concurrent.FutureTask<String> { reader.use { it.readText() } }
            Thread(fut, "rfreeze-su-reader").start()
            val finished: Boolean = p.waitFor(12, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                Pair(124, "(timeout)")
            } else {
                val out: String = fut.get(3, java.util.concurrent.TimeUnit.SECONDS)
                Pair(p.exitValue(), out)
            }
        } catch (e: Exception) {
            Pair(-1, "EXC:${e.javaClass.simpleName}:${e.message ?: ""}")
        }
    }

    /** 诊断：su 与 pm 在本 app 域下的真实状态 */
    fun diag(): String {
        val (c1, o1) = su("id")
        val (c2, o2) = su("pm list packages -3")
        val t0 = android.os.SystemClock.elapsedRealtime()
        val (c3, o3) = su("dumpsys package packages")
        val dumpMs = android.os.SystemClock.elapsedRealtime() - t0
        return org.json.JSONObject()
            .put("su_id_code", c1)
            .put("su_id_out", o1.take(200))
            .put("su_pm_code", c2)
            .put("su_pm_lines", o2.lineSequence().count())
            .put("su_pm_head", o2.take(200))
            .put("su_dump_code", c3)
            .put("su_dump_ms", dumpMs)
            .put("su_dump_bytes", o3.length)
            .put("su_dump_head", o3.take(120))
            .put("su_dump_hidden_hits", Regex("hidden=true").findAll(o3).count())
            .put("su_dump_pkg_sample", Regex("Package \\[([A-Za-z0-9_.]+)\\]").find(o3)?.groupValues?.get(1) ?: "(none)")
            .put("hp_size", Pm.hiddenPackages().size)
            .put("hp_sample", Pm.hiddenPackages().take(3).joinToString(","))
            .toString()
    }

    private fun requireValid(pkg: String) {
        check(PKG_RE.matches(pkg)) { "illegal pkg name: $pkg" }
    }

    /** 第三方包列表（pm list packages -3）。su 被拒时返回空列表（服务端会判空报错，不再静默成功）
     *  注意：hidden（图标隐藏）的包会被 pm list 默认过滤——不在本列表里 */
    fun listThirdParty(): List<String> {
        val (code, out) = su("pm list packages -3")
        if (code != 0) return emptyList()
        return out.lineSequence()
            .map { it.trim().removePrefix("package:") }
            .filter { it.isNotEmpty() && PKG_RE.matches(it) }
            .toList()
    }

    // pm hide/unhide 默认作用于用户 0。工作资料的 hidden 标记不能覆盖主用户的状态。
    // 全局列表和写后核验用同一份解析逻辑，忽略已卸载、仅保留数据的包。
    private fun ownerStates(dump: String): Sequence<Pair<String, String>> = sequence {
        var pkg = ""
        for (raw in dump.lineSequence()) {
            val line = raw.trimStart()
            if (line.startsWith("Package [")) {
                pkg = line.substringAfter('[').substringBefore(']')
            } else if (line.startsWith("User 0:") && pkg.isNotEmpty()) {
                if ("installed=true" in line && PKG_RE.matches(pkg)) yield(pkg to line)
                pkg = ""
            }
        }
    }

    /** Android 16 上 pm list 和 PackageManager 都过滤隐藏包，需一次全局 dump 补全。 */
    fun hiddenPackages(): Set<String> {
        val (code, out) = su("dumpsys package packages")
        if (code != 0) return emptySet()
        return ownerStates(out).filter { (_, line) -> "hidden=true" in line }.map { it.first }.toSet()
    }

    /** Android 16 对不存在的包也可能返回 0 和 new hidden state: true。
     *  只在写后核对目标。解除旧版暂停时，仅 unhide 返回 0 不能证明已恢复。 */
    fun verifyState(pkg: String, hidden: Boolean): Boolean {
        requireValid(pkg)
        val (code, out) = su("dumpsys package $pkg")
        if (code != 0) return false
        val state = ownerStates(out).firstOrNull { it.first == pkg }?.second ?: return false
        return if (hidden) "hidden=true" in state
               else "hidden=false" in state && "suspended=false" in state
    }

    /** 只允许隐藏，写入与实际状态均成功才记录冻结。 */
    fun freeze(pkg: String): Boolean {
        requireValid(pkg)
        val (code, _) = su("pm hide $pkg")
        return code == 0 && verifyState(pkg, hidden = true)
    }

    /** 解冻：unhide + unsuspend 双发幂等——无论存量是 hide 还是 suspend 都能解开 */
    fun unfreeze(pkg: String): Boolean {
        requireValid(pkg)
        val (c1, _) = su("pm unhide $pkg")
        val (c2, _) = su("pm unsuspend $pkg")
        return c1 == 0 || c2 == 0
    }

    /** 杀进程黑名单：动了会崩溃重启或破坏系统完整性的，无条件拒绝 */
    val KILL_DENY = setOf(
        "init", "kthreadd", "zygote", "zygote64", "usap", "usap64",
        "system_server", "system", "root", "surfaceflinger",
        "servicemanager", "vold", "lmkd", "keystore", "keystore2",
        "com.android.systemui", "com.miui.home"
    )

    /** 杀进程：am force-stop（只对包名有效；native 进程会失败返回，无害） */
    fun kill(pkg: String): Boolean {
        requireValid(pkg)
        check(pkg !in KILL_DENY) { "denied by kill blacklist: $pkg" }
        val (code, _) = su("am force-stop $pkg")
        return code == 0
    }
}
