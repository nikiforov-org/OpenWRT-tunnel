package org.nikiforov.xtunnel

import org.json.JSONObject
import kotlin.concurrent.thread

// Speed and latency of the links, as the router's client measures them (xtunnel-client's measure): a download of
// BYTES from the server's own site through each link alone, https://127.0.0.1/cgi-bin/speed?bytes=N (the site of
// luci-app-xtunnel's Dynamic DNS page serves it), one link after the other; the minute check is one byte. Recorded
// in measure.json; the automatic choice in auto.json.
object Measure {
    const val BYTES = 2000000
    const val TIMEOUT = 15                           // seconds for a download
    const val SMALL_TIMEOUT = 10
    const val INTERVAL = 60 * 60 * 1000L              // the periodic measurement
    private const val URL = "https://127.0.0.1/cgi-bin/speed?bytes="

    class Result(val time: Long, val http: Int, val bytes: Long, val total: Double, val latency: Double, val speed: Long,
                 val ok: Boolean, val error: String) {
        fun json(): JSONObject = JSONObject().put("time", time).put("http", http).put("bytes", bytes).put("total", total)
            .put("latency", latency).put("speed", speed).put("ok", ok).put("error", error)
    }

    // one request through a link: the answer of the library's measure request (curl's -w line)
    private fun request(c: Client, bytes: Int, timeout: Int, small: Boolean): Result {
        val n = if (small) 1 else bytes
        val a = Core.ask("measure ${c.tag} $URL$n $n $timeout").firstOrNull() ?: ""
        val p = a.split(' ')
        val http = p.getOrNull(0)?.toIntOrNull() ?: 0
        val got = p.getOrNull(1)?.toLongOrNull() ?: 0
        val ok = if (small) http > 0 else ((http == 200 || http == 206) && got > 0)
        var error = if (ok) "" else p.drop(5).joinToString(" ")
        if (!ok && error.isEmpty()) error = if (http > 0) "HTTP $http" else "no answer"
        return Result(System.currentTimeMillis(), http, got, p.getOrNull(2)?.toDoubleOrNull() ?: 0.0,
            p.getOrNull(3)?.toDoubleOrNull() ?: 0.0, p.getOrNull(4)?.toLongOrNull() ?: 0, ok, error)
    }

    // the requests through the given links: small ones at once, downloads one after the other, each after one small
    // request that does not count (the first connection through a link opens it: Hysteria2's QUIC connection and
    // XHTTP's are then reused by the download). The router gives it a minute (code paged in from its compressed
    // flash); a phone has no such wait, and a link that does not answer costs 10 s instead of 60
    fun run(clients: List<Client>, small: Boolean): Map<String, Result> {
        val out = LinkedHashMap<String, Result>()
        if (small) {
            val threads = clients.map { c -> thread { val r = request(c, 0, SMALL_TIMEOUT, true); synchronized(out) { out[c.tag] = r } } }
            threads.forEach { it.join() }
            return clients.associate { it.tag to out[it.tag]!! }
        }
        for (c in clients) {
            request(c, 0, SMALL_TIMEOUT, true)
            out[c.tag] = request(c, BYTES, TIMEOUT, false)
        }
        return out
    }

    private fun kb(r: Result?) = if (r != null && r.ok) "${r.speed / 1024} KB/s" else "failed"

    // the full measurement; auto: the fastest link becomes active (switch(tag, reason) applies it), unless xray was
    // restarted meanwhile (alive false). The decision.
    fun all(clients: List<Client>, active: String, auto: Boolean, what: String, alive: () -> Boolean, switch: (String, String) -> Boolean): Pair<Map<String, Result>, String> {
        val results = run(clients, false)
        var decision = ""
        var switched = ""
        if (auto && !alive()) decision = "xray was restarted meanwhile; nothing changed"
        else if (auto) {
            var best: String? = null
            for (c in clients) {
                val r = results[c.tag]!!
                if (r.ok && (best == null || r.speed > results[best]!!.speed)) best = c.tag
            }
            val cur = results[active]
            if (best == null) decision = "no link answered; nothing changed"
            else if (cur == null || !cur.ok) { decision = "${XTunnel.label(active)} failed, ${XTunnel.label(best)} is the fastest"; switched = best }
            else if (best != active && results[best]!!.speed > cur.speed) { decision = "${XTunnel.label(best)} is the fastest"; switched = best }
            else decision = "${XTunnel.label(active)} stays, the fastest"
            if (switched.isNotEmpty() && switched != active) {
                if (!switch(switched, decision)) decision += " (switching failed)"
            } else switched = ""
        }
        val m = JSONObject().put("time", System.currentTimeMillis()).put("bytes", BYTES).put("mode", if (auto) "auto" else "manual")
            .put("active_before", active).put("active_after", switched.ifEmpty { active }).put("decision", decision)
        val cj = JSONObject()
        for ((tag, r) in results) cj.put(tag, r.json())
        m.put("clients", cj)
        XTunnel.measured().optJSONObject("health")?.let { m.put("health", it) }
        Store.writeJson("measure.json", m)
        XTunnel.changed()
        Store.log((if (what == "pending") "after a start: " else "") + "measured ${clients.size} links: " +
            clients.joinToString(", ") { "${it.label} ${kb(results[it.tag])}" } + (if (decision.isNotEmpty()) "; $decision" else ""))
        return Pair(results, decision)
    }

    // the minute check: the active link gets a small request, any HTTP answer will do; when none comes, the other
    // links get the same request and the one that answers first becomes active
    fun health(clients: List<Client>, active: String, switch: (String, String) -> Boolean) {
        val cur = clients.filter { it.tag == active }
        if (cur.isEmpty()) return
        val r = run(cur, true)[active]!!
        val h = JSONObject().put("time", System.currentTimeMillis()).put("tag", active).put("ok", r.ok).put("error", r.error).put("decision", "")
        if (!r.ok) {
            val others = clients.filter { it.tag != active }
            val res = run(others, true)
            var best: String? = null
            for (c in others) if (res[c.tag]!!.ok && (best == null || res[c.tag]!!.latency < res[best]!!.latency)) best = c.tag
            var decision = if (best != null) "${XTunnel.label(best)} answers first and becomes active" else "no other link answers; nothing changed"
            if (best != null && !switch(best, "${XTunnel.label(active)} did not answer, ${XTunnel.label(best)} answers first")) decision += " (switching failed)"
            h.put("decision", decision)
            Store.log("health check of ${XTunnel.label(active)} failed (${r.error}): $decision")
        }
        val m = XTunnel.measured()
        m.put("health", h)
        Store.writeJson("measure.json", m)
        XTunnel.changed()
    }
}
