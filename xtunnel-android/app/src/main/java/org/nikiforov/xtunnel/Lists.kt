package org.nikiforov.xtunnel

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// The list of the settings: the own entries (domains, subnets) and the sources, text lists fetched daily (one
// domain or IPv4 subnet per line; the v2fly domain-list-community format with its include: files), as the
// router's client has them. A source is stored as the router stores it (xtunnel-client's sources): lists/<name>.domains
// and .ips (one entry per line, in xray's form) and lists/<name>.meta, the name derived from its URL.
object Lists {
    private const val MAX_FILES = 300                // include: files per source
    const val DAY = 24 * 3600 * 1000L

    private val dir get() = File(Store.dir, "lists")

    private val IPV4 = Regex("^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})(/([0-9]{1,2}))?$")
    private val DOMAIN = Regex("^[a-z0-9]([a-z0-9_-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9_-]*[a-z0-9])?)*$")
    private val RULE_DOMAIN = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")
    private val URL = Regex("^https?://[^\\s/]+/\\S*$")

    // "10.1.2.3/24" -> "10.1.2.0/24", "10.1.2.3" -> "10.1.2.3/32", else null
    fun cidr(s: String): String? {
        val m = IPV4.matchEntire(s.trim()) ?: return null
        val p = m.groupValues[6].ifEmpty { "32" }.toInt()
        if (p > 32) return null
        var n = 0L
        for (i in 1..4) {
            val o = m.groupValues[i].toInt()
            if (o > 255) return null
            n = n * 256 + o
        }
        val size = 1L shl (32 - p)
        n -= n % size
        return "${n shr 24 and 255}.${n shr 16 and 255}.${n shr 8 and 255}.${n and 255}/$p"
    }

    // an own entry: an address or subnet -> ip; "example.com", "*.example.com", ".example.com" -> domain
    fun rule(entry: String): Pair<String, String>? {
        var s = entry.trim().lowercase()
        if (s.isEmpty()) return null
        if (Regex("^[0-9./]+$").matches(s)) return cidr(s)?.let { Pair("ip", it) }
        s = s.replace(Regex("^\\*?\\."), "")
        return if (RULE_DOMAIN.matches(s)) Pair("domain", "domain:$s") else null
    }

    fun validSource(url: String) = URL.matches(url.trim())

    // an IPv4 address (a resolver)
    fun validAddress(a: String) = IPV4.matchEntire(a.trim())?.let { m -> m.groupValues[5].isEmpty() && (1..4).all { m.groupValues[it].toInt() <= 255 } } == true

    // the file name of a source
    fun name(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(url.trim().toByteArray()).take(6).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    // a short name of a source for the page: the last two parts of its path ("ru/ipv4-aggregated.txt")
    fun title(url: String): String {
        val parts = url.trim().substringAfter("://").substringBefore('?').split('/').filter { it.isNotEmpty() }
        return if (parts.size <= 2) parts.joinToString("/") else parts.takeLast(2).joinToString("/")
    }

    // one line of a text list -> ("domain", entry) | ("ip", cidr) | ("include", name) | null
    private fun line(l: String): Pair<String, String>? {
        var tok = l.trim().split(Regex("[ \t]+"))[0]
        if (tok.isEmpty() || tok.startsWith("#") || tok.startsWith(";") || tok.startsWith("//")) return null
        tok = tok.lowercase()
        Regex("^include:([a-z0-9._!-]+)$").matchEntire(tok)?.let { return Pair("include", it.groupValues[1]) }
        if (Regex("^[0-9./]+$").matches(tok)) return cidr(tok)?.let { Pair("ip", it) }
        if (tok.contains(':') && Regex("^[0-9a-f:]+(/[0-9]+)?$").matches(tok)) return null      // IPv6: not routed
        Regex("^(domain|full|keyword|regexp):(.+)$").matchEntire(tok)?.let { return Pair("domain", "${it.groupValues[1]}:${it.groupValues[2]}") }
        tok = tok.replace(Regex("^(\\*\\.|\\+\\.|\\.)"), "")
        return if (DOMAIN.matches(tok)) Pair("domain", "domain:$tok") else null
    }

    private class Acc(val domains: MutableList<String> = mutableListOf(), val ips: MutableList<String> = mutableListOf(),
                      val seen: HashSet<String> = HashSet(), val visited: HashSet<String> = HashSet(), var files: Int = 1, var missing: Int = 0)

    // a text list with its includes (resolved next to the base URL, as in v2fly domain-list-community)
    private fun parse(url: String, text: String, fetch: (String, File) -> Boolean, acc: Acc) {
        val base = url.substring(0, url.lastIndexOf('/'))
        for (l in text.split('\n')) {
            val e = line(l) ?: continue
            if (e.first == "include") {
                val inc = "$base/${e.second}"
                if (inc in acc.visited || acc.files >= MAX_FILES) continue
                acc.visited.add(inc)
                val tmp = File(dir, ".inc.tmp")
                if (!fetch(inc, tmp)) {
                    acc.missing++
                    continue
                }
                acc.files++
                val t = tmp.readText()
                tmp.delete()
                parse(inc, t, fetch, acc)
            } else if (acc.seen.add(e.second)) {
                (if (e.first == "ip") acc.ips else acc.domains).add(e.second)
            }
        }
    }

    // true when the file changed (written atomically; no file for an empty list)
    private fun store(f: File, items: List<String>): Boolean {
        if (items.isEmpty()) return f.exists() && f.delete()
        val text = items.joinToString("\n") + "\n"
        if (f.exists() && f.readText() == text) return false
        Store.writeText(f, text)
        return true
    }

    fun meta(url: String): JSONObject? = try {
        JSONObject(File(dir, "${name(url)}.meta").readText())
    } catch (e: Exception) {
        null
    }

    // the time of the last fetch that brought every source (0: one has not been fetched yet)
    fun fetched(sources: List<String>): Long =
        sources.minOfOrNull { meta(it)?.takeIf { m -> m.optString("format").isNotEmpty() }?.optLong("time") ?: 0L } ?: System.currentTimeMillis()

    // fetches every source with fetch(url, file); a failed download keeps the list fetched before; the files of
    // sources no longer in the list go. True when a list changed. A line per source for the log.
    fun update(sources: List<String>, fetch: (String, File) -> Boolean): Pair<Boolean, String> {
        dir.mkdirs()
        var changed = false
        val report = mutableListOf<String>()
        val keep = sources.map { name(it) }.toSet()
        dir.listFiles()?.forEach { f -> if (f.name.substringBefore('.') !in keep && !f.name.startsWith(".")) f.delete() }
        for (url in sources) {
            val n = name(url)
            var meta = JSONObject().put("time", System.currentTimeMillis()).put("url", url).put("format", "")
                .put("domains", 0).put("ips", 0).put("files", 0).put("error", "")
            val tmp = File(dir, ".$n.tmp")
            if (!fetch(url, tmp)) meta.put("error", "download failed")
            else {
                val acc = Acc(visited = hashSetOf(url))
                parse(url, tmp.readText(), fetch, acc)
                meta.put("files", acc.files)
                if (acc.domains.isEmpty() && acc.ips.isEmpty()) meta.put("error", "no domains or IPv4 subnets found in the source")
                else {
                    if (acc.missing > 0) meta.put("error", "${acc.missing} included files could not be downloaded")
                    meta.put("format", "text").put("domains", acc.domains.size).put("ips", acc.ips.size)
                    if (store(File(dir, "$n.domains"), acc.domains)) changed = true
                    if (store(File(dir, "$n.ips"), acc.ips)) changed = true
                }
            }
            tmp.delete()
            val old = meta(url)
            if (meta.optString("error").isNotEmpty() && meta.optString("format").isEmpty() && old != null && old.optString("format").isNotEmpty())
                meta = old.put("error", meta.optString("error")).put("failed", System.currentTimeMillis())
            Store.writeText(File(dir, "$n.meta"), meta.toString() + "\n")
            report.add("${title(url)}: " + (if (meta.optString("format").isNotEmpty()) "${meta.optInt("domains")} domains, ${meta.optInt("ips")} subnets" else "") +
                (meta.optString("error").takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""))
        }
        return Pair(changed, report.joinToString("; "))
    }

    class Loaded(val domains: List<String>, val ips: List<String>, val own: Int)

    // the list: the own entries and the fetched sources, each entry once
    fun load(l: ListSettings): Loaded {
        val domains = mutableListOf<String>()
        val ips = mutableListOf<String>()
        val seen = HashSet<String>()
        for (e in l.entries) rule(e)?.let { if (seen.add(it.second)) (if (it.first == "ip") ips else domains).add(it.second) }
        val own = domains.size + ips.size
        for (url in l.sources) {
            val n = name(url)
            for (x in readLines(File(dir, "$n.domains"))) if (x.isNotEmpty() && seen.add(x)) domains.add(x)
            for (x in readLines(File(dir, "$n.ips"))) cidr(x)?.let { if (seen.add(it)) ips.add(it) }
        }
        return Loaded(domains, ips, own)
    }

    private fun readLines(f: File): List<String> = try {
        f.readLines()
    } catch (e: Exception) {
        emptyList()
    }
}
