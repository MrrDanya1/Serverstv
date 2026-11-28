package tv.serverstv.app

import org.json.JSONArray
import org.json.JSONObject

/**
 * Converts the Xray JSON profiles stored by ServersTV to sing-box JSON.
 * Native sing-box profiles are accepted as well.
 */
object SingBoxConfig {
    fun fromStoredConfig(source: String): String {
        val root = JSONObject(source)
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("В конфигурации отсутствует outbounds")

        val first = outbounds.optJSONObject(0)
            ?: throw IllegalArgumentException("В конфигурации нет исходящего подключения")

        // Native sing-box configuration.
        if (first.has("type")) {
            if (root.optJSONArray("inbounds") == null) {
                root.put("inbounds", JSONArray().put(tunInbound()))
            } else {
                val inbounds = root.optJSONArray("inbounds")!!
                var hasTun = false
                for (i in 0 until inbounds.length()) {
                    if (inbounds.optJSONObject(i)?.optString("type") == "tun") hasTun = true
                }
                if (!hasTun) inbounds.put(tunInbound())
            }
            return root.toString()
        }

        val proxy = outbounds.optJSONObject(0)
            ?: throw IllegalArgumentException("Некорректный outbound Xray")
        val protocol = proxy.optString("protocol").lowercase()
        val settings = proxy.optJSONObject("settings") ?: JSONObject()
        val stream = proxy.optJSONObject("streamSettings") ?: JSONObject()

        val converted = when (protocol) {
            "vless" -> convertVless(settings, stream)
            "vmess" -> convertVmess(settings, stream)
            "trojan" -> convertTrojan(settings, stream)
            "shadowsocks" -> convertShadowsocks(settings, stream)
            else -> throw IllegalArgumentException("Протокол $protocol пока не поддерживается")
        }

        val singOutbounds = JSONArray()
            .put(converted)
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
            .put(JSONObject().put("type", "block").put("tag", "block"))

        val dns = JSONObject()
            .put("servers", JSONArray()
                .put(JSONObject()
                    .put("tag", "dns-remote")
                    .put("address", "1.1.1.1")
                    .put("detour", "proxy"))
                .put(JSONObject()
                    .put("tag", "dns-direct")
                    .put("address", "local")))
            .put("final", "dns-remote")

        val route = JSONObject()
            .put("auto_detect_interface", true)
            .put("final", "proxy")

        return JSONObject()
            .put("log", JSONObject().put("level", "info").put("timestamp", true))
            .put("dns", dns)
            .put("inbounds", JSONArray().put(tunInbound()))
            .put("outbounds", singOutbounds)
            .put("route", route)
            .toString()
    }

    private fun tunInbound() = JSONObject()
        .put("type", "tun")
        .put("tag", "tun-in")
        .put("interface_name", "ServersTV")
        .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
        .put("mtu", 1500)
        .put("auto_route", true)
        .put("strict_route", false)
        .put("stack", "system")

    private fun convertVless(settings: JSONObject, stream: JSONObject): JSONObject {
        val node = settings.optJSONArray("vnext")?.optJSONObject(0)
            ?: throw IllegalArgumentException("В VLESS не найден vnext")
        val user = node.optJSONArray("users")?.optJSONObject(0)
            ?: throw IllegalArgumentException("В VLESS не найден пользователь")
        return baseOutbound("vless", node, stream)
            .put("uuid", user.optString("id"))
            .put("flow", user.optString("flow"))
            .also { addTlsAndTransport(it, stream) }
    }

    private fun convertVmess(settings: JSONObject, stream: JSONObject): JSONObject {
        val node = settings.optJSONArray("vnext")?.optJSONObject(0)
            ?: throw IllegalArgumentException("В VMess не найден vnext")
        val user = node.optJSONArray("users")?.optJSONObject(0)
            ?: throw IllegalArgumentException("В VMess не найден пользователь")
        return baseOutbound("vmess", node, stream)
            .put("uuid", user.optString("id"))
            .put("security", user.optString("security").ifBlank { "auto" })
            .also { addTlsAndTransport(it, stream) }
    }

    private fun convertTrojan(settings: JSONObject, stream: JSONObject): JSONObject {
        val node = settings.optJSONArray("servers")?.optJSONObject(0)
            ?: throw IllegalArgumentException("В Trojan не найден сервер")
        return baseOutbound("trojan", node, stream)
            .put("password", node.optString("password"))
            .also { addTlsAndTransport(it, stream) }
    }

    private fun convertShadowsocks(settings: JSONObject, stream: JSONObject): JSONObject {
        val node = settings.optJSONArray("servers")?.optJSONObject(0)
            ?: throw IllegalArgumentException("В Shadowsocks не найден сервер")
        return baseOutbound("shadowsocks", node, stream)
            .put("method", node.optString("method"))
            .put("password", node.optString("password"))
            .also { addTlsAndTransport(it, stream) }
    }

    private fun baseOutbound(type: String, node: JSONObject, stream: JSONObject) =
        JSONObject()
            .put("type", type)
            .put("tag", "proxy")
            .put("server", node.optString("address"))
            .put("server_port", node.optInt("port"))

    private fun addTlsAndTransport(outbound: JSONObject, stream: JSONObject) {
        val security = stream.optString("security").lowercase()
        if (security == "tls" || security == "reality") {
            val tlsSource = stream.optJSONObject("tlsSettings") ?: JSONObject()
            val realitySource = stream.optJSONObject("realitySettings") ?: JSONObject()
            val tls = JSONObject()
                .put("enabled", true)
                .put("server_name", first(
                    realitySource.optString("serverName"),
                    tlsSource.optString("serverName")
                ))
            if (tlsSource.optBoolean("allowInsecure", false)) tls.put("insecure", true)

            val fingerprint = first(
                realitySource.optString("fingerprint"),
                tlsSource.optString("fingerprint")
            )
            if (fingerprint.isNotBlank()) {
                tls.put("utls", JSONObject()
                    .put("enabled", true)
                    .put("fingerprint", fingerprint))
            }

            if (security == "reality") {
                val reality = JSONObject().put("enabled", true)
                val publicKey = first(
                    realitySource.optString("publicKey"),
                    realitySource.optString("public_key")
                )
                val shortId = first(
                    realitySource.optString("shortId"),
                    realitySource.optString("short_id")
                )
                if (publicKey.isNotBlank()) reality.put("public_key", publicKey)
                if (shortId.isNotBlank()) reality.put("short_id", shortId)
                tls.put("reality", reality)
            }
            outbound.put("tls", tls)
        }

        when (stream.optString("network").lowercase()) {
            "ws" -> {
                val ws = stream.optJSONObject("wsSettings") ?: JSONObject()
                val headers = JSONObject()
                val host = ws.optString("host")
                if (host.isNotBlank()) headers.put("Host", host)
                outbound.put("transport", JSONObject()
                    .put("type", "ws")
                    .put("path", ws.optString("path").ifBlank { "/" })
                    .put("headers", headers))
            }
            "grpc" -> {
                val grpc = stream.optJSONObject("grpcSettings") ?: JSONObject()
                outbound.put("transport", JSONObject()
                    .put("type", "grpc")
                    .put("service_name", grpc.optString("serviceName")))
            }
            "httpupgrade" -> {
                val upgrade = stream.optJSONObject("httpupgradeSettings") ?: JSONObject()
                outbound.put("transport", JSONObject()
                    .put("type", "httpupgrade")
                    .put("host", upgrade.optString("host"))
                    .put("path", upgrade.optString("path").ifBlank { "/" }))
            }
            "h2" -> {
                val h2 = stream.optJSONObject("httpSettings") ?: JSONObject()
                val host = h2.optJSONArray("host") ?: JSONArray()
                outbound.put("transport", JSONObject()
                    .put("type", "http")
                    .put("host", host)
                    .put("path", h2.optString("path").ifBlank { "/" }))
            }
        }
    }

    private fun first(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
}
