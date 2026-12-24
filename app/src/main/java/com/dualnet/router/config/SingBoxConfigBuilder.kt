package com.dualnet.router.config

import com.dualnet.router.data.RouteMode
import com.google.gson.GsonBuilder

object SingBoxConfigBuilder {
    private val gson = GsonBuilder().setPrettyPrinting().create()

    fun buildConfig(
        proxyUri: String,
        appRules: Map<String, RouteMode>,
        defaultMode: RouteMode,
        wifiSocksPort: Int = 10808
    ): String {
        val proxyOutbound = ProxyUriParser.parseToOutbound(proxyUri)
        val hasProxy = proxyOutbound != null

        val wifiApps = appRules.filterValues { it == RouteMode.WIFI_DIRECT }.keys.toList()
        val cellularDirectApps = appRules.filterValues { it == RouteMode.CELLULAR_DIRECT }.keys.toList()
        val cellularProxyApps = appRules.filterValues { it == RouteMode.CELLULAR_PROXY }.keys.toList()

        val outbounds = mutableListOf<Map<String, Any>>(
            mapOf(
                "type" to "direct",
                "tag" to "cellular-direct"
            ),
            mapOf(
                "type" to "socks",
                "tag" to "wifi-direct",
                "server" to "127.0.0.1",
                "server_port" to wifiSocksPort,
                "version" to "5"
            ),
            mapOf(
                "type" to "block",
                "tag" to "block"
            )
        )

        if (hasProxy) {
            outbounds.add(0, proxyOutbound!!)
        }

        val proxyTag = if (hasProxy) "proxy" else "cellular-direct"

        val routeRules = mutableListOf<Map<String, Any>>(
            mapOf("protocol" to "dns", "action" to "hijack-dns")
        )

        if (wifiApps.isNotEmpty()) {
            routeRules.add(
                mapOf(
                    "package_name" to wifiApps,
                    "outbound" to "wifi-direct"
                )
            )
        }
        if (cellularDirectApps.isNotEmpty()) {
            routeRules.add(
                mapOf(
                    "package_name" to cellularDirectApps,
                    "outbound" to "cellular-direct"
                )
            )
        }
        if (cellularProxyApps.isNotEmpty()) {
            routeRules.add(
                mapOf(
                    "package_name" to cellularProxyApps,
                    "outbound" to proxyTag
                )
            )
        }

        val finalOutbound = when (defaultMode) {
            RouteMode.WIFI_DIRECT -> "wifi-direct"
            RouteMode.CELLULAR_DIRECT -> "cellular-direct"
            RouteMode.CELLULAR_PROXY -> proxyTag
        }

        // DNS: route DNS for proxy apps through proxy (DoH) to prevent DNS poisoning;
        // route DNS for Wi-Fi / Cellular direct apps directly.
        val dnsServers = mutableListOf<Map<String, Any>>(
            mapOf(
                "tag" to "dns-proxy",
                "address" to "https://1.1.1.1/dns-query",
                "detour" to proxyTag
            ),
            mapOf(
                "tag" to "dns-wifi",
                "address" to "8.8.8.8",
                "detour" to "wifi-direct"
            ),
            mapOf(
                "tag" to "dns-cellular",
                "address" to "1.1.1.1",
                "detour" to "cellular-direct"
            )
        )

        val dnsRules = mutableListOf<Map<String, Any>>()
        if (wifiApps.isNotEmpty()) {
            dnsRules.add(mapOf("package_name" to wifiApps, "server" to "dns-wifi"))
        }
        if (cellularDirectApps.isNotEmpty()) {
            dnsRules.add(mapOf("package_name" to cellularDirectApps, "server" to "dns-cellular"))
        }
        if (cellularProxyApps.isNotEmpty()) {
            dnsRules.add(mapOf("package_name" to cellularProxyApps, "server" to "dns-proxy"))
        }

        val dnsFinal = when (defaultMode) {
            RouteMode.WIFI_DIRECT -> "dns-wifi"
            RouteMode.CELLULAR_DIRECT -> "dns-cellular"
            RouteMode.CELLULAR_PROXY -> "dns-proxy"
        }

        val config = mapOf(
            "log" to mapOf(
                "level" to "info",
                "timestamp" to true
            ),
            "dns" to mapOf(
                "servers" to dnsServers,
                "rules" to dnsRules,
                "final" to dnsFinal,
                "independent_cache" to true
            ),
            "inbounds" to listOf(
                mapOf(
                    "type" to "tun",
                    "tag" to "tun-in",
                    "interface_name" to "tun0",
                    "address" to listOf("172.19.0.1/30"),
                    "mtu" to 1400,
                    "auto_route" to true,
                    "strict_route" to true,
                    "stack" to "system",
                    "sniff" to true
                )
            ),
            "outbounds" to outbounds,
            "route" to mapOf(
                "rules" to routeRules,
                "final" to finalOutbound,
                "auto_detect_interface" to true
            )
        )

        return gson.toJson(config)
    }
}
