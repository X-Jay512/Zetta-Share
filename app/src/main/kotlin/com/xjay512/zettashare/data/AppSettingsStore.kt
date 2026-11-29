package com.xjay512.zettashare.data

import android.content.Context
import android.os.Build
import com.xjay512.zettashare.ui.ThemeMode
import dev.offlineshare.protocol.ProtocolConstants
import dev.offlineshare.transport.TransportPreference

/**
 * Persistent SharedPreferences store so user preferences (nickname, theme, QR URL mode,
 * transport override, and Home mode toggle) survive process death and device reboots cleanly.
 */
class AppSettingsStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadNickname(): String {
        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() }?.take(ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES)
            ?: "Android"
        val saved = prefs.getString(KEY_NICKNAME, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved.take(ProtocolConstants.MAX_BOOTSTRAP_NICKNAME_BYTES) else defaultName
    }

    fun saveNickname(name: String) {
        prefs.edit().putString(KEY_NICKNAME, name).apply()
    }

    fun loadTransportPreference(): TransportPreference {
        val raw = prefs.getString(KEY_TRANSPORT_PREF, null) ?: return TransportPreference.AUTO
        return runCatching { TransportPreference.valueOf(raw) }.getOrDefault(TransportPreference.AUTO)
    }

    fun saveTransportPreference(pref: TransportPreference) {
        prefs.edit().putString(KEY_TRANSPORT_PREF, pref.name).apply()
    }

    fun loadUseAppLinkFormat(): Boolean =
        prefs.getBoolean(KEY_USE_APP_LINK, true)

    fun saveUseAppLinkFormat(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_USE_APP_LINK, enabled).apply()
    }

    fun loadThemeMode(): ThemeMode {
        val raw = prefs.getString(KEY_THEME_MODE, null) ?: return ThemeMode.SYSTEM
        return runCatching { ThemeMode.valueOf(raw) }.getOrDefault(ThemeMode.SYSTEM)
    }

    fun saveThemeMode(mode: ThemeMode) {
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun loadHomeGroupMode(): Boolean =
        prefs.getBoolean(KEY_HOME_GROUP_MODE, false)

    fun saveHomeGroupMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HOME_GROUP_MODE, enabled).apply()
    }

    private companion object {
        const val PREFS_NAME = "zetta_share_settings"
        const val KEY_NICKNAME = "device_nickname"
        const val KEY_TRANSPORT_PREF = "transport_preference"
        const val KEY_USE_APP_LINK = "use_app_link_format"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_HOME_GROUP_MODE = "home_group_mode"
    }
}
