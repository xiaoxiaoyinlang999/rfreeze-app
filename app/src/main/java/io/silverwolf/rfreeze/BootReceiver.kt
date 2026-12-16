package io.silverwolf.rfreeze

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机自启：BOOT_COMPLETED 是受保护广播，只能由系统发出 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            // Android 12+ 允许从 BOOT_COMPLETED 启动前台服务
            context.startForegroundService(Intent(context, FreezeService::class.java))
        }
    }
}
