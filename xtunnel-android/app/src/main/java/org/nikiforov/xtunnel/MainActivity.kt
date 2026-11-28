package org.nikiforov.xtunnel

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings as SystemSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

// The page: the switch of the tunnel, the kill switch, the links of the enabled profile with their measurements and
// the active one, the profiles (added from the QR codes of a server page, one on at a time, each with what it
// carries), the list, the app's Wi-Fi network, the log
class MainActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var power: FrameLayout
    private lateinit var powerIcon: ImageView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var lockdown: TextView
    private lateinit var links: LinearLayout
    private lateinit var profiles: LinearLayout
    private lateinit var listInfo: TextView
    private lateinit var decision: TextView
    private lateinit var auto: Switch
    private lateinit var shareSwitch: Switch
    private lateinit var shareInfo: TextView
    private lateinit var shareQr: ImageView
    private var qrText = ""
    private var building = false
    private val refresh = { render() }

    private fun dp(v: Float) = Ui.dp(this, v)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Store.init(this)
        val scroll = ScrollView(this).apply { isFillViewport = true; setBackgroundColor(getColor(R.color.bg)) }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16f), dp(8f), dp(16f), dp(24f)) }
        scroll.addView(root)
        // edge to edge: the bars' insets as padding
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val i = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(android.view.WindowInsets.Type.systemBars()).let { intArrayOf(it.left, it.top, it.right, it.bottom) }
            else @Suppress("DEPRECATION") intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            v.setPadding(i[0], i[1], i[2], i[3])
            insets
        }
        setContentView(scroll)
        build()
    }

    override fun onStart() {
        super.onStart()
        XTunnel.listen(refresh)
        render()
    }

    override fun onStop() {
        XTunnel.unlisten(refresh)
        super.onStop()
    }

    private fun switch(label: String, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 15f
        setTextColor(getColor(R.color.text))
        minHeight = dp(48f)
        setOnCheckedChangeListener { _, on -> if (!building) onChange(on) }
    }

    private fun build() {
        root.addView(Ui.text(this, getString(R.string.app_name), 28f, R.color.text, true).apply { setPadding(dp(4f), dp(12f), 0, dp(4f)) })

        val circle = dp(136f)
        power = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { toggle() }
            contentDescription = getString(R.string.connect)
        }
        powerIcon = ImageView(this).apply { setImageResource(R.drawable.ic_power) }
        power.addView(powerIcon, FrameLayout.LayoutParams(dp(56f), dp(56f), Gravity.CENTER))
        root.addView(power, LinearLayout.LayoutParams(circle, circle).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16f) })
        status = Ui.text(this, "", 20f, R.color.text, true).apply { gravity = Gravity.CENTER; setPadding(0, dp(14f), 0, 0) }
        root.addView(status)
        detail = Ui.text(this, "", 14f, R.color.text2).apply { gravity = Gravity.CENTER; setPadding(0, dp(4f), 0, 0) }
        root.addView(detail)

        val k = Ui.card(this, getString(R.string.kill_switch), root)
        k.addView(Ui.text(this, getString(R.string.kill_text), 13f, R.color.text2).apply { setPadding(0, dp(4f), 0, dp(4f)) })
        lockdown = Ui.text(this, "", 14f, R.color.text)
        k.addView(lockdown)
        k.addView(Ui.button(this, getString(R.string.vpn_settings)) {
            try {
                startActivity(Intent(SystemSettings.ACTION_VPN_SETTINGS))
            } catch (e: Exception) {
                toast(e.message ?: "")
            }
        })

        val l = Ui.card(this, getString(R.string.links), root)
        auto = switch(getString(R.string.auto)) { setAuto(it) }
        l.addView(auto)
        links = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        l.addView(links)
        decision = Ui.text(this, "", 13f, R.color.text2).apply { setPadding(0, dp(8f), 0, 0) }
        l.addView(decision)
        l.addView(Ui.button(this, getString(R.string.measure_now)) { measureNow() })

        val p = Ui.card(this, getString(R.string.profiles), root)
        profiles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        p.addView(profiles)
        p.addView(Ui.button(this, getString(R.string.add_qr)) { startActivity(Intent(this, ScanActivity::class.java)) })

        val r = Ui.card(this, getString(R.string.list), root)
        listInfo = Ui.text(this, "", 13f, R.color.text2).apply { setPadding(0, dp(4f), 0, dp(4f)) }
        r.addView(listInfo)
        r.addView(Ui.button(this, getString(R.string.edit_list)) { editList() })
        r.addView(Ui.button(this, getString(R.string.update_lists)) {
            if (XTunnel.phase != XTunnel.Phase.ON) toast(getString(R.string.connect_first))
            else XTunnelService.send(this, XTunnelService.LISTS)
        })

        val sh = Ui.card(this, getString(R.string.sharing), root)
        shareSwitch = switch(getString(R.string.share)) { setShare(it) }
        sh.addView(shareSwitch)
        shareInfo = Ui.text(this, "", 14f, R.color.text).apply { setPadding(0, dp(4f), 0, dp(4f)); setTextIsSelectable(true) }
        sh.addView(shareInfo)
        shareQr = ImageView(this)
        sh.addView(shareQr, LinearLayout.LayoutParams(dp(200f), dp(200f)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        sh.addView(Ui.text(this, getString(R.string.share_text), 13f, R.color.text2).apply { setPadding(0, dp(4f), 0, dp(4f)) })

        root.addView(Ui.button(this, getString(R.string.log)) { showLog() }.apply { setPadding(dp(4f), dp(16f), 0, 0) })
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun modeTitle(mode: String) = getString(when (mode) {
        Modes.LIST -> R.string.mode_list
        Modes.EXCEPT -> R.string.mode_except
        else -> R.string.mode_all
    })

    // ---- the state ----

    private fun render() {
        building = true
        val s = Store.settings()
        val phase = XTunnel.phase
        val on = phase == XTunnel.Phase.ON
        val blocked = on && XTunnel.blocked.isNotEmpty()
        power.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(getColor(when {
                blocked -> R.color.bad
                phase == XTunnel.Phase.ON -> R.color.good
                phase == XTunnel.Phase.OFF -> R.color.off
                else -> R.color.amber
            }))
        }
        powerIcon.setColorFilter(getColor(if (phase == XTunnel.Phase.OFF) R.color.text2 else R.color.on_accent))
        power.contentDescription = getString(if (phase == XTunnel.Phase.OFF) R.string.connect else R.string.disconnect)
        status.text = getString(when {
            blocked -> R.string.blocked
            phase == XTunnel.Phase.ON -> R.string.connected
            phase == XTunnel.Phase.STARTING -> R.string.connecting
            phase == XTunnel.Phase.STOPPING -> R.string.disconnecting
            else -> R.string.off
        })
        val err = if (blocked) XTunnel.blocked else XTunnel.error
        detail.setTextColor(getColor(if (err.isNotEmpty()) R.color.bad else R.color.text2))
        detail.text = when {
            err.isNotEmpty() -> err
            on && XTunnel.busy.isNotEmpty() -> "${XTunnel.activeText()}\n${XTunnel.busy}"
            on -> XTunnel.activeText()
            else -> getString(R.string.tap_to_connect)
        }

        val ld = XTunnel.lockdown
        lockdown.visibility = if (ld == null) View.GONE else View.VISIBLE
        lockdown.text = getString(if (ld == true) R.string.lockdown_on else R.string.lockdown_off)
        lockdown.setTextColor(getColor(if (ld == true) R.color.good else R.color.amber))

        auto.isChecked = s.auto
        val m = XTunnel.measured()
        val results = m.optJSONObject("clients")
        links.removeAllViews()
        val all = Configs.links(s).filter { it.enabled }
        if (all.isEmpty()) links.addView(Ui.text(this, getString(if (s.profiles.isEmpty()) R.string.no_profiles else R.string.no_profile_on), 14f, R.color.text2)
            .apply { setPadding(0, dp(8f), 0, dp(8f)) })
        for (li in all) {
            val active = on && li.tag == XTunnel.active
            val chosen = !s.auto && li.tag == s.manual
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52f)
                setPadding(0, dp(6f), 0, dp(6f))
                isClickable = true
                background = getDrawable(android.R.drawable.list_selector_background)
                setOnClickListener { choose(li) }
            }
            val mark = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (active) setColor(getColor(R.color.good))
                    else setStroke(dp(2f), getColor(if (chosen) R.color.accent else R.color.divider))
                }
            }
            row.addView(mark, LinearLayout.LayoutParams(dp(12f), dp(12f)).apply { marginEnd = dp(12f) })
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(Ui.text(this, "${li.profileName}: ${li.title}", 15f, R.color.text, active))
            val act = if (active) getString(R.string.active) else ""
            val r = results?.optJSONObject(li.tag)
            val (line, color) = when {
                li.error.isNotEmpty() -> Pair(getString(R.string.not_used, li.error), R.color.bad)
                r == null -> Pair(act.ifEmpty { getString(R.string.not_measured) }, R.color.text2)
                r.optBoolean("ok") -> Pair((if (act.isNotEmpty()) "$act · " else "") +
                    getString(R.string.speed, r.optLong("speed") / 1024, (r.optDouble("latency") * 1000).toLong()), R.color.text2)
                else -> Pair((if (act.isNotEmpty()) "$act · " else "") + getString(R.string.failed, r.optString("error")), R.color.bad)
            }
            col.addView(Ui.text(this, line, 13f, color))
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            links.addView(row)
        }
        val h = m.optJSONObject("health")
        decision.text = listOfNotNull(
            m.optString("decision").takeIf { it.isNotEmpty() }?.let { "${Ui.time(m.optLong("time"))} · $it" },
            h?.takeIf { !it.optBoolean("ok", true) }?.let { "${Ui.time(it.optLong("time"))} · ${getString(R.string.check_failed, XTunnel.label(it.optString("tag")), it.optString("decision"))}" }
        ).joinToString("\n")
        decision.visibility = if (decision.text.isEmpty()) View.GONE else View.VISIBLE

        val list = s.list
        val metas = list.sources.map { Lists.meta(it) }
        val fetched = Lists.fetched(list.sources)
        val none = getString(R.string.none)
        listInfo.text = listOfNotNull(
            if (!s.split) getString(R.string.list_unused) else null,
            getString(R.string.list_entries, list.entries.joinToString(", ").ifEmpty { none }),
            getString(R.string.list_sources, list.sources.joinToString(", ") { Lists.title(it) }.ifEmpty { none }),
            if (list.sources.isEmpty()) null else getString(R.string.list_counts, metas.sumOf { it?.optInt("ips") ?: 0 }, metas.sumOf { it?.optInt("domains") ?: 0 }) +
                ", " + (if (fetched > 0) getString(R.string.fetched, Ui.time(fetched)) else getString(R.string.not_fetched)),
            getString(R.string.list_dns, list.dns.joinToString(", ").ifEmpty { none }, s.dns.joinToString(", ")),
        ).plus(list.sources.zip(metas).mapNotNull { (u, x) -> x?.optString("error")?.takeIf { it.isNotEmpty() }?.let { getString(R.string.fetch_error, Lists.title(u), it) } })
            .joinToString("\n")

        profiles.removeAllViews()
        for ((n, p) in s.profiles.withIndex()) {
            if (n > 0) profiles.addView(Ui.divider(this))
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56f)
                isClickable = true
                isLongClickable = true
                background = getDrawable(android.R.drawable.list_selector_background)
                setOnClickListener { profileDialog(p) }
                setOnLongClickListener { remove(p); true }
            }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(Ui.text(this, p.name.ifEmpty { p.id }, 15f, R.color.text, true))
            col.addView(Ui.text(this, modeTitle(p.mode), 13f, R.color.accent))
            col.addView(Ui.text(this, Links.PROTOCOLS.filter { it in p.links }.joinToString(" · ") { Links.TITLES[it]!! }, 13f, R.color.text2))
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Switch(this).apply {
                isChecked = p.enabled
                contentDescription = p.name
                setOnCheckedChangeListener { _, v -> if (!building) setProfileOn(p.id, v) }
            })
            profiles.addView(row)
        }
        if (s.profiles.isNotEmpty()) profiles.addView(Ui.text(this, getString(R.string.profile_hint), 12f, R.color.text2).apply { setPadding(0, dp(4f), 0, 0) })

        shareSwitch.isChecked = s.share.enabled
        val st = XTunnel.share
        shareInfo.visibility = if (s.share.enabled) View.VISIBLE else View.GONE
        var qr = ""
        shareInfo.setTextColor(getColor(R.color.text))
        shareInfo.text = when {
            !s.share.enabled -> ""
            !on || st == null -> getString(R.string.share_network, s.share.name, s.share.password) + "\n" + getString(R.string.share_off)
            else -> {
                qr = wifiCode(st.name, st.password)
                getString(R.string.share_network, st.name, st.password) + "\n" + when {
                    st.error.isNotEmpty() -> st.error.also { shareInfo.setTextColor(getColor(R.color.bad)) }
                    st.address.isEmpty() -> getString(R.string.share_wait)
                    XTunnel.shareProxy.isNotEmpty() -> XTunnel.shareProxy.also { shareInfo.setTextColor(getColor(R.color.bad)) }
                    else -> getString(R.string.share_proxy, st.address, Configs.SHARE_PORT, st.devices)
                }
            }
        }
        if (qr != qrText) {
            qrText = qr
            shareQr.setImageBitmap(if (qr.isEmpty()) null else qrBitmap(qr, dp(200f)))
        }
        shareQr.visibility = if (qr.isEmpty()) View.GONE else View.VISIBLE
        building = false
    }

    // the QR code a phone's camera joins a Wi-Fi network with
    private fun wifiCode(name: String, password: String): String {
        fun esc(v: String) = v.replace(Regex("([\\\\;,:\"])"), "\\\\$1")
        return "WIFI:T:WPA;S:${esc(name)};P:${esc(password)};;"
    }

    private fun qrBitmap(text: String, size: Int): Bitmap? = try {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size) { i -> if (m.get(i % size, i / size)) Color.BLACK else Color.WHITE }
        Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    } catch (e: Exception) {
        null
    }

    // ---- actions ----

    private fun toggle() {
        when (XTunnel.phase) {
            XTunnel.Phase.OFF -> {
                val ask = VpnService.prepare(this)
                if (ask != null) startActivityForResult(ask, 1) else connect()
            }
            else -> XTunnelService.send(this, XTunnelService.DISCONNECT)
        }
    }

    @Deprecated("the platform's API")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == 1 && result == RESULT_OK) connect()
        else if (request == 1) toast(getString(R.string.not_permitted))
    }

    private fun connect() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        XTunnelService.send(this, XTunnelService.CONNECT)
    }

    private fun changed(f: (Settings) -> Unit) {
        val s = Store.settings()
        f(s)
        Store.save(s)
        XTunnelService.send(this, XTunnelService.APPLY)
        render()
    }

    // off: the link in use becomes the choice by hand
    private fun setAuto(on: Boolean) = changed { s ->
        s.auto = on
        if (!on && XTunnel.active.isNotEmpty()) s.manual = XTunnel.active
    }

    // one profile on at a time: turning one on turns the others off
    private fun setProfileOn(id: String, on: Boolean) = changed { s ->
        if (on) s.enable(id) else s.profiles.firstOrNull { it.id == id }?.enabled = false
    }

    private fun choose(li: LinkInfo) {
        val s = Store.settings()
        if (s.auto) return toast(getString(R.string.auto_hint))
        if (!li.enabled || li.error.isNotEmpty()) return toast(getString(R.string.not_usable))
        changed { it.manual = li.tag }
    }

    private fun measureNow() {
        if (XTunnel.phase != XTunnel.Phase.ON) return toast(getString(R.string.connect_first))
        XTunnelService.send(this, XTunnelService.MEASURE)
    }

    // what goes through the profile
    private fun profileDialog(p: Profile) {
        val group = RadioGroup(this).apply { setPadding(dp(20f), dp(8f), dp(20f), 0) }
        for ((i, mode) in Modes.ORDER.withIndex()) group.addView(RadioButton(this).apply {
            id = i + 1
            text = modeTitle(mode)
            textSize = 16f
            minHeight = dp(48f)
            isChecked = p.mode == mode
        })
        AlertDialog.Builder(this).setTitle(getString(R.string.mode_title, p.name.ifEmpty { p.id })).setView(group)
            .setPositiveButton(R.string.save) { _, _ ->
                val mode = Modes.ORDER.getOrNull(group.checkedRadioButtonId - 1) ?: return@setPositiveButton
                if (mode != p.mode) changed { s -> s.profiles.firstOrNull { it.id == p.id }?.mode = mode }
            }
            .setNeutralButton(R.string.remove) { _, _ -> remove(p) }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun remove(p: Profile) {
        AlertDialog.Builder(this).setTitle(getString(R.string.remove_title, p.name))
            .setMessage(R.string.remove_text)
            .setPositiveButton(R.string.remove) { _, _ -> changed { s -> s.profiles.removeAll { it.id == p.id } } }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    // the list's entries and sources, the resolvers through the tunnel; Defaults fills in those of the app
    private fun editList() {
        val s = Store.settings()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20f), dp(8f), dp(20f), 0) }
        fun field(label: Int, lines: List<String>): EditText {
            box.addView(Ui.text(this, getString(label), 13f, R.color.text2).apply { setPadding(0, dp(10f), 0, dp(2f)) })
            val e = EditText(this).apply {
                setText(lines.joinToString("\n"))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                isSingleLine = false
                minLines = 2
                maxLines = 8
                textSize = 14f
                typeface = Typeface.MONOSPACE
            }
            box.addView(e)
            return e
        }
        val entries = field(R.string.entries_label, s.list.entries)
        val sources = field(R.string.sources_label, s.list.sources)
        val listDns = field(R.string.list_dns_label, s.list.dns)
        val dns = field(R.string.dns_label, s.dns)
        fun lines(e: EditText) = e.text.toString().split('\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val d = AlertDialog.Builder(this).setTitle(R.string.edit_list).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.save, null).setNeutralButton(R.string.defaults, null)
            .setNegativeButton(android.R.string.cancel, null).create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val def = Store.defaultList()
                entries.setText(def.entries.joinToString("\n"))
                sources.setText(def.sources.joinToString("\n"))
                listDns.setText(def.dns.joinToString("\n"))
            }
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val e = lines(entries)
                val src = lines(sources)
                val ld = lines(listDns)
                val od = lines(dns)
                val bad = e.firstOrNull { Lists.rule(it) == null }?.let { getString(R.string.bad_entry, it) }
                    ?: src.firstOrNull { !Lists.validSource(it) }?.let { getString(R.string.bad_source, it) }
                    ?: (ld + od).firstOrNull { !Lists.validAddress(it) }?.let { getString(R.string.bad_address, it) }
                    ?: if (od.isEmpty()) getString(R.string.need_dns) else null
                if (bad != null) return@setOnClickListener toast(bad)
                changed { st ->
                    st.list = ListSettings(e.toMutableList(), src.toMutableList(), ld.toMutableList())
                    st.dns.clear()
                    st.dns.addAll(od)
                }
                d.dismiss()
            }
        }
        d.show()
    }

    // the app's Wi-Fi network: Wi-Fi Direct needs the access to nearby devices (Android 13 and newer) or the
    // location permission (older ones)
    private val sharePermission get() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES else Manifest.permission.ACCESS_FINE_LOCATION

    private fun setShare(on: Boolean) {
        if (on && checkSelfPermission(sharePermission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(sharePermission), 3)
            return
        }
        changed { it.share.enabled = on }
    }

    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(request, permissions, results)
        // notifications allowed while the tunnel runs: the service posts its notification again (Android dropped the one
        // posted before the permission)
        if (request == 2) {
            if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED &&
                (XTunnel.phase == XTunnel.Phase.ON || XTunnel.phase == XTunnel.Phase.STARTING)) XTunnelService.send(this, XTunnelService.CONNECT)
            return
        }
        if (request != 3) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) changed { it.share.enabled = true }
        else {
            toast(getString(R.string.share_denied))
            render()
        }
    }

    private fun showLog() {
        val crash = Store.tail("crash.txt", 60)
        val text = (if (crash.isNotEmpty()) "crash.txt\n$crash\n\n" else "") +
            "app.log\n" + Store.tail("app.log", 150) + "\n\nxray.log\n" + Store.tail("xray.log", 80)
        val view = TextView(this).apply {
            this.text = text
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
        }
        val scroll = ScrollView(this).apply { addView(view) }
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        AlertDialog.Builder(this).setTitle(R.string.log).setView(scroll).setPositiveButton(android.R.string.ok, null).show()
    }
}
