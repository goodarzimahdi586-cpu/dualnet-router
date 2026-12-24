package com.dualnet.router.config

import android.net.Uri
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonObject

/**
 * Parses VLESS, VMess, Trojan, and SOCKS5 share URIs into sing-box outbound JSON objects.
 */
object ProxyUriParser {
    private val gson = Gson()

    fun parseToOutbound(rawUri: String): Map<String, Any>? {
        val uri = rawUri.trim()
        if (uri.isEmpty()) return null
        return when {
            uri.startsWith("vless://", ignoreCase = true) -> parseVless(uri)
            uri.startsWith("vmess://", ignoreCase = true) -> parseVmess(uri)
            uri.startsWith("trojan://", ignoreCase = true) -> parseTrojan(uri)
            uri.startsWith("socks://", ignoreCase = true) || uri.startsWith("socks5://", ignoreCase = true) -> parseSocks(uri)
            else -> null
        }
    }

    private fun parseVless(raw: String): Map<String, Any>? {
        val parsed = Uri.parse(raw)
        val uuid = parsed.userInfo ?: return null
        val host = parsed.host ?: return null
        val port = if (parsed.port > 0) parsed.port else 443

        val outbound = mutableMapOf<String, Any>(
            "type" to "vless",
            "tag" to "proxy",
            "server" to host,
            "server_port" to port,
            "uuid" to uuid
        )

        val flow = parsed.getQueryParameter("flow")
        if (!flow.isNullOrBlank()) {
            outbound["flow"] = flow
        }

        val security = parsed.getQueryParameter("security") ?: "none"
        if (security == "tls" || security == "reality") {
            val tls = mutableMapOf<String, Any>("enabled" to true)
            val sni = parsed.getQueryParameter("sni") ?: parsed.getQueryParameter("host") ?: host
            tls["server_name"] = sni

            val fp = parsed.getQueryParameter("fp")
            if (!fp.isNullOrBlank()) {
                tls["utls"] = mapOf("enabled" to true, "fingerprint" to fp)
            }

            if (security == "reality") {
                val pbk = parsed.getQueryParameter("pbk") ?: ""
                val sid = parsed.getQueryParameter("sid") ?: ""
                tls["reality"] = mapOf(
                    "enabled" to true,
                    "public_key" to pbk,
                    "short_id" to sid
                )
            }
            outbound["tls"] = tls
        }

        buildTransport(parsed)?.let { outbound["transport"] = it }
        return outbound
    }

    private fun parseVmess(raw: String): Map<String, Any>? {
        val b64 = raw.removePrefix("vmess://").substringBefore("#").trim()
        val decoded = runCatching {
            String(Base64.decode(b64, Base64.DEFAULT or Base64.URL_SAFE or Base64.NO_WRAP))
        }.getOrNull() ?: return null

        val obj = runCatching { gson.fromJson(decoded, JsonObject::class.java) }.getOrNull() ?: return null
        val host = obj.get("add")?.asString ?: return null
        val port = obj.get("port")?.asString?.toIntOrNull() ?: obj.get("port")?.asInt ?: 443
        val uuid = obj.get("id")?.asString ?: return null
        val alterId = obj.get("aid")?.asString?.toIntOrNull() ?: obj.get("aid")?.asInt ?: 0

        val outbound = mutableMapOf<String, Any>(
            "type" to "vmess",
            "tag" to "proxy",
            "server" to host,
            "server_port" to port,
            "uuid" to uuid,
            "alter_id" to alterId,
            "security" to (obj.get("scy")?.asString ?: "auto")
        )

        val tlsVal = obj.get("tls")?.asString ?: ""
        if (tlsVal == "tls") {
            val sni = obj.get("sni")?.asString?.takeIf { it.isNotBlank() }
                ?: obj.get("host")?.asString?.takeIf { it.isNotBlank() }
                ?: host
            val tls = mutableMapOf<String, Any>(
                "enabled" to true,
                "server_name" to sni
            )
            val fp = obj.get("fp")?.asString
            if (!fp.isNullOrBlank()) {
                tls["utls"] = mapOf("enabled" to true, "fingerprint" to fp)
            }
            outbound["tls"] = tls
        }

        val netType = obj.get("net")?.asString ?: "tcp"
        val path = obj.get("path")?.asString ?: "/"
        val wsHost = obj.get("host")?.asString ?: ""
        when (netType) {
            "ws" -> {
                val transport = mutableMapOf<String, Any>("type" to "ws", "path" to path)
                if (wsHost.isNotBlank()) {
                    transport["headers"] = mapOf("Host" to wsHost)
                }
                outbound["transport"] = transport
            }
            "grpc" -> {
                outbound["transport"] = mapOf("type" to "grpc", "service_name" to path)
            }
        }
        return outbound
    }

    private fun parseTrojan(raw: String): Map<String, Any>? {
        val parsed = Uri.parse(raw)
        val password = parsed.userInfo ?: return null
        val host = parsed.host ?: return null
        val port = if (parsed.port > 0) parsed.port else 443

        val outbound = mutableMapOf<String, Any>(
            "type" to "trojan",
            "tag" to "proxy",
            "server" to host,
            "server_port" to port,
            "password" to password
        )

        val sni = parsed.getQueryParameter("sni") ?: parsed.getQueryParameter("host") ?: host
        val tls = mutableMapOf<String, Any>(
            "enabled" to true,
            "server_name" to sni
        )
        val fp = parsed.getQueryParameter("fp")
        if (!fp.isNullOrBlank()) {
            tls["utls"] = mapOf("enabled" to true, "fingerprint" to fp)
        }
        outbound["tls"] = tls

        buildTransport(parsed)?.let { outbound["transport"] = it }
        return outbound
    }

    private fun parseSocks(raw: String): Map<String, Any>? {
        val normalized = if (raw.startsWith("socks5://", true)) "socks://" + raw.substring(9) else raw
        val parsed = Uri.parse(normalized)
        val host = parsed.host ?: return null
        val port = if (parsed.port > 0) parsed.port else 1080
        val out = mutableMapOf<String, Any>(
            "type" to "socks",
            "tag" to "proxy",
            "server" to host,
            "server_port" to port,
            "version" to "5"
        )
        val userInfo = parsed.userInfo
        if (!userInfo.isNullOrBlank() && userInfo.contains(":")) {
            val parts = userInfo.split(":", limit = 2)
            out["username"] = parts[0]
            out["password"] = parts[1]
        }
        return out
    }

    private fun buildTransport(parsed: Uri): Map<String, Any>? {
        return when (parsed.getQueryParameter("type")) {
            "ws" -> {
                val path = parsed.getQueryParameter("path") ?: "/"
                val wsHost = parsed.getQueryParameter("host")
                val t = mutableMapOf<String, Any>("type" to "ws", "path" to path)
                if (!wsHost.isNullOrBlank()) {
                    t["headers"] = mapOf("Host" to wsHost)
                }
                t
            }
            "grpc" -> {
                val svc = parsed.getQueryParameter("serviceName") ?: ""
                mapOf("type" to "grpc", "service_name" to svc)
            }
            else -> null
        }
    }
}
