package com.kareem.routerlink.core

import org.json.JSONArray
import org.json.JSONObject

/*
 * Every write is read-modify-write and uses only field names and values that the router
 * itself returned. Apart from the APN (cellwan_mapn, seen in a Debug report), the field
 * names below are UNVERIFIED for V1.00(ACIR.0)C0; when none is present the change is
 * refused and nothing is sent. Writing has not been tested for any of them.
 */

val SAUDI_LTE = listOf(1, 3, 8, 20, 38, 40, 41)
val SAUDI_NR = listOf(1, 3, 8, 20, 28, 40, 41, 77, 78)

enum class Mode(val label: String) { AUTO("Auto"), LTE_ONLY("4G only"), NSA("4G+5G (NSA)"), SA("5G only (SA)") }

class Write(val oid: String, val obj: JSONObject)

class Plan(val writes: List<Write>, val problems: List<String>) {
    val possible get() = writes.isNotEmpty()
}

object Fields {
    val BAND_OIDS = listOf("cellwan_band", "cellwan_mode", "cellwan")
    /** The active APN. The older "cellular" object keeps a stale value and must not be used. */
    val APN_OIDS = listOf("cellwan_mapn")
    val SIM_OIDS = listOf("cellwan_sim", "cellwan_pin", "cellwan")
    val LOCK_OIDS = listOf("cellwan_lock", "cellwan_cell_lock", "cellwan_psrc")
    val RECONNECT_OIDS = listOf("cellwan", "cellwan_wan")
    val ALL_OIDS = (listOf("cellwan_status", "cardpage_status", "status", "Traffic_Status", "lan", "wan", "wwan") +
        BAND_OIDS + APN_OIDS + SIM_OIDS + LOCK_OIDS).distinct()

    val MODE = listOf("INTF_Preferred_Access_Technology", "Preferred_Access_Technology", "PreferredAccessTechnology")
    val MODE_SUPPORTED = listOf("INTF_Supported_Access_Technologies", "Supported_Access_Technologies", "INTF_Supported_Access_Technology", "SupportedAccessTechnologies")
    val BAND_AUTO = listOf("INTF_Band_Auto", "Band_Auto", "BandAuto", "Band_Auto_Selection", "BandAutoSelection")
    val LTE_SELECTED = listOf("INTF_Preferred_LTE_Band", "Preferred_LTE_Band", "LTE_Band", "LTEBand")
    val LTE_SUPPORTED = listOf("INTF_Supported_LTE_Bands", "Supported_LTE_Bands", "LTE_Supported_Band", "INTF_Supported_Bands")
    val NR_SELECTED = listOf("INTF_Preferred_NR_Band", "Preferred_NR_Band", "NR_Band", "NRBand")
    val NR_SUPPORTED = listOf("INTF_Supported_NR_Bands", "Supported_NR_Bands", "NR_Supported_Band", "INTF_Supported_Bands")
    val MIXED_SELECTED = listOf("INTF_Preferred_Bands", "Preferred_Bands", "INTF_Selected_Bands")
    val MIXED_SUPPORTED = listOf("INTF_Supported_Bands", "Supported_Bands")
    const val APN = "AP_APN"
    const val APN_MANUAL = "AP_ManualAPN"
    val PIN = listOf("PIN", "SIM_PIN", "USIM_PIN", "PINCode")
    val LOCK_ENABLE = listOf("Enable", "INTF_Enable", "CellLock_Enable", "PCILock_Enable")
    val LOCK_PCI = listOf("PCI", "PhyCellID", "INTF_PhyCell_ID")
    val LOCK_FREQ = listOf("EARFCN", "RFCN", "ARFCN", "INTF_RFCN")
    val WAN_ENABLE = listOf("DataEnable", "INTF_Enable", "Enable")
}

class Target(val oid: String, val index: Int, val key: String, val value: Any)

private fun keyIn(obj: JSONObject, candidates: List<String>): String? {
    val names = obj.keys().asSequence().toList()
    return candidates.firstNotNullOfOrNull { c -> names.firstOrNull { it.equals(c, true) } }
}

fun Dump.locate(oids: List<String>, keys: List<String>): Target? {
    for (oid in oids) objects[oid].orEmpty().forEachIndexed { i, obj ->
        val k = keyIn(obj, keys)
        if (k != null) return Target(oid, i, k, obj.get(k))
    }
    return null
}

/** Collects changes so that each router object is written once. */
private class Editor(private val dump: Dump) {
    private val edited = LinkedHashMap<Pair<String, Int>, JSONObject>()
    val problems = ArrayList<String>()

    fun set(t: Target, value: Any) {
        val obj = edited.getOrPut(t.oid to t.index) { JSONObject(dump.objects.getValue(t.oid)[t.index].toString()) }
        obj.put(t.key, value)
    }

    fun plan() = Plan(edited.map { Write(it.key.first, it.value) }, problems)
}

/** A boolean in the same style as the router's current value. */
fun asRouterBool(current: Any, value: Boolean): Any = when (current) {
    is Boolean -> value
    is Number -> if (value) 1 else 0
    else -> when (current.toString()) {
        "0", "1" -> if (value) "1" else "0"
        else -> value.toString()
    }
}

fun tokens(value: Any?): List<String> = when (value) {
    null -> emptyList()
    is JSONArray -> (0 until value.length()).map { value.get(it).toString() }
    else -> value.toString().split(Regex("[,;| ]+")).filter { it.isNotBlank() }
}

fun modeOf(token: String): Mode? {
    val t = token.uppercase()
    val five = "NR" in t || "5G" in t
    return when {
        "AUTO" in t -> Mode.AUTO
        "NSA" in t || "ENDC" in t || "EN-DC" in t -> Mode.NSA
        five && Regex("(^|[^A-Z])SA([^A-Z]|$)").containsMatchIn(t) -> Mode.SA
        !five && ("LTE" in t || "4G" in t) -> Mode.LTE_ONLY
        else -> null
    }
}

/** (isNr, number) for tokens such as "B3", "n78", "LTE_BC3", "NR5G_BAND_n78". */
fun bandOf(token: String, defaultNr: Boolean?): Pair<Boolean, Int>? {
    val number = Regex("(\\d+)$").find(token)?.value?.toIntOrNull() ?: return null
    val nr = when {
        Regex("(^|_)n\\d+$").containsMatchIn(token) || token.uppercase().startsWith("NR") -> true
        Regex("(^|_)(B|BC)\\d+$").containsMatchIn(token) || token.uppercase().startsWith("LTE") -> false
        else -> defaultNr ?: return null
    }
    return nr to number
}

private fun format(current: Any, supported: Any?, chosen: List<String>): Any {
    if (current is JSONArray) return JSONArray(chosen)
    val sample = listOf(current.toString(), (supported as? String).orEmpty())
    val delimiter = sample.firstNotNullOfOrNull { Regex("[,;|] ?| ").find(it)?.value } ?: ","
    return chosen.joinToString(delimiter)
}

object Planner {
    fun mode(dump: Dump, mode: Mode): Plan {
        val editor = Editor(dump)
        setMode(dump, editor, mode)
        return editor.plan()
    }

    private fun setMode(dump: Dump, editor: Editor, mode: Mode) {
        val selected = dump.locate(Fields.BAND_OIDS, Fields.MODE)
        if (selected == null) {
            editor.problems.add("Network mode setting not found on this firmware.")
            return
        }
        val supported = dump.locate(Fields.BAND_OIDS + "cellwan_status", Fields.MODE_SUPPORTED)
        val vocabulary = tokens(supported?.value) + selected.value.toString()
        val value = vocabulary.firstOrNull { modeOf(it) == mode }
        if (value == null) editor.problems.add("The router does not list a value for \"${mode.label}\".")
        else editor.set(selected, value)
    }

    fun bands(dump: Dump, lte: Set<Int>, nr: Set<Int>): Plan {
        val editor = Editor(dump)
        if (lte.isEmpty() && nr.isEmpty()) {
            editor.problems.add("Select at least one band.")
            return editor.plan()
        }
        var changed = false
        val mixed = dump.locate(Fields.BAND_OIDS, Fields.MIXED_SELECTED)
        if (mixed != null) {
            val supported = dump.locate(Fields.BAND_OIDS + "cellwan_status", Fields.MIXED_SUPPORTED)
            val all = (tokens(supported?.value) + tokens(mixed.value)).distinct()
            val chosen = all.filter { token ->
                val (isNr, n) = bandOf(token, null) ?: return@filter false
                val wanted = if (isNr) nr else lte
                // A family with nothing selected keeps what it has now.
                if (wanted.isEmpty()) token in tokens(mixed.value) else n in wanted
            }
            val matched = chosen.mapNotNull { bandOf(it, null) }
            report(editor, lte, matched.filter { !it.first }, "B")
            report(editor, nr, matched.filter { it.first }, "n")
            if (matched.any { (isNr, n) -> n in (if (isNr) nr else lte) }) {
                editor.set(mixed, format(mixed.value, supported?.value, chosen))
                changed = true
            }
        } else {
            if (lte.isNotEmpty()) changed = family(dump, editor, lte, false) || changed
            if (nr.isNotEmpty()) changed = family(dump, editor, nr, true) || changed
        }
        if (changed) dump.locate(Fields.BAND_OIDS, Fields.BAND_AUTO)?.let { editor.set(it, asRouterBool(it.value, false)) }
        return editor.plan()
    }

    private fun report(editor: Editor, wanted: Set<Int>, matched: List<Pair<Boolean, Int>>, prefix: String) {
        val missing = wanted - matched.map { it.second }.toSet()
        if (missing.isNotEmpty()) {
            editor.problems.add("Not listed by the router: " + missing.sorted().joinToString { "$prefix$it" })
        }
    }

    private fun family(dump: Dump, editor: Editor, wanted: Set<Int>, isNr: Boolean): Boolean {
        val name = if (isNr) "5G NR" else "LTE"
        val selected = dump.locate(Fields.BAND_OIDS, if (isNr) Fields.NR_SELECTED else Fields.LTE_SELECTED)
        if (selected == null) {
            editor.problems.add("$name band setting not found on this firmware.")
            return false
        }
        val supported = dump.locate(Fields.BAND_OIDS + "cellwan_status", if (isNr) Fields.NR_SUPPORTED else Fields.LTE_SUPPORTED)
        val chosen = (tokens(supported?.value) + tokens(selected.value)).distinct()
            .filter { val b = bandOf(it, isNr); b != null && b.first == isNr && b.second in wanted }
        report(editor, wanted, chosen.mapNotNull { bandOf(it, isNr) }, if (isNr) "n" else "B")
        if (chosen.isEmpty()) return false
        editor.set(selected, format(selected.value, supported?.value, chosen))
        return true
    }

    fun cellLockSupported(dump: Dump) = dump.locate(Fields.LOCK_OIDS, Fields.LOCK_PCI) != null &&
        dump.locate(Fields.LOCK_OIDS, Fields.LOCK_FREQ) != null &&
        dump.locate(Fields.LOCK_OIDS, Fields.LOCK_ENABLE) != null

    fun cellLock(dump: Dump, pci: Int, frequency: Int): Plan {
        val editor = Editor(dump)
        if (!cellLockSupported(dump)) {
            editor.problems.add("Cell lock not detected on this firmware.")
            return editor.plan()
        }
        val enable = dump.locate(Fields.LOCK_OIDS, Fields.LOCK_ENABLE)!!
        val p = dump.locate(Fields.LOCK_OIDS, Fields.LOCK_PCI)!!
        val f = dump.locate(Fields.LOCK_OIDS, Fields.LOCK_FREQ)!!
        editor.set(enable, asRouterBool(enable.value, true))
        editor.set(p, if (p.value is Number) pci else pci.toString())
        editor.set(f, if (f.value is Number) frequency else frequency.toString())
        return editor.plan()
    }

    /** Auto mode, automatic band selection and no cell lock; reports whatever cannot be done. */
    fun revert(dump: Dump): Plan {
        val editor = Editor(dump)
        setMode(dump, editor, Mode.AUTO)
        val auto = dump.locate(Fields.BAND_OIDS, Fields.BAND_AUTO)
        if (auto != null) {
            editor.set(auto, asRouterBool(auto.value, true))
        } else {
            var restored = false
            val pairs = listOf(
                Fields.MIXED_SELECTED to Fields.MIXED_SUPPORTED,
                Fields.LTE_SELECTED to Fields.LTE_SUPPORTED,
                Fields.NR_SELECTED to Fields.NR_SUPPORTED
            )
            for ((selectedKeys, supportedKeys) in pairs) {
                val selected = dump.locate(Fields.BAND_OIDS, selectedKeys) ?: continue
                val supported = dump.locate(Fields.BAND_OIDS + "cellwan_status", supportedKeys) ?: continue
                var all = tokens(supported.value)
                if (selectedKeys == Fields.LTE_SELECTED) all = all.filter { bandOf(it, false)?.first == false }
                if (selectedKeys == Fields.NR_SELECTED) all = all.filter { bandOf(it, true)?.first == true }
                if (all.isEmpty()) continue
                editor.set(selected, format(selected.value, supported.value, all))
                restored = true
            }
            if (!restored) editor.problems.add("Band selection setting not found on this firmware.")
        }
        dump.locate(Fields.LOCK_OIDS, Fields.LOCK_ENABLE)?.let { editor.set(it, asRouterBool(it.value, false)) }
        return editor.plan()
    }

    /** The APN of the first profile, which is the one in use. Blank when set to automatic. */
    fun activeApn(dump: Dump): String? = dump.objects["cellwan_mapn"]?.firstOrNull()
        ?.optString(Fields.APN)?.takeIf { it.isNotBlank() }

    fun apn(dump: Dump, apn: String): Plan {
        val editor = Editor(dump)
        val profile = dump.objects["cellwan_mapn"]?.firstOrNull()
        if (profile == null || !profile.has(Fields.APN)) editor.problems.add("APN setting not found on this firmware.")
        else {
            editor.set(Target("cellwan_mapn", 0, Fields.APN, profile.get(Fields.APN)), apn)
            if (profile.has(Fields.APN_MANUAL)) {
                val manual = profile.get(Fields.APN_MANUAL)
                editor.set(Target("cellwan_mapn", 0, Fields.APN_MANUAL, manual), asRouterBool(manual, true))
            }
        }
        return editor.plan()
    }

    fun pin(dump: Dump, pin: String): Plan {
        val editor = Editor(dump)
        val target = dump.locate(Fields.SIM_OIDS, Fields.PIN)
        if (!Regex("\\d{4,8}").matches(pin)) editor.problems.add("A PIN is 4 to 8 digits.")
        else if (target == null) editor.problems.add("PIN entry not found on this firmware. Use the router web page.")
        else editor.set(target, pin)
        return editor.plan()
    }

    /** Mobile data off then on. Returns null if no on/off switch is exposed. */
    fun reconnect(dump: Dump): Pair<Write, Write>? {
        val target = dump.locate(Fields.RECONNECT_OIDS, Fields.WAN_ENABLE) ?: return null
        val on = target.value.toString().lowercase()
        if (on != "true" && on != "1") return null
        fun write(value: Boolean) = Editor(dump).apply { set(target, asRouterBool(target.value, value)) }.plan().writes[0]
        return write(false) to write(true)
    }

    /** Settings that restrict what the router may connect to. */
    fun activeLocks(dump: Dump): List<String> {
        val out = ArrayList<String>()
        dump.locate(Fields.BAND_OIDS, Fields.MODE)?.let {
            val mode = modeOf(it.value.toString())
            if (mode != Mode.AUTO) out.add("Network mode is \"${mode?.label ?: it.value}\"")
        }
        dump.locate(Fields.BAND_OIDS, Fields.BAND_AUTO)?.let {
            if (it.value.toString().lowercase() in listOf("false", "0")) out.add("Manual band selection is on")
        }
        dump.locate(Fields.LOCK_OIDS, Fields.LOCK_ENABLE)?.let {
            if (it.value.toString().lowercase() in listOf("true", "1")) out.add("Cell lock is on")
        }
        return out
    }

    /** "No restriction" may only be claimed when both settings were actually read. */
    fun locksReadable(dump: Dump) = dump.locate(Fields.BAND_OIDS, Fields.MODE) != null &&
        dump.locate(Fields.BAND_OIDS, Fields.BAND_AUTO) != null
}
