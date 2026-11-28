package org.nikiforov.xtunnel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

// The tunnel: the TUN interface of VpnService (everything but the private networks; this app's own connections stay
// outside it) and xray on it. What the enabled profile carries (everything, only the list, everything except the
// list) goes through its active link, the rest directly. The kill switch: from the start until Disconnect the
// interface stays, whatever xray does; while xray does not run (a failed start, no enabled profile with a usable
// link) nothing passes, and the start is tried again every minute, at a change of the network or of the settings;
// what the profile carries is refused while its links fail, never sent directly. The steps on xray (start, settings, restarts) run one at a time on the
// worker thread, the long jobs (measurements, the minute check, the list fetch) one at a time on the side thread,
// so that a change of the settings does not wait for a measurement. After a start the links are measured and the
// fastest becomes active (automatic choice with two links or more); every minute while the screen is on the active
// link gets a small request (another one takes over when it does not answer); the measurement is
// repeated every hour off metered networks; the list is fetched daily through the tunnel. The app's Wi-Fi network
// (Share) runs while the tunnel is on and sharing is on.
class XTunnelService : VpnService() {
    companion object {
        const val CONNECT = "org.nikiforov.xtunnel.CONNECT"
        const val DISCONNECT = "org.nikiforov.xtunnel.DISCONNECT"
        const val APPLY = "org.nikiforov.xtunnel.APPLY"          // the settings changed
        const val MEASURE = "org.nikiforov.xtunnel.MEASURE"      // measure now
        const val LISTS = "org.nikiforov.xtunnel.LISTS"          // fetch the list now
        const val NOTIFY = "org.nikiforov.xtunnel.NOTIFY"        // post the notification again (notifications allowed)
        private const val NOTIFICATION = 1
        private const val CHANNEL = "xtunnel"
        private const val MINUTE = 60 * 1000L

        fun send(context: Context, action: String) {
            val i = Intent(context, XTunnelService::class.java).setAction(action)
            if (action == CONNECT) context.startForegroundService(i)
            else if (XTunnel.phase == XTunnel.Phase.ON || XTunnel.phase == XTunnel.Phase.STARTING || action == DISCONNECT) context.startService(i)
        }
    }

    private lateinit var thread: HandlerThread
    private lateinit var worker: Handler
    private lateinit var sideThread: HandlerThread
    private lateinit var side: Handler
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var inEffect: Config? = null   // null while nothing passes (xray does not run)
    @Volatile private var gen = 0                    // the instance of xray; work for an older one is dropped
    @Volatile private var startedAt = 0L
    @Volatile private var pending = false            // the measurement after a start, not made yet
    private var lastMeasure = 0L
    private var listsTried = 0L
    @Volatile private var network: Network? = null
    @Volatile private var online = false
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var screen: BroadcastReceiver? = null
    private var share: Share? = null
    private var shareKey = ""                        // the name and password of the network running
    @Volatile private var shareAddress = ""          // the address the proxy listens on ("": the network is not up)
    private val tick = Runnable { tick() }

    private val cm get() = getSystemService(ConnectivityManager::class.java)

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        thread = HandlerThread("xtunnel").also { it.start() }
        worker = Handler(thread.looper)
        sideThread = HandlerThread("xtunnel-jobs").also { it.start() }
        side = Handler(sideThread.looper)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            DISCONNECT -> disconnect("")
            APPLY -> worker.post { apply() }
            MEASURE -> side.post { measureNow() }
            LISTS -> side.post { lists(true) }
            NOTIFY -> worker.post { notifyState() }            // after a start in progress
            else -> connect()                        // CONNECT, the system's always-on VPN, a restart of the service
        }
        return START_STICKY
    }

    override fun onRevoke() {
        disconnect("")
    }

    override fun onDestroy() {
        if (XTunnel.phase != XTunnel.Phase.OFF) {
            Core.halt()
            cleanup("")
        }
        thread.quitSafely()
        sideThread.quitSafely()
        super.onDestroy()
    }

    // ---- start and stop ----

    // title: the state; text: the active link, or why nothing passes
    private fun notification(title: String, text: String = ""): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, XTunnelService::class.java).setAction(DISCONNECT), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_notification).setContentTitle(title)
            .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setOngoing(true).setShowWhen(false)
            .setContentIntent(open).setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, getString(R.string.disconnect), stop).build()).build()
    }

    // startForeground posts its notification through ActivityManager's queue, notify() at once: a notify() right after
    // it can be overtaken, so a running tunnel gets one startForeground with its state
    private fun foreground(n: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED)
            else startForeground(NOTIFICATION, n)
        } catch (e: Exception) {
            Store.log("no foreground notification: ${e.message}")
        }
    }

    private fun state(): Notification =
        if (XTunnel.blocked.isNotEmpty()) notification(getString(R.string.blocked), XTunnel.blocked)
        else notification(getString(R.string.connected), XTunnel.activeText())

    private fun notifyState() {
        if (XTunnel.phase != XTunnel.Phase.ON) return
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, state())
    }

    private fun connect() {
        if (XTunnel.phase == XTunnel.Phase.ON) return foreground(state())
        foreground(notification(getString(R.string.connecting)))
        if (XTunnel.phase == XTunnel.Phase.STARTING) return
        XTunnel.phase = XTunnel.Phase.STARTING
        XTunnel.error = ""
        XTunnel.blocked = ""
        XTunnel.changed()
        worker.post { start() }
    }

    private fun establish(): ParcelFileDescriptor? {
        val b = Builder().setSession(getString(R.string.app_name)).setMtu(Configs.MTU)
            .addAddress(Configs.TUN_ADDRESS, Configs.TUN_PREFIX).addAddress(Configs.TUN_ADDRESS6, 126).addDnsServer(Configs.TUN_DNS)
        for ((a, p) in Configs.routes4()) b.addRoute(a, p)
        for (r in Configs.ROUTES6) r.split('/').let { b.addRoute(it[0], it[1].toInt()) }
        b.addDisallowedApplication(packageName)
        if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
        b.setConfigureIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        return b.establish()
    }

    // the interface first: from then on nothing goes around the tunnel, xray running or not
    private fun start() {
        if (XTunnel.phase != XTunnel.Phase.STARTING) return
        val fd = try {
            establish()
        } catch (e: Exception) {
            return failed("the TUN interface: ${e.message}")
        } ?: return failed(getString(R.string.not_permitted))
        if (XTunnel.phase != XTunnel.Phase.STARTING) {        // disconnected meanwhile
            fd.close()
            return
        }
        tun = fd
        XTunnel.phase = XTunnel.Phase.ON
        lockdown()
        File(Store.dir, "xray.log").writeText("")
        lastMeasure = XTunnel.measured().optLong("time")
        watch()
        shareSync()
        revive("started")
        // after the measurement (a change of the list restarts xray; the same links are not measured again)
        side.postDelayed({ lists(false) }, 6000)
    }

    // Android's "Block connections without VPN" for this app: the kill switch while the app does not run
    private fun lockdown() {
        if (Build.VERSION.SDK_INT < 29) return
        val v = try { isLockdownEnabled } catch (e: Exception) { return }
        if (XTunnel.lockdown != v) {
            XTunnel.lockdown = v
            XTunnel.changed()
        }
    }

    // xray of the settings on the interface while it does not run (the start, a failed start, settings that gave
    // no usable link)
    private fun revive(why: String) {
        if (XTunnel.phase != XTunnel.Phase.ON || tun == null) return
        val s = Store.settings()
        val cfg = Configs.build(s, Store.dir, null, shareAddress) ?: return block(getString(R.string.no_links))
        val (c, err) = launch(cfg)
        if (XTunnel.phase != XTunnel.Phase.ON) return
        if (c == null) return block("xray did not start: $err")
        ran(c)
        XTunnel.blocked = ""
        Store.log("$why: ${c.clients.size} links, active ${XTunnel.activeText("; ")}" + if (c.split) "; the list ${c.listed} entries" else "")
        XTunnel.changed()
        notifyState()
        started()
    }

    // xray with cfg on the interface; when the proxy of the app's Wi-Fi network cannot listen, without it. The
    // configuration that runs, or null and the error
    private fun launch(cfg: Config): Pair<Config?, String> {
        val fd = tun ?: return Pair(null, "the interface is closed")
        val err = Core.run(cfg.json, fd.fd, Store.dir.path)
        if (err == null) {
            if (XTunnel.shareProxy.isNotEmpty() && cfg.share.isNotEmpty()) XTunnel.shareProxy = ""
            return Pair(cfg, "")
        }
        if (cfg.share.isNotEmpty()) {
            val plain = Configs.build(Store.settings(), Store.dir, cfg.active, "")
            if (plain != null && Core.run(plain.json, fd.fd, Store.dir.path) == null) {
                XTunnel.shareProxy = "the proxy does not listen on ${cfg.share}:${Configs.SHARE_PORT}: $err"
                Store.log(XTunnel.shareProxy)
                return Pair(plain, "")
            }
        }
        return Pair(null, err)
    }

    // xray does not run: the interface stays, nothing passes until a start succeeds
    private fun block(reason: String) {
        Core.halt()
        inEffect = null
        gen++
        pending = false
        XTunnel.clients = emptyList()
        XTunnel.active = ""
        if (XTunnel.blocked != reason) Store.log("nothing passes: $reason")
        XTunnel.blocked = reason
        XTunnel.changed()
        notifyState()
    }

    // xray runs cfg now
    private fun ran(cfg: Config) {
        inEffect = cfg
        gen++
        startedAt = System.currentTimeMillis()
        XTunnel.clients = cfg.clients
        XTunnel.active = cfg.active
        XTunnel.mode = cfg.mode
        XTunnel.listed = cfg.listed
    }

    // the interface could not be made: the tunnel is off
    private fun failed(msg: String) {
        Store.log("not started: $msg")
        XTunnel.phase = XTunnel.Phase.OFF
        XTunnel.error = msg
        XTunnel.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun disconnect(reason: String) {
        if (XTunnel.phase == XTunnel.Phase.OFF) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        XTunnel.phase = XTunnel.Phase.STOPPING
        XTunnel.changed()
        gen++
        // a measurement in progress ends at once once the instance is closed
        thread { Core.halt() }
        worker.postAtFrontOfQueue { cleanup(reason) }
    }

    private fun cleanup(reason: String) {
        side.removeCallbacksAndMessages(null)
        callback?.let { try { cm.unregisterNetworkCallback(it) } catch (e: Exception) {} }
        callback = null
        screen?.let { try { unregisterReceiver(it) } catch (e: Exception) {} }
        screen = null
        share?.stop()
        share = null
        shareAddress = ""
        Core.halt()
        tun?.close()
        tun = null
        inEffect = null
        XTunnel.clients = emptyList()
        XTunnel.active = ""
        XTunnel.busy = ""
        XTunnel.blocked = ""
        XTunnel.share = null
        XTunnel.shareProxy = ""
        XTunnel.phase = XTunnel.Phase.OFF
        XTunnel.error = reason
        Store.log("stopped" + if (reason.isNotEmpty()) ": $reason" else "")
        XTunnel.changed()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ---- the app's Wi-Fi network ----

    // up while the tunnel is on and sharing is on in the settings; its address (when the group is formed or gone)
    // goes into the configuration of xray for the proxy
    private fun shareSync() {
        val sh = Store.settings().share
        val want = XTunnel.phase == XTunnel.Phase.ON && sh.enabled
        val key = "${sh.name}\n${sh.password}"
        if (share != null && (!want || key != shareKey)) {
            share?.stop()
            share = null
            shareAddress = ""
            XTunnel.share = null
            XTunnel.shareProxy = ""
            XTunnel.changed()
        }
        if (want && share == null) {
            shareKey = key
            share = Share(this, worker) { address ->
                if (address != shareAddress) {
                    shareAddress = address
                    worker.post { apply() }
                }
            }.also { it.start(sh.name, sh.password) }
        }
    }

    // ---- the settings, the active link ----

    // the configuration built as the one in effect (its selector kept): when only the link changed, it is switched
    // without a restart; else xray restarts with the link wanted as the selector
    private fun apply() {
        if (XTunnel.phase != XTunnel.Phase.ON) return
        lockdown()
        shareSync()
        val old = inEffect ?: return revive("the settings changed")
        val s = Store.settings()
        val same = Configs.build(s, Store.dir, old.active, shareAddress) ?: return block(getString(R.string.no_links))
        val want = when {
            !s.auto && same.clients.any { it.tag == s.manual } -> s.manual
            same.clients.any { it.tag == XTunnel.active } -> XTunnel.active
            else -> same.active
        }
        if (same.json == old.json) {
            if (want != XTunnel.active) select(want)
            XTunnel.error = ""
            XTunnel.changed()
            return
        }
        restart(Configs.build(s, Store.dir, want, shareAddress) ?: same, "the settings changed")
        started()
        side.post { lists(false) }
    }

    // xray with cfg on the same interface; when cfg fails the configuration in effect comes back (when that fails
    // too, nothing passes)
    private fun restart(cfg: Config, why: String): Boolean {
        if (tun == null) return false
        val old = inEffect
        val (c, err) = launch(cfg)
        if (XTunnel.phase != XTunnel.Phase.ON) return false
        if (c == null) {
            if (old != null && launch(old).first != null) {
                XTunnel.error = "Not applied: $err"
                Store.log("not applied: $err")
                XTunnel.changed()
            } else block("xray did not start: $err")
            return false
        }
        ran(c)
        XTunnel.error = ""
        XTunnel.blocked = ""
        Store.log("xray restarted: $why, active ${XTunnel.activeText("; ")}")
        XTunnel.changed()
        notifyState()
        return true
    }

    // the override of the balancer "active": the link without a restart (from either thread: the library serializes
    // its calls)
    private fun select(tag: String): Boolean {
        val a = Core.ask("bo active $tag")
        if (a.firstOrNull() == "ok") {
            XTunnel.active = tag
            Store.log("active link: ${XTunnel.label(tag)}")
            XTunnel.changed()
            notifyState()
            return true
        }
        Store.log("could not make ${XTunnel.label(tag)} the active link: ${a.joinToString(" ")}")
        return false
    }

    private fun switchTo(tag: String, reason: String): Boolean {
        Store.writeJson("auto.json", JSONObject().put("active", tag).put("time", System.currentTimeMillis()).put("reason", reason))
        return select(tag)
    }

    // ---- measurements ----

    private fun auto() = Store.settings().auto

    // the automatic choice has something to choose: two links or more
    private fun many(cfg: Config) = auto() && cfg.clients.size >= 2

    private fun linksKey(cfg: Config) = cfg.clients.joinToString("\n") { "${it.tag} ${it.outbound}" }

    // the measurement after a start: in the automatic mode with two links or more, unless the same links were
    // measured after a start within 10 minutes
    private fun started() {
        val cfg = inEffect ?: return
        if (!many(cfg)) return
        val last = Store.readJson("measure.started")
        if (last != null && last.optString("links") == linksKey(cfg) && System.currentTimeMillis() - last.optLong("time") < 10 * MINUTE) return
        pending = true
        val g = gen
        side.postDelayed({ if (g == gen && pending && online) measure("pending") }, 5000)
    }

    private fun measure(what: String) {
        val cfg = inEffect ?: return
        val g = gen
        XTunnel.busy = getString(R.string.measuring)
        XTunnel.changed()
        val (results, _) = Measure.all(cfg.clients, XTunnel.active, auto(), what, { g == gen }) { tag, why -> g == gen && switchTo(tag, why) }
        XTunnel.busy = ""
        XTunnel.changed()
        if (g != gen) return
        lastMeasure = System.currentTimeMillis()
        if (what == "pending" && results.values.any { it.ok }) {
            pending = false
            Store.writeJson("measure.started", JSONObject().put("time", lastMeasure).put("links", linksKey(cfg)))
        }
    }

    private fun measureNow() {
        if (XTunnel.phase == XTunnel.Phase.ON) measure("now")
    }

    // every minute while the tunnel runs (on the side thread): xray started again while nothing passes; the checks
    // only while the screen is on
    private fun tick() {
        side.removeCallbacks(tick)
        if (XTunnel.phase != XTunnel.Phase.ON) return
        side.postDelayed(tick, MINUTE)
        lockdown()
        val cfg = inEffect
        if (cfg == null) {
            worker.post { if (inEffect == null) revive("started again") }
            return
        }
        if (!getSystemService(PowerManager::class.java).isInteractive || !online) return
        val many = many(cfg)
        val now = System.currentTimeMillis()
        if (pending && now - startedAt >= MINUTE) measure("pending")
        else if (many) {
            val g = gen
            Measure.health(cfg.clients, XTunnel.active) { tag, why -> g == gen && switchTo(tag, why) }
        }
        if (many && !pending && now - lastMeasure >= Measure.INTERVAL && !metered()) measure("")
        lists(false)
    }

    // the uplink: a change of the network the system's default traffic takes restarts xray (its connections, pooled
    // ones too, were made through the old one) and checks the active link; the screen turned on: a check at once.
    // The best network that is not a VPN: the owner of a VPN gets the VPN itself as its default network
    private fun watch() {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) = uplink(n)

            override fun onLost(n: Network) {
                if (n == network) online = false
            }
        }
        val req = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
        if (Build.VERSION.SDK_INT >= 31) cm.registerBestMatchingNetworkCallback(req, cb, worker) else cm.requestNetwork(req, cb, worker)
        callback = cb
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                side.removeCallbacks(tick)
                side.postDelayed(tick, 2000)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_ON), RECEIVER_NOT_EXPORTED)
        else registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_ON))
        screen = r
        side.postDelayed(tick, MINUTE)
    }

    private fun metered(): Boolean =
        network?.let { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false } ?: cm.isActiveNetworkMetered

    private fun uplink(n: Network) {
        val before = network
        network = n
        online = true
        val cfg = inEffect
        if (cfg == null) {
            if (before != n && XTunnel.phase == XTunnel.Phase.ON) revive("started again: the network changed")
            return
        }
        if (before == null || before == n) {
            if (pending && System.currentTimeMillis() - startedAt > 5000) side.post { if (pending) measure("pending") }
            return
        }
        restart(Configs.build(Store.settings(), Store.dir, XTunnel.active, shareAddress) ?: cfg, "the network changed")
        val g = gen
        side.post {
            val c = inEffect
            if (g == gen && c != null && many(c)) Measure.health(c.clients, XTunnel.active) { tag, why -> g == gen && switchTo(tag, why) }
        }
    }

    // ---- the list ----

    // daily while the list is in use (force: the page's button); a failed fetch is tried again after an hour, after 10
    // minutes while a source was never fetched
    private fun lists(force: Boolean) {
        val s = Store.settings()
        if (XTunnel.phase != XTunnel.Phase.ON || !s.split || s.list.sources.isEmpty()) return
        val now = System.currentTimeMillis()
        val fetched = Lists.fetched(s.list.sources)
        if (!force && (now - fetched < Lists.DAY || now - listsTried < (if (fetched == 0L) 10 else 60) * MINUTE || !online)) return
        listsTried = now
        XTunnel.busy = getString(R.string.updating_lists)
        XTunnel.changed()
        val (changed, report) = Lists.update(s.list.sources) { url, file -> through(url, file) || direct(url, file) }
        XTunnel.busy = ""
        Store.log("the list: $report" + if (changed) " (changed)" else "")
        XTunnel.changed()
        if (changed) worker.post { apply() }
    }

    // through the active link
    private fun through(url: String, file: File): Boolean =
        XTunnel.phase == XTunnel.Phase.ON && XTunnel.active.isNotEmpty() && Core.ask("fetch ${XTunnel.active} $url ${file.path}").firstOrNull()?.startsWith("ok ") == true

    // directly (this app's connections do not enter the tunnel)
    private fun direct(url: String, file: File): Boolean = try {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 30000
        c.readTimeout = 60000
        try {
            if (c.responseCode != 200) false
            else {
                file.parentFile?.mkdirs()
                c.inputStream.use { inp -> file.outputStream().use { out -> inp.copyTo(out) } }
                file.length() > 0
            }
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        false
    }
}
