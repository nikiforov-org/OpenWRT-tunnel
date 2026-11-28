package org.nikiforov.xtunnel

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

// The links of a profile (one per transport of a server page of luci-app-xtunnel: TCP + XTLS-Vision, XHTTP,
// Hysteria2) into xray outbounds, as the router's client reads them (xtunnel-client.common's link_outbound).
object Links {
    val PROTOCOLS = listOf("vision", "xhttp", "hysteria2")
    val TITLES = mapOf("vision" to "TCP + Vision", "xhttp" to "XHTTP", "hysteria2" to "Hysteria2")

    class Parsed(val scheme: String, val user: String, val host: String, val port: Int, val query: Map<String, String>, val name: String)

    // an xray outbound without tag and the server's address, or the reason the link cannot be used
    class Outbound(val outbound: JSONObject?, val host: String, val port: Int, val error: String)

    private val LINK = Regex("^([a-z0-9]+)://([^@/?#]*)@(\\[[0-9a-fA-F:.]+\\]|[^:/?#]+):([0-9]+)/?(\\?[^#]*)?(#.*)?$")
    private val UUID = Regex("^[0-9a-fA-F-]{36}$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    private fun hex(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    // %XX as bytes, the result read as UTF-8
    fun urldecode(s: String): String {
        val b = s.toByteArray()
        val out = ByteArrayOutputStream(b.size)
        var i = 0
        while (i < b.size) {
            if (b[i] == '%'.code.toByte() && i + 2 < b.size && hex(b[i + 1].toInt()) >= 0 && hex(b[i + 2].toInt()) >= 0) {
                out.write(hex(b[i + 1].toInt()) * 16 + hex(b[i + 2].toInt()))
                i += 3
            } else {
                out.write(b[i].toInt())
                i++
            }
        }
        return String(out.toByteArray())
    }

    // scheme://userinfo@host:port[/][?query][#fragment]
    fun parse(link: String): Parsed? {
        val m = LINK.matchEntire(link.trim()) ?: return null
        val g = m.groupValues
        val q = LinkedHashMap<String, String>()
        for (kv in g[5].removePrefix("?").split('&')) {
            if (kv.isEmpty()) continue
            val eq = kv.indexOf('=')
            if (eq < 0) q[urldecode(kv)] = ""
            else q[urldecode(kv.substring(0, eq))] = urldecode(kv.substring(eq + 1).replace('+', ' '))
        }
        var host = g[3]
        if (host.startsWith("[")) host = host.substring(1, host.length - 1)
        val port = g[4].toIntOrNull() ?: return null
        if (port < 1 || port > 65535) return null
        return Parsed(g[1], urldecode(g[2]), host, port, q, urldecode(g[6].removePrefix("#")).trim())
    }

    private fun Map<String, String>.opt(k: String): String = this[k] ?: ""

    // the security part of a VLESS link: REALITY or TLS (xray has no switch for an unchecked certificate)
    private fun vlessSecurity(q: Map<String, String>, host: String, stream: JSONObject): String? {
        val sec = q["security"] ?: "none"
        val sni = q.opt("sni").ifEmpty { q.opt("serverName") }
        val fp = q.opt("fp").ifEmpty { "chrome" }
        if (sec == "reality") {
            if (q.opt("pbk").isEmpty()) return "the REALITY public key (pbk) is missing"
            val r = JSONObject().put("serverName", sni).put("fingerprint", fp).put("publicKey", q.opt("pbk")).put("shortId", q["sid"] ?: "")
            if (q.opt("spx").isNotEmpty()) r.put("spiderX", q.opt("spx"))
            stream.put("security", "reality").put("realitySettings", r)
            return null
        }
        if (sec == "tls") {
            if (q["allowInsecure"] == "1" || q["insecure"] == "1")
                return "certificate checks cannot be switched off in xray: the server needs a valid certificate"
            val t = JSONObject().put("serverName", sni.ifEmpty { host }).put("fingerprint", fp)
            if (q.opt("alpn").isNotEmpty()) t.put("alpn", JSONArray(q.opt("alpn").split(',')))
            stream.put("security", "tls").put("tlsSettings", t)
            return null
        }
        return "security \"$sec\" is not supported (reality or tls)"
    }

    private fun vless(p: Parsed, protocol: String): Outbound {
        val q = p.query
        val net = q["type"] ?: "tcp"
        fun fail(e: String) = Outbound(null, p.host, p.port, e)
        if (!UUID.matches(p.user)) return fail("the UUID is missing")
        val user = JSONObject().put("id", p.user).put("encryption", q.opt("encryption").ifEmpty { "none" })
        val stream = JSONObject()
        if (protocol == "vision") {
            if (net != "tcp" && net != "raw") return fail("this is a VLESS link over \"$net\", not TCP + XTLS-Vision")
            if (q["flow"] != "xtls-rprx-vision") return fail("the link has no flow=xtls-rprx-vision")
            if (q.opt("headerType").isNotEmpty() && q["headerType"] != "none") return fail("TCP header obfuscation is not supported")
            stream.put("network", "tcp")
            user.put("flow", q["flow"])
        } else {
            if (net != "xhttp" && net != "splithttp") return fail("this is a VLESS link over \"$net\", not XHTTP")
            val x = JSONObject().put("path", q.opt("path").ifEmpty { "/" }).put("mode", q.opt("mode").ifEmpty { "auto" })
            if (q.opt("host").isNotEmpty()) x.put("host", q.opt("host"))
            if (q.opt("extra").isNotEmpty()) {
                val extra = try { JSONObject(q.opt("extra")) } catch (e: Exception) { null }
                    ?: return fail("the XHTTP \"extra\" parameter is not a JSON object")
                x.put("extra", extra)
            }
            stream.put("network", "xhttp").put("xhttpSettings", x)
        }
        vlessSecurity(q, p.host, stream)?.let { return fail(it) }
        // a dead connection (the uplink or its address changed) is closed within about a minute: keepalive
        // probes after 30 s without traffic, closed after 30 s of unacknowledged data
        stream.put("sockopt", JSONObject().put("tcpKeepAliveIdle", 30).put("tcpKeepAliveInterval", 10).put("tcpUserTimeout", 30000))
        val server = JSONObject().put("address", p.host).put("port", p.port).put("users", JSONArray().put(user))
        val o = JSONObject().put("protocol", "vless").put("settings", JSONObject().put("vnext", JSONArray().put(server))).put("streamSettings", stream)
        return Outbound(o, p.host, p.port, "")
    }

    // A server with a certificate that does not verify needs its SHA-256 fingerprint in the link (pinSHA256);
    // Salamander obfuscation (obfs=salamander, obfs-password) is supported.
    private fun hysteria2(p: Parsed): Outbound {
        val q = p.query
        fun fail(e: String) = Outbound(null, p.host, p.port, e)
        if (p.user.isEmpty()) return fail("the password is missing")
        val tls = JSONObject().put("serverName", q.opt("sni").ifEmpty { p.host }).put("alpn", JSONArray().put("h3"))
        val pin = q.opt("pinSHA256").replace(":", "").lowercase()
        if (pin.isNotEmpty()) {
            if (!SHA256.matches(pin)) return fail("pinSHA256 must be a SHA-256 fingerprint (64 hex digits)")
            tls.put("pinnedPeerCertSha256", pin)
        } else if (q["insecure"] == "1")
            return fail("the server certificate is not trusted (insecure=1): add pinSHA256=<SHA-256 of the certificate> to the link")
        val stream = JSONObject().put("network", "hysteria").put("security", "tls").put("tlsSettings", tls)
            .put("hysteriaSettings", JSONObject().put("version", 2).put("auth", p.user))
        if (q["obfs"] == "salamander") {
            if (q.opt("obfs-password").isEmpty()) return fail("the obfuscation password (obfs-password) is missing")
            stream.put("finalmask", JSONObject().put("udp", JSONArray().put(
                JSONObject().put("type", "salamander").put("settings", JSONObject().put("password", q.opt("obfs-password"))))))
        } else if (q.opt("obfs").isNotEmpty() && q["obfs"] != "none")
            return fail("obfuscation \"${q["obfs"]}\" is not supported (salamander)")
        val o = JSONObject().put("protocol", "hysteria")
            .put("settings", JSONObject().put("version", 2).put("address", p.host).put("port", p.port)).put("streamSettings", stream)
        return Outbound(o, p.host, p.port, "")
    }

    // the link of one transport of a profile
    fun outbound(protocol: String, link: String): Outbound {
        val p = parse(link)
        if (protocol == "hysteria2") {
            if (p == null || (p.scheme != "hysteria2" && p.scheme != "hy2")) return Outbound(null, "", 0, "not a hysteria2:// link")
            return hysteria2(p)
        }
        if (p == null || p.scheme != "vless") return Outbound(null, "", 0, "not a vless:// link")
        return vless(p, protocol)
    }

    // the transport a link of a server page is for (by its scheme and parameters), or null
    fun transport(link: String): String? {
        val p = parse(link) ?: return null
        if (p.scheme == "hysteria2" || p.scheme == "hy2") return "hysteria2"
        if (p.scheme != "vless") return null
        return when (p.query["type"] ?: "tcp") {
            "tcp", "raw" -> if (p.query["flow"] == "xtls-rprx-vision") "vision" else null
            "xhttp", "splithttp" -> "xhttp"
            else -> null
        }
    }

    // the profile a link of a server page belongs to: the name of its fragment without the transport's suffix
    // (the page names its links NAME, NAME-xhttp and NAME-hysteria2), else the server's address
    fun profileName(link: String): String {
        val p = parse(link) ?: return ""
        val n = p.name.removeSuffix("-xhttp").removeSuffix("-hysteria2").trim()
        return n.ifEmpty { p.host }
    }
}
