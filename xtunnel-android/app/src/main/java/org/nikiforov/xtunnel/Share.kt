package org.nikiforov.xtunnel

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Parcelable

// The app's Wi-Fi network: a Wi-Fi Direct group with the phone as its owner, a WPA2 network that any device joins
// with the name and password of the settings (Android 10 and newer; older ones choose their own, shown on the
// page); Android's DHCP server gives the devices their addresses. Android forwards nothing from the group: its
// devices reach the Internet only through the proxy of the app on the group's address (Configs.SHARE_PORT), with
// the rules of the tunnel. changed(address) is called on the handler's thread with the address of the group, ""
// while it is not formed. The state for the page is XTunnel.share.
@SuppressLint("MissingPermission")                   // NEARBY_WIFI_DEVICES / ACCESS_FINE_LOCATION: asked by the page
class Share(private val context: Context, private val handler: Handler, private val changed: (String) -> Unit) {
    private val mgr: WifiP2pManager? = context.getSystemService(WifiP2pManager::class.java)
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var name = ""
    private var password = ""
    private var address = ""
    private var running = false
    private var creating = false                     // a request to make the group is out
    private var removed = false                      // a group of before was removed once for ours
    private var logged = ""
    private val retry = Runnable { create() }
    private val stuck = Runnable { if (running && creating && address.isEmpty()) lost("the Wi-Fi network did not come up") }

    fun start(name: String, password: String) {
        this.name = name
        this.password = password
        running = true
        state("", 0, "")
        val m = mgr ?: return state("", 0, "Wi-Fi Direct is not available on this phone")
        val ch = try {
            m.initialize(context, handler.looper) { if (running) lost("the Wi-Fi Direct service went away") }
        } catch (e: Exception) {
            return state("", 0, "Wi-Fi Direct: ${e.message}")
        }
        channel = ch
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = event(i)
        }
        val f = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, f, null, handler, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(r, f, null, handler)
        receiver = r
        handler.post(retry)
    }

    fun stop() {
        running = false
        handler.removeCallbacks(retry)
        handler.removeCallbacks(stuck)
        receiver?.let { try { context.unregisterReceiver(it) } catch (e: Exception) {} }
        receiver = null
        val ch = channel ?: return
        try {
            mgr?.removeGroup(ch, null)
        } catch (e: Exception) {
        }
        if (Build.VERSION.SDK_INT >= 27) ch.close()
        channel = null
        Store.log("share: the Wi-Fi network is off")
    }

    private fun state(address: String, devices: Int, error: String, group: WifiP2pGroup? = null) {
        if (!running) return
        XTunnel.share = XTunnel.Share(group?.networkName ?: name, group?.passphrase ?: password, address, devices, error)
        XTunnel.changed()
        if (address != this.address) {
            this.address = address
            changed(address)
        }
    }

    // the group is not there: made again in 30 s
    private fun lost(why: String) {
        creating = false
        if (why != logged) Store.log("share: $why")
        logged = why
        state("", 0, why)
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, 30000)
    }

    private fun reason(code: Int) = when (code) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported"
        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "no service requests"
        else -> "error $code"
    }

    // the group of the settings; a group that is there already (of an earlier run, or one Android keeps) is
    // removed first
    private fun create() {
        val m = mgr ?: return
        val ch = channel ?: return
        if (!running || creating || address.isNotEmpty()) return
        creating = true
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Store.log("share: making the Wi-Fi network $name")
                handler.removeCallbacks(stuck)
                handler.postDelayed(stuck, 20000)
            }

            override fun onFailure(code: Int) {
                if (!running) return
                if (code == WifiP2pManager.BUSY && !removed) {
                    removed = true
                    m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            creating = false
                            handler.postDelayed(retry, 1000)
                        }

                        override fun onFailure(c: Int) = lost("the Wi-Fi network could not be made: ${reason(code)}")
                    })
                    return
                }
                lost("the Wi-Fi network could not be made: ${reason(code)}; Wi-Fi has to be on")
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 29)
                m.createGroup(ch, WifiP2pConfig.Builder().setNetworkName(name).setPassphrase(password).build(), listener)
            else m.createGroup(ch, listener)
        } catch (e: SecurityException) {
            creating = false
            state("", 0, "the app may not use Wi-Fi Direct: allow it the access to nearby devices")
        } catch (e: Exception) {
            lost("Wi-Fi Direct: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun <T : Parcelable> extra(i: Intent, key: String, c: Class<T>): T? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(key, c) else i.getParcelableExtra(key)

    private fun event(i: Intent) {
        if (!running) return
        when (i.action) {
            WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION ->
                if (i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, 0) != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                    creating = false
                    state("", 0, "Wi-Fi is off: the network needs it on")
                } else if (address.isEmpty() && !creating) {
                    handler.removeCallbacks(retry)
                    handler.postDelayed(retry, 1000)
                }
            WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                val info = extra(i, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                val group = extra(i, WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java)
                if (info != null && info.groupFormed && info.isGroupOwner && info.groupOwnerAddress != null) {
                    creating = false
                    logged = ""
                    val a = info.groupOwnerAddress.hostAddress ?: ""
                    if (a != address) Store.log("share: the Wi-Fi network ${group?.networkName ?: name} is up, the proxy at $a:${Configs.SHARE_PORT}")
                    state(a, group?.clientList?.size ?: 0, "", group)
                } else if (address.isNotEmpty()) {
                    lost(if (info?.groupFormed == true) "the phone joined another Wi-Fi Direct group" else "the Wi-Fi network went down; it is made again")
                }
            }
        }
    }
}
