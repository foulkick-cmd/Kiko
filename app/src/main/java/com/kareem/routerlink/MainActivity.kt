package com.kareem.routerlink

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.kareem.routerlink.core.*
import java.io.InterruptedIOException
import java.security.cert.CertificateException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

internal const val HOST = "192.168.1.1"

private enum class Tab(val label: String) { MONITOR("Monitor"), LOG("Log"), NETWORK("Network"), HELP("Troubleshoot"), DEVICE("Device"), DEBUG("Debug") }

class MainActivity : Activity() {
    private lateinit var store: Store
    private lateinit var phone: Phone
    private lateinit var transport: RouterTransport
    private lateinit var client: RouterClient
    private val log = DebugLog()

    /** One thread, so router requests never overlap. */
    private val worker = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private val unavailable = HashSet<String>()

    private lateinit var body: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var tabs: View
    private lateinit var banner: TextView
    private var tab = Tab.MONITOR
    private var titleTaps = 0
    private var screen = 0
    private var busy = false
    private var started = false
    private val poll = Runnable { refreshMonitor() }

    /** Last complete read; live updates refresh only cellwan_status on top of it. */
    private var lastFull: Dump? = null
    private var polls = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        phone = Phone(this)
        transport = RouterTransport(HOST, store, { phone.socket() }, { store.useHttp }) { log.add("Router certificate", it) }
        client = RouterClient(transport, log, store)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        root.addView(text("RouterLink", 22f, bold = true).apply {
            setOnClickListener {
                if (++titleTaps >= 5) {
                    titleTaps = 0
                    show(Tab.DEBUG)
                }
            }
        })
        val bar = LinearLayout(this)
        Tab.values().filter { it != Tab.DEBUG }.forEach { t -> bar.addView(button(t.label) { show(t) }) }
        tabs = HorizontalScrollView(this).apply { addView(bar) }
        root.addView(tabs)
        banner = text("", 14f).apply { visibility = View.GONE }
        root.addView(banner)
        body = column()
        scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        started = true
        val saved = store.password
        // Over HTTP, send the saved password by itself only to a router whose key is already known.
        if (saved != null && (!store.useHttp || store.rsaKey != null)) login(saved) else showLogin()
    }

    override fun onStop() {
        super.onStop()
        started = false
        ui.removeCallbacks(poll)
        // Free the router's session.
        worker.execute { runCatching { client.logout() } }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }

    // ---- plumbing

    private fun <T> task(label: String, work: () -> T, failed: () -> Unit = {}, done: (T) -> Unit) {
        // Background polls (no label) must not swallow button taps.
        if (label.isNotEmpty()) {
            busy = true
            message(label)
        }
        val from = screen
        worker.execute {
            val result = runCatching(work)
            ui.post {
                if (label.isNotEmpty()) busy = false
                if (isDestroyed) return@post
                result.onSuccess {
                    if (label.isNotEmpty()) message("")
                    done(it)
                }.onFailure {
                    // A background poll for a screen already left must not show an error on the new one.
                    if (label.isEmpty() && from != screen) return@onFailure
                    fail(it)
                    failed()
                }
            }
        }
    }

    private fun fail(e: Throwable) {
        log.add("Error: ${e.javaClass.simpleName}: ${e.message}")
        val text = when (e) {
            is AuthException, is ApiException, is CertificateChangedException -> e.message ?: "Error"
            is SSLException, is CertificateException ->
                "Secure connection to the router failed (${e.message}). Tap the title 5 times and share the log."
            else -> "Cannot reach the router at $HOST (${e.message}). Connect to the router's Wi-Fi. " +
                "If you are on it, turn off any VPN or DNS-changer app and mobile data, then try again."
        }
        message(text)
        if (e is AuthException) store.password = null
        if (!client.loggedIn && tab != Tab.DEBUG) showLogin()
    }

    private fun message(text: String) {
        banner.text = text
        banner.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun login(password: String) {
        task("Logging in…", {
            client.login("admin", password)
            transport.pinCertificate()
            store.password = password
        }) { show(tab) }
    }

    /** Reads the oids; ones the firmware rejects are skipped. */
    private fun read(oids: List<String>, skipKnownMissing: Boolean = false): Dump {
        val found = LinkedHashMap<String, List<org.json.JSONObject>>()
        for (oid in oids) {
            if (skipKnownMissing && oid in unavailable) continue
            try {
                found[oid] = client.dalGet(oid)
                unavailable.remove(oid)
            } catch (e: ApiException) {
                unavailable.add(oid)
            } catch (e: InterruptedIOException) {
                // One oid that never answers must not end the whole run. If nothing has
                // answered yet, the router itself is out of reach.
                if (found.isEmpty()) throw e
                unavailable.add(oid)
            }
        }
        return Dump(found)
    }

    private fun show(target: Tab) {
        tab = target
        screen++
        ui.removeCallbacks(poll)
        keepScreenOn(false)
        message("")
        body.removeAllViews()
        scroll.scrollTo(0, 0)
        tabs.visibility = if (client.loggedIn) View.VISIBLE else View.GONE
        if (!client.loggedIn && target != Tab.DEBUG) {
            showLogin()
            return
        }
        when (target) {
            Tab.MONITOR -> {
                body.addView(text("Loading…", 16f))
                refreshMonitor()
            }
            Tab.LOG -> showRouterLog()
            Tab.NETWORK -> showNetwork()
            Tab.HELP -> showHelp()
            Tab.DEVICE -> showDevice()
            Tab.DEBUG -> showDebug()
        }
    }

    private fun showLogin() {
        screen++
        ui.removeCallbacks(poll)
        keepScreenOn(false)
        tabs.visibility = View.GONE
        body.removeAllViews()
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        body.addView(text("Version $version", 13f))
        body.addView(text("Router admin password for $HOST", 16f))
        val password = input("Password", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        body.addView(password)
        body.addView(button("Connect") {
            if (password.text.isNotEmpty() && !busy) login(password.text.toString())
        })
        body.addView(button("Trust new router certificate") {
            confirm("Trust new certificate?", "Do this only on your own router's network. Your password is sent at the next login.") {
                store.fingerprint = null
                store.rsaKey = null
                message("Certificate forgotten. Tap Connect.")
            }
        })
        if (store.useHttp) {
            body.addView(text("HTTP mode is on.", 14f, bold = true))
            body.addView(button("Switch back to HTTPS") {
                store.useHttp = false
                message("")
                showLogin()
            })
        } else {
            body.addView(button("Use HTTP instead of HTTPS") {
                confirm(
                    "Use HTTP?",
                    "Only if HTTPS fails, and only on your own Wi-Fi. The password is still encrypted with the router's key, " +
                        "but the session is exposed to others on this network and the router's identity is not checked on the first login."
                ) {
                    store.useHttp = true
                    message("")
                    showLogin()
                }
            })
        }
    }

    // ---- Monitor

    private fun refreshMonitor() {
        if (!started || tab != Tab.MONITOR || !client.loggedIn) return
        val current = screen
        val live = store.liveMonitor
        // Everything else (addresses, data usage) changes slowly: read it every 30 s.
        val full = !live || lastFull == null || polls % LIVE_FULL_EVERY == 0
        polls++
        fun again() {
            ui.removeCallbacks(poll)
            ui.postDelayed(poll, if (store.liveMonitor) LIVE_MS else SLOW_MS)
        }
        val oids = if (full) CellStatus.OIDS + "Traffic_Status" else listOf("cellwan_status")
        task("", { read(oids, skipKnownMissing = true) }, { if (client.loggedIn) again() }) { dump ->
            if (current != screen) return@task
            val merged = if (full) dump.also { lastFull = it } else Dump(lastFull!!.objects + dump.objects)
            renderMonitor(merged)
            again()
        }
    }

    private fun keepScreenOn(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun renderMonitor(dump: Dump) {
        message("")
        body.removeAllViews()
        val s = CellStatus.from(dump)
        val live = store.liveMonitor
        keepScreenOn(live)
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        body.addView(button(if (live) "Live: on (every 2 s, screen stays on). Tap to stop" else "Live: off. Tap to start") {
            store.liveMonitor = !live
            polls = 0
            show(Tab.MONITOR)
        })
        body.addView(text("Updated $time", 13f))

        if (s.noService) body.addView(text("The router is not connected to a mobile cell. See Troubleshoot.", 15f, bold = true))
        val sa = s.networkType == "5G SA"
        val tiles = LinearLayout(this)
        tiles.addView(tile(if (sa) "5G SINR" else "LTE SINR", s.lte.sinr, s.lte.rsrp), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!sa && s.nr.rsrp != null) {
            tiles.addView(tile("5G NR SINR", s.nr.sinr, s.nr.rsrp), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        body.addView(tiles)

        row("Network type", s.networkType)
        row("Operator", s.operator)
        row("Band", CellStatus.bandList(s.band, s.nrBand))
        row("Cell ID", s.cellId)
        row("PCI", listOfNotNull(s.pci, s.nrPci?.let { "NR $it" }).joinToString(" / ").ifEmpty { null })
        val carriers = CellStatus.carriers(s.band, s.rfcn, s.dlBandwidth)
        if (carriers.isEmpty()) row("Frequency (RFCN)", s.rfcn)
        else carriers.forEachIndexed { i, carrier -> row(if (i == 0) "Carriers" else "", carrier) }
        s.ulBandwidth?.let { row("Uplink bandwidth", it) }
        signal(if (sa) "Signal" else "LTE signal", s.lte)
        if (s.nr.rsrp != null) signal("5G NR signal", s.nr)
        heading("Addresses")
        row("WAN IP", s.wanIp)
        row("Router LAN IP", HOST)
        row("This phone", phone.address())
        heading("Data usage (router counters, every 30 s)")
        val traffic = dump.objects["Traffic_Status"]?.let { usageRows(trafficCounters(it)) }.orEmpty()
        if (traffic.isEmpty()) row("Usage", null)
        traffic.forEach { row(it.name, "↓ ${size(it.received)}  ↑ ${size(it.sent)}") }
        if (dump.objects["cellwan_status"] == null) {
            body.addView(text("The router did not answer cellwan_status. Tap the title 5 times and send a Debug report.", 14f))
        }
    }

    /** Large SINR readout with RSRP under it, coloured by rating. */
    private fun tile(label: String, sinr: Double?, rsrp: Double?): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        box.addView(text(label, 15f, bold = true).apply { gravity = Gravity.CENTER })
        box.addView(text(sinr?.let { "%.1f".format(it) } ?: "—", 48f, bold = true).apply {
            gravity = Gravity.CENTER
            sinr?.let { setTextColor(colour(Rating.sinr(it))) }
        })
        box.addView(text("dB" + (sinr?.let { " · " + Rating.sinr(it).label } ?: ""), 14f).apply { gravity = Gravity.CENTER })
        box.addView(text("RSRP " + (rsrp?.let { "%.0f dBm".format(it) } ?: "—"), 20f, bold = true).apply {
            gravity = Gravity.CENTER
            rsrp?.let { setTextColor(colour(Rating.rsrp(it))) }
        })
        return box
    }

    private fun colour(q: Quality) = when (q) {
        Quality.EXCELLENT, Quality.GOOD -> GREEN
        Quality.FAIR -> AMBER
        Quality.POOR -> RED
    }

    private fun signal(title: String, s: Signal) {
        heading(title)
        metric("RSRP", s.rsrp, "dBm", s.rsrp?.let { Rating.rsrp(it) })
        metric("RSRQ", s.rsrq, "dB", s.rsrq?.let { Rating.rsrq(it) })
        metric("SINR", s.sinr, "dB", s.sinr?.let { Rating.sinr(it) })
    }

    private fun metric(name: String, value: Double?, unit: String, quality: Quality?) {
        val view = row(name, value?.let { "$it $unit (${quality?.label})" })
        quality?.let { view.setTextColor(colour(it)) }
    }

    private fun size(bytes: Long) = when {
        bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
        else -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    }

    // ---- Router log

    private fun showRouterLog() {
        val current = screen
        val paths = WebCalls.logPaths(CallStore.all(this))
        body.addView(button("Open router web page") {
            startActivity(Intent(this, WebActivity::class.java))
        })
        body.addView(button("Open in phone browser") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse((if (store.useHttp) "http://" else "https://") + "$HOST/")))
        })
        body.addView(text("If the in-app page stays blank, use the phone browser.", 13f))
        if (paths.isEmpty()) {
            body.addView(
                text(
                    "The app does not know this firmware's log request yet. Open the router web page, " +
                        "sign in and open the Log page: you can read the log there. Then come back; " +
                        "if the request is recognised, the log also appears on this tab.",
                    14f
                )
            )
            return
        }
        body.addView(button("Refresh") { show(Tab.LOG) })
        task("Reading log…", {
            paths.map { path ->
                val reply = client.get(path)
                path to if (reply.status in 200..299) WebCalls.formatLog(reply.body) else "HTTP ${reply.status}"
            }
        }) { replies ->
            if (current != screen) return@task
            replies.forEach { (path, log) ->
                heading(path.removePrefix("/cgi-bin/"))
                body.addView(text(log.takeLast(60_000).ifBlank { "Empty." }, 12f).apply {
                    typeface = Typeface.MONOSPACE
                    setTextIsSelectable(true)
                })
            }
        }
    }

    // ---- Network

    private val bandOids = Fields.BAND_OIDS + Fields.LOCK_OIDS + "cellwan_status"

    private fun showNetwork() {
        val current = screen
        task("Reading settings…", { read(bandOids) }) { dump ->
            if (current != screen) return@task
            val locks = Planner.activeLocks(dump)
            row(
                "Restrictions",
                if (locks.isNotEmpty()) locks.joinToString("\n")
                else if (Planner.locksReadable(dump)) "None" else null
            )
            body.addView(button("Revert all to Auto") { revert() })

            heading("Network mode")
            Mode.values().forEach { mode -> body.addView(button(mode.label) { change(mode.label) { Planner.mode(it, mode) } }) }

            heading("Band lock (Saudi bands)")
            val lte = SAUDI_LTE.map { it to CheckBox(this).apply { text = "B$it" } }
            val nr = SAUDI_NR.map { it to CheckBox(this).apply { text = "n$it" } }
            body.addView(text("LTE", 15f, bold = true))
            lte.chunked(4).forEach { group -> body.addView(line(group.map { it.second })) }
            body.addView(text("5G NR", 15f, bold = true))
            nr.chunked(4).forEach { group -> body.addView(line(group.map { it.second })) }
            body.addView(button("Apply band lock") {
                val l = lte.filter { it.second.isChecked }.map { it.first }.toSet()
                val n = nr.filter { it.second.isChecked }.map { it.first }.toSet()
                change("Band lock") { Planner.bands(it, l, n) }
            })

            heading("Cell lock")
            body.addView(
                text(
                    "Not available: the router's web interface offers no cell lock to this admin account.",
                    14f
                )
            )
        }
    }

    /** Reads fresh settings, shows what will happen, then writes. */
    private fun change(title: String, plan: (Dump) -> Plan) {
        if (busy) return
        task("Reading settings…", { plan(read(bandOids + Fields.APN_OIDS + Fields.SIM_OIDS)) }) { p ->
            val notes = p.problems.joinToString("\n")
            if (!p.possible) {
                info("$title: nothing changed", notes + "\n\nIf this looks wrong, send a Debug report.")
                return@task
            }
            val warning = "The mobile connection may drop. Use \"Revert all to Auto\" if it does not return."
            confirm(title, listOf(notes, warning).filter { it.isNotEmpty() }.joinToString("\n\n")) {
                task("Saving…", { p.writes.forEach { client.dalPut(it.oid, it.obj) } }) {
                    show(tab)
                    info(title, "Accepted by the router.")
                }
            }
        }
    }

    private fun revert() = change("Revert all to Auto") { Planner.revert(it) }

    // ---- Troubleshoot

    private fun showHelp() {
        body.addView(button("Run checks") { runChecks() })
        body.addView(text("Checks SIM, operator lock, registration, signal, APN, internet and locks.", 14f))
    }

    private fun runChecks() {
        if (busy) return
        val current = screen
        // Old results must not sit under a new error.
        body.removeAllViews()
        body.addView(button("Run checks") { runChecks() })
        task("Checking…", { Diagnosis.run(read(Fields.ALL_OIDS), phone.netTest()) }) { steps ->
            if (current != screen) return@task
            body.removeAllViews()
            body.addView(button("Run checks again") { runChecks() })
            val first = steps.firstOrNull { it.state == State.PROBLEM }
            body.addView(
                text(if (first == null) "No definite problem found." else "Problem found at: ${first.title}", 17f, bold = true)
            )
            steps.forEach { step ->
                val title = text("${step.title} — ${step.state}", 16f, bold = true)
                title.setTextColor(
                    when (step.state) {
                        State.OK -> GREEN
                        State.WARNING -> AMBER
                        State.PROBLEM -> RED
                        State.UNKNOWN -> Color.GRAY
                    }
                )
                body.addView(title)
                body.addView(text(step.message, 14f))
                step.fix?.let { fix -> body.addView(button(fix.label) { runFix(fix) }) }
            }
        }
    }

    private fun runFix(fix: Fix) {
        when (fix) {
            Fix.ENTER_PIN, Fix.SET_APN -> show(Tab.DEVICE)
            Fix.REVERT -> revert()
            Fix.RECONNECT -> reconnect()
            Fix.REBOOT -> reboot()
        }
    }

    // ---- Device

    private fun showDevice() {
        val current = screen
        task("Reading…", { read(CellStatus.OIDS + Fields.APN_OIDS + Fields.SIM_OIDS) }) { dump ->
            if (current != screen) return@task
            heading("IP address")
            row("WAN IP", CellStatus.from(dump).wanIp)
            val public = row("Public IP", "not checked")
            body.addView(button("Check public IP (asks api.ipify.org)") {
                task("Checking…", { phone.publicIp() }) { public.text = it }
            })
            body.addView(button("Reconnect cellular (new IP)") { reconnect() })
            body.addView(text("The operator decides whether you get a different address.", 14f))

            heading("SIM settings")
            row("APN", Planner.activeApn(dump))
            val apn = input("New APN", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            body.addView(apn)
            body.addView(button("Save APN") {
                val value = apn.text.toString().trim()
                if (value.isNotEmpty()) change("Set APN to $value (cellwan_mapn)") { Planner.apn(it, value) }
            })
            val pin = input("SIM PIN", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
            body.addView(pin)
            body.addView(button("Enter PIN") {
                val value = pin.text.toString()
                pin.text.clear()
                if (value.isNotEmpty()) change("Enter SIM PIN (3 wrong tries block the SIM)") { Planner.pin(it, value) }
            })

            heading("Router")
            body.addView(button("Reboot router") { reboot() })
            body.addView(button("Forget saved password and log out") {
                store.password = null
                task("Logging out…", { client.logout() }) { showLogin() }
            })
        }
    }

    private fun reconnect() {
        if (busy) return
        task("Reading…", { Planner.reconnect(read(Fields.RECONNECT_OIDS)) }) { pair ->
            if (pair == null) {
                confirm(
                    "Reconnect not available",
                    "No mobile-data switch was found on this firmware. Reboot the router instead? A reboot may also give a new IP."
                ) { sendReboot() }
                return@task
            }
            confirm("Reconnect cellular?", "Internet drops for a short time.") {
                task("Reconnecting…", {
                    val (off, on) = pair
                    client.dalPut(off.oid, off.obj)
                    Thread.sleep(5000)
                    turnOn(on)
                }) { message("Mobile data switched off and on again.") }
            }
        }
    }

    /** Leaving mobile data off is the worst outcome, so this write alone is retried. */
    private fun turnOn(on: Write) {
        var error: Exception? = null
        repeat(3) {
            try {
                client.get("/cgi-bin/UserLoginCheck")
                client.dalPut(on.oid, on.obj)
                return
            } catch (e: Exception) {
                error = e
                Thread.sleep(3000)
            }
        }
        throw ApiException("Mobile data may still be OFF (${error?.message}). Reboot the router or enable it in its web page.")
    }

    private fun reboot() = confirm("Reboot router?", "Wi-Fi and internet stop for a few minutes.") { sendReboot() }

    private fun sendReboot() {
        task("Rebooting…", { client.reboot() }) {
            showLogin()
            message("Reboot accepted. Wait a few minutes, rejoin the Wi-Fi, then tap Connect.")
        }
    }

    // ---- Debug

    private fun showDebug() {
        val output = text("", 11f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        fun refresh() {
            output.text = log.text().ifEmpty { "Log is empty." }
        }
        body.addView(button("Collect report") {
            val password = store.password
            if (password == null) message("Log in first. A failed login is already in the log below.")
            else task("Collecting…", {
                log.clear()
                log.add("RouterLink ${packageManager.getPackageInfo(packageName, 0).versionName}")
                runCatching { client.logout() }
                client.login("admin", password)
                read(Fields.ALL_OIDS)
                val calls = CallStore.all(this)
                // Also read whatever the router's own web page asked for.
                WebCalls.readable(calls).forEach { runCatching { client.get(it) } }
                log.add("Web page requests:\n" + calls.sorted().joinToString("\n"))
                discover()
            }) { if (tab == Tab.DEBUG) show(Tab.DEBUG) }
        })
        body.addView(button("Save to Downloads (full report)") { saveReport() })
        body.addView(button("Share") {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, log.text().takeLast(200_000))
            startActivity(Intent.createChooser(send, "Send Debug report"))
        })
        body.addView(button("Copy") {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("RouterLink log", log.text().takeLast(100_000)))
        })
        val path = input("GET path", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        path.setText("/cgi-bin/DAL?oid=cellwan_status")
        body.addView(path)
        body.addView(button("Send GET") {
            val p = path.text.toString().trim()
            if (p.startsWith("/")) task("Requesting…", { client.get(p) }) { refresh() }
        })
        body.addView(output)
        refresh()
    }

    /** Read-only search for cell lock, cell scan and AT access. */
    private fun discover() {
        val found = Discovery.crawl { path -> runCatching { client.fetch(path) }.getOrNull() }
        val probes = Discovery.probes(found.oids, Fields.ALL_OIDS)
        for (oid in probes) runCatching { client.get("/cgi-bin/DAL?oid=$oid") }
        // Added last so that shortening a long report never cuts it.
        log.add(
            "Discovery: ${found.files.size} web files read\n" +
                "Names found: ${found.oids.joinToString()}\n" +
                "cgi-bin endpoints: ${found.paths.joinToString()}\n" +
                "Read for cell lock: ${probes.joinToString()}"
        )
    }

    private fun saveReport() {
        if (Build.VERSION.SDK_INT < 29) {
            message("Saving needs Android 10 or later. Use Share.")
            return
        }
        val name = "routerlink-report-${System.currentTimeMillis() / 1000}.txt"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
        }
        try {
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openOutputStream(uri)!!.use { it.write(log.text().toByteArray()) }
            message("Saved to Downloads/$name")
        } catch (e: Exception) {
            message("Could not save the report: ${e.message}")
        }
    }

    // ---- views

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(24))
    }

    private fun text(value: String, size: Float, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setPadding(dp(8), dp(4), dp(8), dp(4))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun heading(value: String) = body.addView(text(value, 18f, bold = true))

    private fun row(name: String, value: String?): TextView {
        val right = text(value ?: "—", 15f).apply { gravity = Gravity.END }
        val line = LinearLayout(this)
        line.addView(text(name, 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f))
        line.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
        body.addView(line)
        return right
    }

    private fun line(views: List<View>) = LinearLayout(this).also { row ->
        views.forEach { row.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
        repeat(4 - views.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)) }
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun input(hintText: String, type: Int) = EditText(this).apply {
        hint = hintText
        inputType = type
        // Not setSingleLine(): it would remove password masking.
        maxLines = 1
    }

    private fun confirm(title: String, message: String, yes: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message)
            .setPositiveButton("Continue") { _, _ -> yes() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun info(title: String, message: String) {
        AlertDialog.Builder(this).setTitle(title).setMessage(message).setPositiveButton("OK", null).show()
    }

    private companion object {
        const val LIVE_MS = 2000L
        const val SLOW_MS = 5000L
        const val LIVE_FULL_EVERY = 15
        val GREEN = Color.rgb(46, 160, 67)
        val AMBER = Color.rgb(230, 145, 0)
        val RED = Color.rgb(219, 68, 55)
    }
}
