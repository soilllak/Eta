package io.github.mangi.eta.agent.automation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.AutoBackupRunner
import kotlinx.coroutines.runBlocking

/**
 * 自动备份的外部触发口。
 *
 * 支持两个入口：
 * - `BOOT_COMPLETED`：开机后补一次（进程启动时也会判断，这里覆盖「开机后没打开应用」的情况）；
 * - `io.github.mangi.eta.action.BACKUP_NOW`：手动立即备份，可被 adb / 自动化工具调用：
 *   `am broadcast -a io.github.mangi.eta.action.BACKUP_NOW -p io.github.mangi.eta`
 *
 * 是否真正执行仍由 [AutoBackupRunner] 内部的间隔与幂等判断决定。
 */
class AutoBackupReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != ACTION_BACKUP_NOW) return
        val appContext = context.applicationContext
        // Receiver 生命周期很短，这里同步跑完；备份本身有互斥与 .part 保护，重复触发安全。
        runCatching {
            runBlocking { AutoBackupRunner.runIfDue(appContext) }
        }.onFailure { error ->
            AndroidAgentLogger.warn("自动备份触发失败: type=${error.javaClass.simpleName}")
        }
    }

    companion object {
        const val ACTION_BACKUP_NOW = "io.github.mangi.eta.action.BACKUP_NOW"
    }
}
