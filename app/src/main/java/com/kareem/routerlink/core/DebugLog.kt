package com.kareem.routerlink.core

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory log of router traffic for the Debug screen. Secrets and identifiers are masked. */
class DebugLog {
    private val entries = ArrayDeque<String>()

    @Synchronized
    fun add(title: String, body: String = "") {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        entries.addLast("[$time] $title" + if (body.isEmpty()) "" else "\n" + redact(body).take(MAX_BODY))
        while (entries.size > MAX_ENTRIES) entries.removeFirst()
    }

    @Synchronized
    fun text(): String = entries.joinToString("\n\n")

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        private const val MAX_ENTRIES = 500
        private const val MAX_BODY = 12000

        private val SECRET = Regex(
            "(?i).*(passw|passwd|pwd|psk|sessionkey|imei|imsi|iccid|msisdn|phonenumber|serialnumber|privatekey|csrf).*|.*(pin|puk)(_?code)?$|^key$"
        )

        fun redact(body: String): String {
            val trimmed = body.trim()
            return try {
                when {
                    trimmed.startsWith("{") -> JSONObject(trimmed).also { mask(it) }.toString(1)
                    trimmed.startsWith("[") -> JSONArray(trimmed).also { mask(it) }.toString(1)
                    else -> trimmed
                }
            } catch (e: Exception) {
                trimmed
            }
        }

        private fun mask(node: Any?) {
            if (node is JSONObject) {
                val keys = node.keys().asSequence().toList()
                for (k in keys) {
                    val v = node.get(k)
                    if (v is JSONObject || v is JSONArray) mask(v)
                    else if (SECRET.matches(k) && v.toString().isNotEmpty()) node.put(k, "***")
                }
            } else if (node is JSONArray) {
                for (i in 0 until node.length()) mask(node.get(i))
            }
        }
    }
}
