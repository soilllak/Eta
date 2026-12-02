package io.github.mangi.eta.agent.github

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * GitHub 设备码登录的触发口。
 *
 * `adb shell am broadcast -a io.github.mangi.eta.action.GITHUB_LOGIN -p io.github.mangi.eta`
 * 也支持从自动化工具（MacroDroid / 快捷方式）发起。
 */
class GitHubLoginReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_LOGIN) return
        GitHubLoginFlow.start(context)
    }

    companion object {
        const val ACTION_LOGIN = "io.github.mangi.eta.action.GITHUB_LOGIN"
    }
}
