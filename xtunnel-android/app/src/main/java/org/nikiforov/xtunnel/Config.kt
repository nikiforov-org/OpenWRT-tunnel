package org.nikiforov.xtunnel

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// A link in use: an xray outbound of the enabled profile, tag "<profile id>-<transport>" (the balancer of the active
// link selects every outbound whose tag starts with its selector, so no tag starts with another)
class Client(val tag: String, val profile: String, val profileName: String, val protocol: String, val title: String,
             val host: String, val port: Int, val outbound: JSONObject) {
    val label get() = "$profileName: $title"
}

// A link of a profile as the page lists it, with the reason it is not used
class LinkInfo(val tag: String, val profileName: String, val title: String, val enabled: Boolean, val error: String)

// The configuration of xray for the phone, as the router's client builds it for its LAN (xtunnel-client's sync),
// with the TUN inbound of VpnService in place of the LAN's TPROXY inbounds: what the enabled profile carries (its
// mode) goes through the active link of the balancer "active", the rest directly. share: the address of the app's
// Wi-Fi network on which the proxy for its devices listens ("": none).
class Config(val json: String, val clients: List<Client>, val active: String, val mode: String, val listed: Int,
             val share: String) {
    val split get() = mode != Modes.ALL
}

object Configs {
    // the address of the TUN interface and the DNS server it announces (answered by xray), out of the private
    // ranges that stay outside the tunnel
    const val TUN_ADDRESS = "198.18.0.1"
    const val TUN_PREFIX = 30
    const val TUN_DNS = "198.18.0.2"
    const val TUN_NET = "198.18.0.0/30"
    const val TUN_ADDRESS6 = "fdfe:dcba:9876::1"
    const val MTU = 1500
    const val SHARE_PORT = 1080                      // the proxy of the app's Wi-Fi network: SOCKS5 and HTTP
    // reached outside the tunnel: the networks the phone is in (as the router's client leaves them to the LAN)
    val PRIVATE = listOf("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/4", "240.0.0.0/4")
    // the devices of the app's Wi-Fi network: the phone's own addresses refused, the private networks directly
    private val SHARE_BLOCK = listOf("0.0.0.0/8", "127.0.0.0/8")
    private val SHARE_DIRECT = listOf("10.0.0.0/8", "100.64.0.0/10", "169.254.0.0/16", "172.16.0.0/12", "192.168.0.0/16")
    // IPv6 into the tunnel except the unique local and link-local networks (::/0 without fc00::/7 and fe80::/10);
    // xray blocks it there, the names resolve to IPv4 only (the router's client turns IPv6 off for the LAN)
    val ROUTES6 = listOf("::/1", "8000::/2", "c000::/3", "e000::/4", "f000::/5", "f800::/6", "fe00::/9", "fec0::/10", "ff00::/8")

    // the routes of the TUN interface: IPv4 without the private ranges
    fun routes4(): List<Pair<String, Int>> {
        val ex = PRIVATE.map { c ->
            val (a, p) = c.split('/')
            val n = a.split('.').fold(0L) { s, o -> s * 256 + o.toLong() }
            Pair(n, n + (1L shl (32 - p.toInt())) - 1)
        }.sortedBy { it.first }
        val out = mutableListOf<Pair<String, Int>>()
        var cur = 0L
        fun range(from: Long, to: Long) {        // the CIDR blocks covering [from, to]
            var s = from
            while (s <= to) {
                var size = if (s == 0L) 1L shl 32 else java.lang.Long.lowestOneBit(s)
                while (s + size - 1 > to) size = size shr 1
                val p = 32 - java.lang.Long.numberOfTrailingZeros(size)
                out.add(Pair("${s shr 24 and 255}.${s shr 16 and 255}.${s shr 8 and 255}.${s and 255}", p))
                s += size
            }
        }
        for ((s, e) in ex) {
            if (s > cur) range(cur, s - 1)
            if (e + 1 > cur) cur = e + 1
        }
        if (cur <= 0xFFFFFFFFL) range(cur, 0xFFFFFFFFL)
        return out
    }

    // every link of the profiles, with the reason a link is not used
    fun links(s: Settings): List<LinkInfo> {
        val out = mutableListOf<LinkInfo>()
        for (p in s.profiles) for (proto in Links.PROTOCOLS) {
            val link = p.links[proto] ?: continue
            out.add(LinkInfo("${p.id}-$proto", p.name.ifEmpty { p.id }, Links.TITLES[proto]!!, p.enabled, Links.outbound(proto, link).error))
        }
        return out
    }

    // the usable links of the enabled profile
    fun clients(s: Settings): List<Client> {
        val p = s.enabled ?: return emptyList()
        val out = mutableListOf<Client>()
        for (proto in Links.PROTOCOLS) {
            val link = p.links[proto] ?: continue
            val o = Links.outbound(proto, link)
            if (o.error.isNotEmpty() || o.outbound == null) continue
            out.add(Client("${p.id}-$proto", p.id, p.name.ifEmpty { p.id }, proto, Links.TITLES[proto]!!, o.host, o.port, o.outbound))
        }
        return out
    }

    private fun arr(items: Iterable<Any>) = JSONArray().also { a -> items.forEach { a.put(it) } }

    private fun rule(vararg kv: Pair<String, Any>) = JSONObject().put("type", "field").also { o -> kv.forEach { o.put(it.first, it.second) } }

    // the active link: want while it is in use (the one the running instance has), else by hand that link, else the
    // last automatic choice (auto.json) while its link is in use, else the first link. share: the address of the
    // app's Wi-Fi network for its proxy, "" without.
    fun build(s: Settings, dir: File, want: String? = null, share: String = ""): Config? {
        val profile = s.enabled ?: return null
        val clients = clients(s)
        if (clients.isEmpty()) return null
        val active = listOf(want, if (s.auto) Store.readJson("auto.json")?.optString("active") else s.manual, clients[0].tag)
            .first { t -> t != null && clients.any { it.tag == t } }!!
        val mode = profile.mode
        val list = if (mode != Modes.ALL) Lists.load(s.list) else Lists.Loaded(emptyList(), emptyList(), 0)
        val listed = mode != Modes.ALL && Modes.carries(mode, Modes.LISTED)
        val other = Modes.carries(mode, Modes.OTHER)
        // what the profile carries goes through the balancer of the active link, the rest directly
        fun to(kind: String): Pair<String, Any> = if (Modes.carries(mode, kind)) "balancerTag" to "active" else "outboundTag" to "direct"

        // the domain of a connection is sniffed only for the domain rules of the list: sniffing waits for the
        // client's first data, which a protocol where the server speaks first (SSH, SMTP) only sends later
        val sniffing = if (list.domains.isNotEmpty())
            JSONObject().put("enabled", true).put("destOverride", arr(listOf("http", "tls", "quic"))).put("routeOnly", true)
        else JSONObject().put("enabled", false)
        val inbounds = JSONArray().put(JSONObject().put("tag", "tun").put("protocol", "tun")
            .put("settings", JSONObject().put("name", "tun0").put("MTU", MTU)).put("sniffing", sniffing))
        val ins = mutableListOf("tun")
        if (share.isNotEmpty()) {
            // SOCKS5 (with UDP) and HTTP proxy requests on one port (xray's socks inbound takes both)
            inbounds.put(JSONObject().put("tag", "share").put("protocol", "socks").put("listen", share).put("port", SHARE_PORT)
                .put("settings", JSONObject().put("auth", "noauth").put("udp", true).put("ip", share)).put("sniffing", sniffing))
            ins.add("share")
        }

        // the first outbound takes what no rule does: a name of a device of the app's Wi-Fi network that does
        // not resolve, so its traffic is refused, never sent directly
        val outbounds = JSONArray()
            .put(JSONObject().put("tag", "block").put("protocol", "blackhole"))
            .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            .put(JSONObject().put("tag", "dns-out").put("protocol", "dns"))
        for (c in clients) outbounds.put(JSONObject(c.outbound.toString()).put("tag", c.tag))

        val rules = JSONArray()
            // the DNS of the phone (the TUN interface announces TUN_DNS) is answered by xray
            .put(rule("inboundTag" to arr(ins), "port" to "53", "outboundTag" to "dns-out"))
        if (listed && s.list.dns.isNotEmpty()) rules.put(rule("inboundTag" to arr(listOf("dns-internal")), "ip" to arr(s.list.dns), "balancerTag" to "active"))
        if (other) rules.put(rule("inboundTag" to arr(listOf("dns-internal")), "ip" to arr(s.dns), "balancerTag" to "active"))
        rules.put(rule("inboundTag" to arr(listOf("dns-internal")), "outboundTag" to "direct"))
            // anything else to the interface's own addresses (DNS over TLS to TUN_DNS) and IPv6: refused at once
            .put(rule("inboundTag" to arr(ins), "ip" to arr(listOf(TUN_NET, "::/0")), "outboundTag" to "block"))
        if (share.isNotEmpty()) {
            rules.put(rule("inboundTag" to arr(listOf("share")), "ip" to arr(SHARE_BLOCK + "$share/32"), "outboundTag" to "block"))
            rules.put(rule("inboundTag" to arr(listOf("share")), "ip" to arr(SHARE_DIRECT), "outboundTag" to "direct"))
        }
        if (list.ips.isNotEmpty()) rules.put(rule("inboundTag" to arr(ins), "ip" to arr(list.ips), to(Modes.LISTED)))
        if (list.domains.isNotEmpty()) rules.put(rule("inboundTag" to arr(ins), "domain" to arr(list.domains), to(Modes.LISTED)))
        rules.put(rule("inboundTag" to arr(listOf("tun")), to(Modes.OTHER)))
        // a device of the app's Wi-Fi network asks for names: a name no domain rule takes is resolved
        // (IPIfNonMatch) and matched again against the subnets of the list; the connections of the TUN
        // interface carry their address and match in the first pass
        if (share.isNotEmpty()) rules.put(rule("inboundTag" to arr(listOf("share")), "ip" to arr(listOf("0.0.0.0/0")), to(Modes.OTHER)))
        val balancers = JSONArray().put(JSONObject().put("tag", "active").put("selector", arr(listOf(active))))

        // DNS: the names of the servers through the phone's own resolver (outside the tunnel, this app's
        // connections do not enter it); the names of the list through the list's resolvers while the profile carries
        // the list, else through the phone's resolver; the other names through the resolvers of the settings while
        // the profile carries them, else through the phone's resolver. disableFallbackIfMatch: a name that matched a
        // server's list is asked only there; enableParallelQuery: the servers of equal rules are asked at once
        val names = clients.map { it.host }.filter { !Regex("^[0-9.]+$").matches(it) && !it.contains(':') }.distinct().map { "full:$it" }
        val viaList = listed && s.list.dns.isNotEmpty() && list.domains.isNotEmpty()
        val local = names + (if (viaList) emptyList() else list.domains)
        val servers = JSONArray()
        if (local.isNotEmpty()) servers.put(JSONObject().put("address", "localhost").put("domains", arr(local)).put("skipFallback", true))
        if (viaList) for (r in s.list.dns) servers.put(JSONObject().put("address", r).put("domains", arr(list.domains)).put("skipFallback", true))
        if (other) for (r in s.dns) servers.put(r) else servers.put("localhost")
        val dns = JSONObject().put("tag", "dns-internal").put("queryStrategy", "UseIPv4").put("disableFallbackIfMatch", true)
            .put("enableParallelQuery", true).put("servers", servers)

        val config = JSONObject()
            .put("log", JSONObject().put("loglevel", "warning").put("access", "none").put("error", File(dir, "xray.log").path))
            .put("dns", dns)
            .put("inbounds", inbounds)
            .put("outbounds", outbounds)
            .put("routing", JSONObject().put("domainStrategy", "IPIfNonMatch").put("rules", rules).put("balancers", balancers))
        return Config(config.toString(), clients, active, mode, list.domains.size + list.ips.size, share)
    }
}
