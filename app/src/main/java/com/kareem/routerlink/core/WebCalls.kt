package com.kareem.routerlink.core

import org.json.JSONArray
import org.json.JSONObject

/** API requests seen while the router's own web page runs inside the app. */
object WebCalls {
    private val VOLATILE = listOf("sessionkey", "_")
    private val UNSAFE = Regex("(?i)login|logout|reboot|reset|restore|clear|delete|remove|upgrade|backup|factory")

    /** "GET /cgi-bin/..." without session key or cache buster, or null if not a router API call. */
    fun describe(method: String, path: String?, query: String?): String? {
        if (path == null || !path.startsWith("/cgi-bin/")) return null
        val kept = query.orEmpty().split('&')
            .filter { it.isNotEmpty() && it.substringBefore('=') !in VOLATILE }
        return "$method $path" + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
    }

    /** Paths safe to request again: reads only, nothing that sounds like an action. */
    fun readable(calls: Collection<String>): List<String> = calls
        .filter { it.startsWith("GET ") && !UNSAFE.containsMatchIn(it) }
        .map { it.removePrefix("GET ") }
        .sorted()

    /** Those that look like the log itself, not the log settings. */
    fun logPaths(calls: Collection<String>): List<String> = readable(calls).filter {
        val name = it.removePrefix("/cgi-bin/")
        Regex("(?i)log").containsMatchIn(name) && !Regex("(?i)log_?set").containsMatchIn(name)
    }

    /** One line per entry where the reply is a list; otherwise the reply as it is. */
    fun formatLog(body: String): String {
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            return body
        }
        val lines = ArrayList<String>()
        fun walk(node: Any?) {
            if (node is JSONArray) {
                for (i in 0 until node.length()) walk(node.get(i))
            } else if (node is JSONObject) {
                val keys = node.keys().asSequence().toList()
                val nested = keys.filter { node.get(it) is JSONObject || node.get(it) is JSONArray }
                if (nested.isEmpty()) lines.add(keys.joinToString(" | ") { node.get(it).toString() })
                else nested.forEach { walk(node.get(it)) }
            } else if (node != null) {
                lines.add(node.toString())
            }
        }
        walk(root.opt("Object") ?: root)
        return lines.joinToString("\n")
    }
}
