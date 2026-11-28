package org.nikiforov.xtunnel

import android.os.Handler
import android.os.Looper
import org.json.JSONObject

// What the service is doing, for the page and the notification (read on the main thread, written by the service)
object XTunnel {
    enum class Phase { OFF, STARTING, ON, STOPPING }

    // the app's Wi-Fi network: its name, password, the address of the proxy, the devices in it, or why it is not up
    class Share(val name: String, val password: String, val address: String, val devices: Int, val error: String)

    @Volatile var phase = Phase.OFF
    @Volatile var error = ""                         // why the tunnel is off or a change was not applied
    @Volatile var blocked = ""                       // the tunnel is on and xray does not run: nothing passes, why
    @Volatile var active = ""                        // the active link of the running instance
    @Volatile var mode = Modes.ALL                   // what the enabled profile carries
    @Volatile var clients: List<Client> = emptyList()
    @Volatile var listed = 0                         // entries of the list in effect
    @Volatile var busy = ""                          // "measuring", "fetching the list"
    @Volatile var share: Share? = null               // while sharing is on
    @Volatile var shareProxy = ""                    // why the proxy of the app's Wi-Fi network does not listen
    @Volatile var lockdown: Boolean? = null          // Android's "Block connections without VPN" for this app (null: unknown)

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()

    fun listen(f: () -> Unit) = listeners.add(f)
    fun unlisten(f: () -> Unit) = listeners.remove(f)

    fun changed() {
        main.post { listeners.toList().forEach { it() } }
    }

    // "profile: transport" of a link, also of one not in use now
    fun label(tag: String) = clients.firstOrNull { it.tag == tag }?.label
        ?: Configs.links(Store.settings()).firstOrNull { it.tag == tag }?.let { "${it.profileName}: ${it.title}" } ?: tag

    // the active link and what goes through it
    fun activeText(sep: String = "\n"): String = label(active) + when (mode) {
        Modes.LIST -> "${sep}only what is in the list goes through it, the rest directly"
        Modes.EXCEPT -> "${sep}everything except the list goes through it"
        else -> ""
    }

    // the last measurements (measure.json): time, decision, clients { tag: result }, health
    fun measured(): JSONObject = Store.readJson("measure.json") ?: JSONObject()
}
