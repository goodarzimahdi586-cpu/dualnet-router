package com.dualnet.router.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

enum class RouteMode {
    WIFI_DIRECT,
    CELLULAR_PROXY,
    CELLULAR_DIRECT
}

class AppRuleStore(context: Context) {
    private val prefs = context.getSharedPreferences("dualnet_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun getRules(): Map<String, RouteMode> {
        val raw = prefs.getString(KEY_RULES, null) ?: return defaultRules()
        val type = object : TypeToken<Map<String, String>>() {}.type
        val map: Map<String, String> = runCatching { gson.fromJson<Map<String, String>>(raw, type) }
            .getOrNull() ?: return defaultRules()
        return map.mapValues { (_, v) ->
            runCatching { RouteMode.valueOf(v) }.getOrDefault(RouteMode.WIFI_DIRECT)
        }
    }

    fun setRule(packageName: String, mode: RouteMode) {
        val updated = getRules().toMutableMap()
        updated[packageName] = mode
        val serialized = updated.mapValues { it.value.name }
        prefs.edit().putString(KEY_RULES, gson.toJson(serialized)).apply()
    }

    fun getProxyUri(): String {
        return prefs.getString(KEY_PROXY_URI, "") ?: ""
    }

    fun setProxyUri(uri: String) {
        prefs.edit().putString(KEY_PROXY_URI, uri.trim()).apply()
    }

    fun getDefaultMode(): RouteMode {
        val raw = prefs.getString(KEY_DEFAULT_MODE, RouteMode.WIFI_DIRECT.name)
        return runCatching { RouteMode.valueOf(raw ?: "") }.getOrDefault(RouteMode.WIFI_DIRECT)
    }

    fun setDefaultMode(mode: RouteMode) {
        prefs.edit().putString(KEY_DEFAULT_MODE, mode.name).apply()
    }

    private fun defaultRules(): Map<String, RouteMode> = mapOf(
        "com.instagram.android" to RouteMode.CELLULAR_PROXY,
        "org.telegram.messenger" to RouteMode.CELLULAR_PROXY,
        "org.telegram.messenger.web" to RouteMode.CELLULAR_PROXY,
        "com.android.chrome" to RouteMode.CELLULAR_PROXY,
        "com.dv.adm" to RouteMode.WIFI_DIRECT,
        "com.android.vending" to RouteMode.WIFI_DIRECT
    )

    companion object {
        private const val KEY_RULES = "app_rules"
        private const val KEY_PROXY_URI = "proxy_uri"
        private const val KEY_DEFAULT_MODE = "default_mode"
    }
}
