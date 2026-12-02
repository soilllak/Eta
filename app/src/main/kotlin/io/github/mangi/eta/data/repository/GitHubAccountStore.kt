package io.github.mangi.eta.data.repository

import android.content.Context

/** 已授权的 GitHub 账号（设备码登录后写入）。 */
internal data class GitHubAccount(
    val login: String,
    val token: String,
    val savedAt: Long,
)

/**
 * GitHub 账号凭据的本地存储。
 *
 * 用独立的 SharedPreferences 存，不走 SettingsDataStore（那里是要被整体导出/同步的用户设置，
 * 凭据不该混进去）。退出登录只需 [clear]。
 */
internal object GitHubAccountStore {

    private const val PREF_NAME = "eta_github_account"
    private const val KEY_LOGIN = "login"
    private const val KEY_TOKEN = "token"
    private const val KEY_SAVED_AT = "saved_at"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun current(context: Context): GitHubAccount? {
        val prefs = prefs(context)
        val login = prefs.getString(KEY_LOGIN, null)?.takeIf { it.isNotBlank() } ?: return null
        val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        return GitHubAccount(login = login, token = token, savedAt = prefs.getLong(KEY_SAVED_AT, 0L))
    }

    fun save(context: Context, login: String, token: String) {
        prefs(context).edit()
            .putString(KEY_LOGIN, login)
            .putString(KEY_TOKEN, token)
            .putLong(KEY_SAVED_AT, System.currentTimeMillis())
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }
}
