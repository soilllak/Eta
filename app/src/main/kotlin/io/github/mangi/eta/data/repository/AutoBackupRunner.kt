package io.github.mangi.eta.data.repository

import android.content.Context
import android.os.Environment
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 自动备份：进程启动时就地检查是否已超过备份间隔，到期则把应用私有数据
 * （数据库 / SharedPreferences / files）打包成一个 zip 放到「下载/Eta-Backups」。
 *
 * 设计取舍（相对 fork 3.4.4 的实现做了简化）：
 * - 不依赖 AlarmManager，进程启动时判断到期即可，避免常驻唤醒；
 * - 固定写到公共 Downloads 目录（应用已持有 MANAGE_EXTERNAL_STORAGE），不做 SAF 目录选择；
 * - 单文件超过 [MAX_ENTRY_BYTES] 的跳过，缓存类目录跳过，避免备份包失控。
 */
internal object AutoBackupRunner {

    /** 备份间隔：24 小时。 */
    private const val INTERVAL_MS = 24L * 60L * 60L * 1000L

    /** 保留最近几份备份。 */
    private const val KEEP_COUNT = 7

    private const val MAX_ENTRY_BYTES = 64L * 1024L * 1024L

    private const val PREF_NAME = "eta_auto_backup"
    private const val KEY_LAST_AT = "last_backup_at_ms"

    private const val BACKUP_DIR_NAME = "Eta-Backups"
    private const val FILE_PREFIX = "eta-backup-"

    /** 不参与备份的目录名（缓存类，体积大且无恢复价值）。 */
    private val SKIPPED_DIRS = setOf("cache", "code_cache", "tmp", "app_webview")

    private val mutex = Mutex()

    /** 到期则执行一次备份；重复调用安全（互斥 + 到期判断）。 */
    suspend fun runIfDue(context: Context) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runCatching { runIfDueLocked(context.applicationContext) }
                    .onFailure { error ->
                        AndroidAgentLogger.warn(
                            "自动备份失败: type=${error.javaClass.simpleName}",
                        )
                    }
            }
        }
    }

    private fun runIfDueLocked(context: Context) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_AT, 0L)
        if (last > 0L && now - last < INTERVAL_MS) return

        val dir = backupDir()
        if (!dir.isDirectory && !dir.mkdirs()) {
            AndroidAgentLogger.warn("自动备份目录创建失败: ${dir.name}")
            return
        }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(now))
        val target = File(dir, "$FILE_PREFIX$stamp.zip")
        // 先写临时文件再改名，避免半成品被当成可用备份。
        val temp = File(dir, "$FILE_PREFIX$stamp.zip.part")

        try {
            ZipOutputStream(FileOutputStream(temp)).use { zip ->
                val dataDir = context.dataDir
                var entries = 0
                listOf("databases", "shared_prefs", "files").forEach { name ->
                    val root = File(dataDir, name)
                    if (root.exists()) entries += appendTree(zip, root, name)
                }
                if (entries == 0) {
                    AndroidAgentLogger.warn("自动备份跳过：没有可备份的数据")
                    return
                }
            }
            if (!temp.renameTo(target)) {
                AndroidAgentLogger.warn("自动备份改名失败")
                return
            }
            prefs.edit().putLong(KEY_LAST_AT, now).apply()
            pruneOldBackups(dir)
            AndroidAgentLogger.info("自动备份完成: ${target.name} (${target.length() / 1024} KB)")
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 递归写入目录，返回写入的条目数。 */
    private fun appendTree(zip: ZipOutputStream, root: File, entryPrefix: String): Int {
        var count = 0
        val stack = ArrayDeque<Pair<File, String>>()
        stack.addLast(root to entryPrefix)
        while (stack.isNotEmpty()) {
            val (dir, prefix) = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    if (child.name in SKIPPED_DIRS) continue
                    stack.addLast(child to "$prefix/${child.name}")
                    continue
                }
                if (!child.isFile || child.length() > MAX_ENTRY_BYTES) continue
                runCatching {
                    zip.putNextEntry(ZipEntry("$prefix/${child.name}"))
                    child.inputStream().use { input -> input.copyTo(zip) }
                    zip.closeEntry()
                    count++
                }.onFailure { error ->
                    AndroidAgentLogger.warn(
                        "自动备份跳过文件: type=${error.javaClass.simpleName}",
                    )
                }
            }
        }
        return count
    }

    private fun pruneOldBackups(dir: File) {
        val backups = dir.listFiles { file ->
            file.isFile && file.name.startsWith(FILE_PREFIX) && file.name.endsWith(".zip")
        } ?: return
        backups.sortedByDescending { it.name }.drop(KEEP_COUNT).forEach { old ->
            runCatching { old.delete() }
        }
    }

    private fun backupDir(): File =
        File(Environment.getExternalStorageDirectory(), "Download/$BACKUP_DIR_NAME")
}
