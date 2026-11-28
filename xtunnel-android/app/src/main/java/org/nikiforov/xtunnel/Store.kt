package org.nikiforov.xtunnel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// What a profile carries, as the split modes of the router's client: everything, only what is in the list,
// everything except the list; the rest goes directly
object Modes {
    const val ALL = "all"
    const val LIST = "list"
    const val EXCEPT = "except"
    val ORDER = listOf(ALL, LIST, EXCEPT)

    const val LISTED = "list"                         // the kinds of traffic: what is in the list, the rest
    const val OTHER = "other"

    fun carries(mode: String, kind: String) = mode == ALL || (mode == LIST && kind == LISTED) || (mode == EXCEPT && kind == OTHER)
}

// A profile: the links of one server (one per transport, as its server page gives them) and what it carries
class Profile(val id: String, var name: String, var enabled: Boolean, var mode: String, val links: MutableMap<String, String>) {
    fun copy() = Profile(id, name, enabled, mode, LinkedHashMap(links))
}

// The list: own entries (domains, subnets), sources fetched daily (URLs of text lists), and the resolvers asked
// through the tunnel for its names while a profile carries them
class ListSettings(val entries: MutableList<String>, val sources: MutableList<String>, val dns: MutableList<String>) {
    fun copy() = ListSettings(entries.toMutableList(), sources.toMutableList(), dns.toMutableList())
}

// The Wi-Fi network of the app (a Wi-Fi Direct group) whose devices reach the Internet through the proxy of the app
class ShareSettings(var enabled: Boolean, var name: String, var password: String) {
    fun copy() = ShareSettings(enabled, name, password)
}

// The settings: the profiles, of which one at most is enabled (the tunnel goes through it); the active link chosen
// automatically (the fastest by the measurements) or by hand (strictly that one); the list; the resolvers through
// the tunnel for the other names; sharing
class Settings(val profiles: MutableList<Profile>, var auto: Boolean, var manual: String, var list: ListSettings,
               val dns: MutableList<String>, val share: ShareSettings) {
    fun copy() = Settings(profiles.map { it.copy() }.toMutableList(), auto, manual, list.copy(), dns.toMutableList(), share.copy())

    val enabled get() = profiles.firstOrNull { it.enabled }

    // the list is in use while the enabled profile carries only the list or everything except it
    val split get() = enabled.let { it != null && it.mode != Modes.ALL }

    // the profile id on, every other one off
    fun enable(id: String) = profiles.forEach { it.enabled = it.id == id }
}

// The files of the app in its own directory: settings.json; auto.json (the automatic choice), measure.json (the
// last measurements), lists/ (the fetched list sources), xray.log (xray's error log), app.log (what the app did),
// crash.txt (a crash of the library). The defaults (assets/defaults.json, written by xtunnel-android/build.sh): the
// profiles built in, the list, the resolvers.
object Store {
    lateinit var dir: File
        private set
    private lateinit var assets: android.content.res.AssetManager
    private var settings: Settings? = null
    private val random = SecureRandom()

    fun init(context: Context) {
        if (::dir.isInitialized) return
        dir = context.filesDir
        assets = context.assets
    }

    fun file(name: String) = File(dir, name)

    fun readJson(name: String): JSONObject? = try {
        JSONObject(file(name).readText())
    } catch (e: Exception) {
        null
    }

    // written to a temporary file first, then renamed over the old one
    fun writeText(f: File, text: String) {
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    fun writeJson(name: String, o: JSONObject) = writeText(file(name), o.toString(1) + "\n")

    private fun defaults(): JSONObject = try {
        JSONObject(assets.open("defaults.json").bufferedReader().readText())
    } catch (e: Exception) {
        JSONObject()
    }

    private fun newId(taken: Collection<String>): String {
        while (true) {
            val id = "p" + String.format(Locale.ROOT, "%06x", random.nextInt(0x1000000))
            if (id !in taken) return id
        }
    }

    private fun strings(a: JSONArray?): MutableList<String> {
        val out = mutableListOf<String>()
        if (a != null) for (i in 0 until a.length()) a.optString(i).trim().let { if (it.isNotEmpty()) out.add(it) }
        return out
    }

    private fun arr(items: List<String>) = JSONArray().also { a -> items.forEach { a.put(it) } }

    private fun profileOf(o: JSONObject, taken: Collection<String>): Profile {
        val links = LinkedHashMap<String, String>()
        for (p in Links.PROTOCOLS) o.optString(p).trim().let { if (it.isNotEmpty()) links[p] = it }
        val id = o.optString("id").takeIf { Regex("^p[0-9a-f]{6}$").matches(it) && it !in taken } ?: newId(taken)
        val mode = o.optString("mode").takeIf { it in Modes.ORDER } ?: Modes.ALL
        return Profile(id, o.optString("name").trim(), o.optBoolean("enabled", true), mode, links)
    }

    private fun listSettings(o: JSONObject?) = ListSettings(strings(o?.optJSONArray("entries")), strings(o?.optJSONArray("sources")),
        strings(o?.optJSONArray("dns")))

    // the list of the defaults
    fun defaultList(): ListSettings = listSettings(defaults().optJSONObject("list"))

    // the name of the app's Wi-Fi network: Wi-Fi Direct wants "DIRECT-" and two characters first
    private fun newShare(): ShareSettings {
        val abc = "abcdefghijkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        fun pick(n: Int) = (1..n).map { abc[random.nextInt(abc.length)] }.joinToString("")
        return ShareSettings(false, "DIRECT-${pick(2)}-XTunnel", pick(12))
    }

    // a copy of the settings; at the first start the defaults
    @Synchronized
    fun settings(): Settings {
        settings?.let { return it.copy() }
        val saved = readJson("settings.json")
        val d = defaults()
        val o = saved ?: d
        val profiles = mutableListOf<Profile>()
        val list = o.optJSONArray("profiles") ?: JSONArray()
        // what saved settings do not have yet comes from the defaults: a profile's mode by its name, the list
        val modes = HashMap<String, String>()
        d.optJSONArray("profiles")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { modes[it.optString("name")] = it.optString("mode") } }
        for (i in 0 until list.length()) list.optJSONObject(i)?.let {
            if (!it.has("mode")) it.put("mode", modes[it.optString("name")] ?: Modes.ALL)
            profiles.add(profileOf(it, profiles.map { p -> p.id }))
        }
        // one profile at most is on: the first enabled one
        profiles.firstOrNull { it.enabled }?.let { on -> profiles.forEach { it.enabled = it === on } }
        val manual = o.optString("manual")
        val dns = strings(o.optJSONArray("dns")).ifEmpty { strings(d.optJSONArray("dns")) }.ifEmpty { mutableListOf("1.1.1.1") }
        val sh = o.optJSONObject("share")
        val share = if (sh != null && sh.optString("name").startsWith("DIRECT-") && sh.optString("password").length >= 8)
            ShareSettings(sh.optBoolean("enabled"), sh.optString("name"), sh.optString("password")) else newShare()
        val s = Settings(profiles, o.optString("choice", "auto") != "manual", manual, listSettings(o.optJSONObject("list") ?: d.optJSONObject("list")), dns, share)
        settings = s
        if (saved == null) save(s)
        return s.copy()
    }

    @Synchronized
    fun save(s: Settings) {
        settings = s.copy()
        val list = JSONArray()
        for (p in s.profiles) {
            val o = JSONObject().put("id", p.id).put("name", p.name).put("enabled", p.enabled).put("mode", p.mode)
            for ((k, v) in p.links) o.put(k, v)
            list.put(o)
        }
        writeJson("settings.json", JSONObject().put("profiles", list).put("choice", if (s.auto) "auto" else "manual")
            .put("manual", s.manual)
            .put("list", JSONObject().put("entries", arr(s.list.entries)).put("sources", arr(s.list.sources)).put("dns", arr(s.list.dns)))
            .put("dns", arr(s.dns))
            .put("share", JSONObject().put("enabled", s.share.enabled).put("name", s.share.name).put("password", s.share.password)))
    }

    // a link scanned from a server page: it goes into the profile of its name (the page's NAME, NAME-xhttp,
    // NAME-hysteria2), replacing that profile's link of the same transport, or into a new profile (it carries
    // everything, the profile's dialog changes that; it is on only when no other profile is). The message for the
    // user, and whether the settings changed.
    @Synchronized
    fun importLink(link: String): Pair<String, Boolean> {
        val text = link.trim()
        val proto = Links.transport(text)
            ?: return Pair("Not a link of a server page: vless:// (TCP + Vision or XHTTP) or hysteria2://", false)
        val o = Links.outbound(proto, text)
        val name = Links.profileName(text)
        val title = "$name: ${Links.TITLES[proto]}"
        if (o.error.isNotEmpty()) return Pair("$title: ${o.error}", false)
        val s = settings()
        val p = s.profiles.firstOrNull { it.name == name }
        if (p != null && p.links[proto] == text) return Pair("$title is already there", false)
        val added = if (p == null) {
            s.profiles.add(Profile(newId(s.profiles.map { it.id }), name, s.enabled == null, Modes.ALL, linkedMapOf(proto to text)))
            "$title added (new profile)"
        } else {
            val had = p.links.containsKey(proto)
            p.links[proto] = text
            if (had) "$title replaced" else "$title added"
        }
        save(s)
        log("profiles: $added")
        return Pair(added, true)
    }

    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    // a line of app.log (kept below 256 KB: the older half goes)
    @Synchronized
    fun log(msg: String) {
        val f = file("app.log")
        try {
            if (f.length() > 256 * 1024) {
                val t = f.readText()
                f.writeText(t.substring(t.indexOf('\n', t.length / 2) + 1))
            }
            f.appendText("${stamp.format(Date())} $msg\n")
        } catch (e: Exception) {
        }
    }

    fun tail(name: String, lines: Int): String = try {
        file(name).readLines().takeLast(lines).joinToString("\n")
    } catch (e: Exception) {
        ""
    }
}
