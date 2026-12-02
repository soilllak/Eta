package io.github.mangi.eta.agent.github

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.GitHubAccountStore
import io.github.mangi.eta.data.repository.McpServerRepository
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * GitHub 设备码登录的后台流程。
 *
 * 无界面版：广播触发 → 通知里显示 8 位设备码并可直接点开 github.com/login/device →
 * 授权完成后把凭据存进 [GitHubAccountStore]，并把 bearer 写进 GitHub MCP 服务配置。
 *
 * 触发方式：
 * `adb shell am broadcast -a io.github.mangi.eta.action.GITHUB_LOGIN -p io.github.mangi.eta`
 */
internal object GitHubLoginFlow {

    const val MCP_SERVER_URL = "https://api.githubcopilot.com/mcp/"

    private const val CHANNEL_ID = "eta_github_login"
    private const val NOTIFICATION_ID = 4711

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context) {
        val app = context.applicationContext
        scope.launch {
            runCatching { run(app) }.onFailure { error ->
                AndroidAgentLogger.warn("GitHub 登录失败: type=${error.javaClass.simpleName}")
                notify(
                    app,
                    title = "GitHub 登录失败",
                    text = error.message ?: "未知错误，可重试一次",
                    url = null,
                )
            }
        }
    }

    private suspend fun run(app: Context) {
        val code = GitHubDeviceFlow.request()
        notify(
            app,
            title = "继续在浏览器里完成 GitHub 登录",
            text = "打开 ${code.verificationUri} 输入设备码 ${code.userCode}（约 15 分钟内有效）",
            url = code.verificationUri,
        )
        val token = GitHubDeviceFlow.awaitToken(code)
        val login = GitHubDeviceFlow.fetchLogin(token)
        GitHubAccountStore.save(app, login, token)
        runCatching { configureMcpServer(token) }
            .onFailure { AndroidAgentLogger.warn("GitHub MCP 配置写入失败: type=${it.javaClass.simpleName}") }
        notify(app, title = "GitHub 已登录", text = "账号 @$login，MCP 服务已更新", url = null)
    }

    /** 已有 GitHub MCP 服务则更新其凭据，否则新建一条。 */
    private suspend fun configureMcpServer(token: String) {
        val existing = McpServerRepository.servers()
            .firstOrNull { it.url.trimEnd('/') == MCP_SERVER_URL.trimEnd('/') }
        val server = McpServerSetting(
            id = existing?.id ?: UUID.randomUUID().toString(),
            name = existing?.name ?: "GitHub",
            url = MCP_SERVER_URL,
            enabled = existing?.enabled ?: true,
            protocolMode = existing?.protocolMode ?: McpProtocolMode.AUTO,
            authorizationType = McpAuthorizationType.BEARER,
            tools = existing?.tools ?: emptyList(),
            enabledToolNames = existing?.enabledToolNames ?: emptySet(),
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            sortOrder = existing?.sortOrder ?: 0,
        )
        if (existing == null) {
            McpServerRepository.add(server, token)
        } else {
            McpServerRepository.update(server, token)
        }
    }

    private fun notify(context: Context, title: String, text: String, url: String?) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "GitHub 登录", NotificationManager.IMPORTANCE_DEFAULT),
            )
            val builder = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
            if (url != null) {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                builder.setContentIntent(
                    PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE),
                )
            }
            manager.notify(NOTIFICATION_ID, builder.build())
        }.onFailure { AndroidAgentLogger.warn("GitHub 登录通知失败: type=${it.javaClass.simpleName}") }
    }
}
