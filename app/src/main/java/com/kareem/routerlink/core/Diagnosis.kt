package com.kareem.routerlink.core

enum class State { OK, WARNING, PROBLEM, UNKNOWN }
enum class Fix(val label: String) {
    ENTER_PIN("Enter SIM PIN"),
    SET_APN("Change APN"),
    REVERT("Revert all to Auto"),
    RECONNECT("Reconnect cellular"),
    REBOOT("Reboot router")
}

class Step(val title: String, val state: State, val message: String, val fix: Fix? = null)

/** Results of tests run from the phone. Null means the test could not be run. */
class NetTest(val dnsOk: Boolean?, val pingOk: Boolean?)

/** Usual internet APNs of Saudi operators, from third-party listings (not official). */
class Operator(val name: String, val plmn: String, val apns: List<String>)

val SAUDI_OPERATORS = listOf(
    Operator("STC", "42001", listOf("jawalnet.com.sa")),
    Operator("Mobily", "42003", listOf("web1", "web2")),
    Operator("Zain", "42004", listOf("zain"))
)

object Diagnosis {
    private const val NOT_REPORTED = "The router did not report this (field not mapped yet). Send the Debug report."

    fun run(dump: Dump, net: NetTest): List<Step> {
        val status = CellStatus.from(dump)
        val sim = dump.find("USIM_Status", "SIM_Status", "INTF_SIM_Status")
        val registration = dump.find("INTF_Registration_Status", "Registration_Status", "INTF_Status")
        return listOf(
            sim(sim),
            operatorLock(sim, registration, status),
            registration(registration, status, dump.find("INTF_Reject_Cause", "RejectCause", "Reject_Cause")),
            signal(status),
            apn(
                dump.find(*Fields.APN.toTypedArray(), oids = Fields.APN_OIDS + CellStatus.OIDS),
                status,
                simOperator(dump.find("USIM_IMSI", "INTF_IMSI", "IMSI"), status.operator),
                net
            ),
            internet(net),
            locks(dump)
        )
    }

    private fun sim(sim: String?): Step {
        val t = "1. SIM card"
        if (sim == null) return Step(t, State.UNKNOWN, NOT_REPORTED)
        val s = sim.uppercase()
        return when {
            "PUK" in s -> Step(t, State.PROBLEM, "The SIM is blocked and needs the PUK code ($sim). Get the PUK from your operator and unblock the SIM in a phone.")
            "PIN" in s && ("REQUIRE" in s || "LOCK" in s || "NEED" in s) -> Step(t, State.PROBLEM, "The SIM is waiting for its PIN ($sim). Check the remaining attempts before entering it.", Fix.ENTER_PIN)
            listOf("ABSENT", "NOT_PRESENT", "NOT PRESENT", "NOT_INSERTED", "NOT INSERTED", "NO SIM", "NOSIM", "REMOVED").any { it in s } ->
                Step(t, State.PROBLEM, "No SIM detected ($sim). Power off the router, reseat the SIM, then power on.", Fix.REBOOT)
            listOf("READY", "RDY", "AVAILABLE", "UP", "OK", "VALID").any { Regex("(^|[^A-Z])$it([^A-Z]|$)").containsMatchIn(s) } &&
                "NOT" !in s && "INVALID" !in s -> Step(t, State.OK, "SIM present and ready ($sim).")
            else -> Step(t, State.UNKNOWN, "Unrecognised SIM status: $sim")
        }
    }

    private fun operatorLock(sim: String?, registration: String?, status: CellStatus): Step {
        val t = "2. Router accepts this SIM"
        val s = "${sim.orEmpty()} ${registration.orEmpty()}".uppercase()
        return when {
            listOf("NETWORK_LOCK", "NETWORK LOCK", "NET_LOCK", "SIMLOCK", "SIM_LOCK", "PH-NET", "PERSONALI").any { it in s } ->
                Step(t, State.PROBLEM, "The router rejects this SIM: it appears locked to another operator. Ask the operator that sold the router to unlock it.")
            status.wanIp != null -> Step(t, State.OK, "The SIM is in use: a WAN IP was obtained.")
            else -> Step(t, State.UNKNOWN, "No operator-lock message was recognised. To rule out a lock, try a SIM from the operator that sold the router.")
        }
    }

    /** EMM causes from 3GPP TS 24.301. */
    fun rejectCause(code: Int): String = when (code) {
        2 -> "SIM unknown to the network. Contact the operator."
        3, 6 -> "The network refuses this SIM or device. Contact the operator."
        7, 8, 14 -> "Data service is not allowed for this SIM. Check the subscription."
        11 -> "This mobile network is not allowed for this SIM."
        12, 13, 15 -> "Service is not allowed in this area."
        22 -> "Network congestion. Try again later."
        else -> "See 3GPP TS 24.301 for this cause."
    }

    private fun registration(registration: String?, status: CellStatus, cause: String?): Step {
        val t = "3. Network registration"
        val code = cause?.toIntOrNull()?.takeIf { it > 0 }
        if (code != null) return Step(t, State.PROBLEM, "Registration rejected, cause #$code: ${rejectCause(code)}", Fix.RECONNECT)
        val r = registration?.uppercase().orEmpty()
        return when {
            "DENIED" in r || "REJECT" in r -> Step(t, State.PROBLEM, "The network denied registration ($registration). Check that the subscription is active.", Fix.RECONNECT)
            "SEARCH" in r || "NOT REGISTERED" in r || "NO SERVICE" in r || r == "DOWN" ->
                Step(t, State.PROBLEM, "Not registered on a mobile network ($registration). Check coverage and locks.", Fix.REVERT)
            status.wanIp != null || status.operator != null && (status.lte.rsrp != null || status.nr.rsrp != null) ->
                Step(t, State.OK, "Connected to ${status.operator ?: "the network"} (${status.networkType ?: "type unknown"}).")
            else -> Step(t, State.UNKNOWN, registration?.let { "Unrecognised status: $it" } ?: NOT_REPORTED)
        }
    }

    private fun signal(status: CellStatus): Step {
        val t = "4. Signal quality"
        val s = if (status.networkType == "5G SA" || status.lte.rsrp == null && status.nr.rsrp != null) {
            if (status.nr.rsrp != null) status.nr else status.lte
        } else status.lte
        val parts = listOfNotNull(
            s.rsrp?.let { Triple("RSRP", "$it dBm", Rating.rsrp(it)) },
            s.rsrq?.let { Triple("RSRQ", "$it dB", Rating.rsrq(it)) },
            s.sinr?.let { Triple("SINR", "$it dB", Rating.sinr(it)) }
        )
        if (status.noService) return Step(t, State.WARNING, "No signal reading: the router is not connected to a mobile cell.")
        if (parts.isEmpty()) return Step(t, State.UNKNOWN, NOT_REPORTED)
        val text = parts.joinToString { "${it.first} ${it.second} (${it.third.label})" }
        return if (parts.any { it.third == Quality.POOR }) {
            Step(t, State.WARNING, "$text. Weak signal: move the router near a window, higher up, facing the tower.")
        } else Step(t, State.OK, text)
    }

    /** From the SIM's own number where readable, else from the network it registered on. */
    fun simOperator(imsi: String?, network: String?): Operator? =
        SAUDI_OPERATORS.firstOrNull { imsi?.startsWith(it.plmn) == true }
            ?: SAUDI_OPERATORS.firstOrNull { network != null && (it.plmn in network || network.contains(it.name, true)) }

    private fun apn(apn: String?, status: CellStatus, operator: Operator?, net: NetTest): Step {
        val t = "5. APN and WAN IP"
        val name = apn ?: "not reported"
        val mismatch = apn != null && operator != null && operator.apns.none { it.equals(apn.trim(), true) }
        val online = status.wanIp != null || net.pingOk == true
        val advice = if (!mismatch) "" else
            " ${operator!!.name} SIMs usually use ${operator.apns.joinToString(" or ")} (unofficial list; confirm with the operator)."
        return when {
            mismatch && !online -> Step(t, State.WARNING, "APN \"$apn\" does not look right for this SIM.$advice", Fix.SET_APN)
            status.wanIp != null -> Step(t, State.OK, "WAN IP ${status.wanIp}. APN: $name.")
            apn == null -> Step(t, State.UNKNOWN, "No WAN IP and no APN reported. $NOT_REPORTED", Fix.SET_APN)
            else -> Step(t, State.UNKNOWN, "APN: $apn. No WAN IP found in the router's answers. If the internet test below fails, check the APN with your operator.", Fix.SET_APN)
        }
    }

    private fun internet(net: NetTest): Step {
        val t = "6. DNS and ping (from this phone)"
        return when {
            net.dnsOk == null && net.pingOk == null -> Step(t, State.UNKNOWN, "Not run. Connect this phone to the router's Wi-Fi and turn off any VPN or DNS-changer app.")
            net.pingOk == false -> Step(t, State.PROBLEM, "No internet access through the router.", Fix.RECONNECT)
            net.dnsOk == false -> Step(t, State.PROBLEM, "Internet is reachable but DNS fails. Reboot the router or check its DNS settings.", Fix.REBOOT)
            net.dnsOk == true && net.pingOk == true -> Step(t, State.OK, "DNS resolves and ping succeeds.")
            else -> Step(t, State.UNKNOWN, "Only part of the test could run.")
        }
    }

    private fun locks(dump: Dump): Step {
        val t = "7. Band, cell and mode locks"
        val locks = Planner.activeLocks(dump)
        return when {
            locks.isNotEmpty() -> Step(t, State.WARNING, locks.joinToString(". ") + ". A lock to an unavailable band or mode stops the connection.", Fix.REVERT)
            Planner.locksReadable(dump) -> Step(t, State.OK, "Network mode is Auto and band selection is automatic.")
            else -> Step(t, State.UNKNOWN, "Could not read both the network mode and the band selection. Check the router's Cellular Band page.")
        }
    }
}
