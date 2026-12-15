package com.mustard.app.plugin

import android.content.Context

/**
 * 测试版插件开关（独立于应用更新设置）。
 *
 * 存在单独的 SharedPreferences `plugin_settings`，键 `accept_dev_plugins`，默认关闭：
 * 关闭时来源库/更新跳过 `-devN`，从文件安装测试版前需要用户确认。
 */
object PluginDevSettings {

    private const val PREFS_NAME = "plugin_settings"
    private const val KEY_ACCEPT_DEV_PLUGINS = "accept_dev_plugins"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isAcceptingDev(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ACCEPT_DEV_PLUGINS, false)

    fun setAcceptingDev(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ACCEPT_DEV_PLUGINS, enabled).apply()
    }
}
