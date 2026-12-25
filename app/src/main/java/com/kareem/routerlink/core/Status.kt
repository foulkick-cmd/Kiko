package com.kareem.routerlink.core

import org.json.JSONArray
import org.json.JSONObject

/** DAL objects read from the router, keyed by oid. */
class Dump(val objects: Map<String, List<JSONObject>>) {
    /** First value found, searching the oids in order, then the key names in order (any depth). */
    fun find(vararg keys: String, oids: List<String> = objects.keys.toList()): String? {
        for (oid in oids) for (obj in objects[oid].orEmpty()) for (key in keys) {
            val v = search(obj, key)
            if (v != null && v.toString().isNotBlank()) return v.toString()
        }
        return null
    }

    private fun search(node: Any?, key: String): Any? {
        if (node is JSONObject) {
            val names = node.keys().asSequence().toList()
            names.firstOrNull { it.equals(key, true) }?.let { n ->
                val v = node.get(n)
                if (v !is JSONObject && v !== JSONObject.NULL) return v
            }
            for (n in names) search(node.get(n), key)?.let { return it }
        } else if (node is JSONArray) {
            for (i in 0 until node.length()) search(node.get(i), key)?.let { return it }
        }
        return null
    }
}

enum class Quality(val label: String) { EXCELLENT("Excellent"), GOOD("Good"), FAIR("Fair"), POOR("Poor") }

/** Common rules of thumb, not a standard. */
object Rating {
    fun rsrp(v: Double) = rate(v, -80.0, -90.0, -100.0)
    fun rsrq(v: Double) = rate(v, -10.0, -15.0, -20.0)
    fun sinr(v: Double) = rate(v, 20.0, 13.0, 0.0)
    private fun rate(v: Double, excellent: Double, good: Double, fair: Double) = when {
        v >= excellent -> Quality.EXCELLENT
        v >= good -> Quality.GOOD
        v >= fair -> Quality.FAIR
        else -> Quality.POOR
    }
}

class Signal(val rsrp: Double?, val rsrq: Double?, val sinr: Double?)

class CellStatus(
    val networkType: String?,
    val band: String?,
    val nrBand: String?,
    val cellId: String?,
    val pci: String?,
    val nrPci: String?,
    val rfcn: String?,
    val operator: String?,
    val lte: Signal,
    val nr: Signal,
    val wanIp: String?,
    /** The router reports that it has no cell; its zero and default readings are blanked. */
    val noService: Boolean = false,
    val dlBandwidth: String? = null,
    val ulBandwidth: String? = null
) {
    companion object {
        val OIDS = listOf("cellwan_status", "cardpage_status", "status")

        /** Values the router uses for "not available" (reported by others, unverified). */
        private fun number(text: String?, unavailable: Double? = null): Double? {
            val v = text?.let { Regex("-?\\d+(\\.\\d+)?").find(it)?.value?.toDoubleOrNull() } ?: return null
            return if (unavailable != null && v <= unavailable) null else v
        }

        fun from(dump: Dump): CellStatus {
            fun f(vararg keys: String) = dump.find(*keys, oids = OIDS)
            val lte = Signal(
                number(f("INTF_RSRP"), -140.0),
                number(f("INTF_RSRQ"), -240.0),
                number(f("INTF_SINR"))
            )
            val nr = Signal(number(f("NSA_RSRP"), -140.0), number(f("NSA_RSRQ"), -240.0), number(f("NSA_SINR")))
            val tech = f("INTF_Current_Access_Technology", "CurrentAccessTechnology")
            val nsaOn = f("NSA_Enable")?.lowercase() in listOf("true", "1")
            val cellId = f("INTF_Cell_ID")
            val link = f("INTF_Status")
            val noService = lte.rsrp == null && nr.rsrp == null && (cellId == "0" || link.equals("Down", true))
            fun live(value: String?) = if (noService) null else value
            return CellStatus(
                networkType = if (noService) "No service" else networkType(tech, nsaOn || nr.rsrp != null),
                band = live(f("INTF_Current_Band", "CurrentBand")),
                nrBand = live(f("NSA_Band")),
                cellId = live(cellId),
                pci = live(f("INTF_PhyCell_ID", "INTF_PCI")),
                nrPci = f("NSA_PCI", "NSA_PhyCellID")?.takeIf { nr.rsrp != null },
                rfcn = live(f("INTF_RFCN")),
                operator = live(operator(f("INTF_Network_In_Use", "NetworkInUse"))),
                lte = if (noService) Signal(null, null, null) else lte,
                nr = nr,
                wanIp = ipv4(f("INTF_IP_Address", "INTF_IPv4_Address", "WanIPAddress", "IPv4Address", "IPAddress"))
                    ?: cellularAddress(dump),
                noService = noService,
                dlBandwidth = live(f("INTF_Downlink_Bandwidth", "INTF_DL_Bandwidth")),
                ulBandwidth = live(f("INTF_Uplink_Bandwidth", "INTF_UL_Bandwidth"))
            )
        }

        private val ADDRESS_KEY = Regex("(?i)(.*_)?(ip|ipv4)_?(addr|address)?")
        private val NOT_OWN_ADDRESS = Regex("(?i)dns|gateway|gw|mask|server|lan")

        /**
         * Fallback while the firmware's field name is unknown: an address-like field in
         * cellwan_status, or inside an entry that is named as the cellular interface.
         */
        private fun cellularAddress(dump: Dump): String? {
            fun search(node: Any?, cellular: Boolean): String? {
                if (node is JSONArray) {
                    for (i in 0 until node.length()) search(node.get(i), cellular)?.let { return it }
                } else if (node is JSONObject) {
                    val keys = node.keys().asSequence().toList()
                    val inside = cellular || listOf("X_ZYXEL_SrvName", "X_ZYXEL_IfName", "Name", "Alias")
                        .any { Regex("(?i)cellular|wwan").containsMatchIn(node.optString(it)) }
                    if (inside) for (k in keys) {
                        if (ADDRESS_KEY.matches(k) && !NOT_OWN_ADDRESS.containsMatchIn(k)) {
                            ipv4(node.get(k).toString())?.let { return it }
                        }
                    }
                    for (k in keys) search(node.get(k), inside)?.let { return it }
                }
                return null
            }
            for (oid in OIDS) for (obj in dump.objects[oid].orEmpty()) {
                search(obj, oid == "cellwan_status")?.let { return it }
            }
            return null
        }

        private fun split(text: String?) =
            text.orEmpty().split(Regex("[,+;]+")).map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * A band listed twice is two carriers, so it is counted. The NR band field names one of
         * those already listed and is added only when the list does not have it.
         */
        fun bandList(band: String?, nrBand: String?): String? {
            val listed = split(band)
            val extra = split(nrBand).filter { n -> listed.none { it.equals(n, true) } }
            return (listed + extra).groupBy { it.lowercase() }.values
                .joinToString(" + ") { if (it.size > 1) "${it[0]} x${it.size}" else it[0] }
                .ifEmpty { null }
        }

        /** "n77: 647424, 100M" per carrier; empty unless bands and frequencies pair up. */
        fun carriers(band: String?, rfcn: String?, bandwidth: String?): List<String> {
            val bands = split(band)
            val frequencies = split(rfcn)
            val widths = split(bandwidth)
            if (bands.isEmpty() || bands.size != frequencies.size) return emptyList()
            return bands.indices.map { i ->
                "${bands[i]}: ${frequencies[i]}" + if (widths.size == bands.size) ", ${widths[i]}" else ""
            }
        }

        /** "Current_<name>_<code>" with empty parts when there is no network. */
        fun operator(text: String?): String? {
            if (text == null || !text.startsWith("Current_", true)) return text
            return text.substring(8).split('_').filter { it.isNotBlank() }.joinToString(" ").ifEmpty { null }
        }

        /** LAN addresses of the router itself are not a WAN address. */
        private fun ipv4(text: String?): String? = text
            ?.takeIf { Regex("(\\d{1,3}\\.){3}\\d{1,3}").matches(it) && it != "0.0.0.0" && !it.startsWith("192.168.1.") }

        fun networkType(tech: String?, hasNrLeg: Boolean): String? {
            val t = tech?.uppercase()
            return when {
                t == null -> if (hasNrLeg) "5G NSA" else null
                "NSA" in t || "ENDC" in t || "EN-DC" in t -> "5G NSA"
                "LTE" in t || "4G" in t -> if (hasNrLeg) "5G NSA" else "4G"
                "NR" in t || "5G" in t -> "5G SA"
                else -> tech
            }
        }
    }
}

class Traffic(val name: String, val received: Long, val sent: Long, val named: Boolean = true)

/** Finds BytesReceived/BytesSent counters in a Traffic_Status reply (layout unverified). */
fun trafficCounters(objects: List<JSONObject>): List<Traffic> {
    val out = ArrayList<Traffic>()
    fun name(o: JSONObject?) = listOf("X_ZYXEL_SrvName", "X_ZYXEL_IfName", "Name", "Alias")
        .map { o?.optString(it).orEmpty() }.firstOrNull { it.isNotBlank() }

    fun walk(node: Any?, label: String, names: JSONArray?, index: Int) {
        if (node is JSONObject) {
            if (node.has("BytesReceived") && node.has("BytesSent")) {
                val n = name(node) ?: name(names?.optJSONObject(index))
                out.add(Traffic(n ?: "$label ${index + 1}", node.optLong("BytesReceived"), node.optLong("BytesSent"), n != null))
            }
            for (k in node.keys()) {
                val child = node.get(k)
                // Zyxel style: "ipIfaceSt" (counters) sits next to "ipIface" (names).
                if (child is JSONArray) {
                    for (i in 0 until child.length()) walk(child.get(i), k, node.optJSONArray(k.removeSuffix("St")), i)
                } else walk(child, k, null, 0)
            }
        }
    }
    objects.forEachIndexed { i, o -> walk(o, "Interface", null, i) }
    return out
}

/** The counters worth showing, under readable names. Unnamed and per-port entries are left out. */
fun usageRows(counters: List<Traffic>): List<Traffic> {
    val rows = LinkedHashMap<String, Traffic>()
    for (c in counters) {
        val lower = c.name.lowercase()
        val label = when {
            "cellular" in lower || "wwan" in lower -> "Cellular WAN"
            lower == "ethwan" -> "Ethernet WAN"
            lower == "default" -> "LAN (Default)"
            Regex("^eth\\d.*").matches(lower) || !c.named -> continue
            else -> c.name
        }
        val old = rows[label]
        rows[label] = Traffic(label, c.received + (old?.received ?: 0), c.sent + (old?.sent ?: 0))
    }
    return rows.values.sortedBy { it.name != "Cellular WAN" }
}
