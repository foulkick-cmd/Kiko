package com.kareem.routerlink.core

/**
 * Finds API names in the router web page's own script files. Reads only: it downloads
 * static files and, later, reads DAL objects. Nothing is changed on the router.
 */
object Discovery {
    /** Guessed names for cell lock, cell scan and AT access, tried in addition to what is found. */
    val GUESSES = listOf(
        "cellwan_lock", "cellwan_cell_lock", "cellwan_pci_lock", "cellwan_psrc", "cell_lock", "nr_cell_lock",
        "cellwan_scan", "cellwan_pci_scan", "PCI_Scan", "cellwan_neighbor", "cellwan_atcmd"
    )
    private const val MAX_FILES = 120
    private const val MAX_PROBES = 90

    private val SCRIPT = Regex("[\"'(=]([A-Za-z0-9_~./-]+\\.js)(\\?[^\"')>\\s]*)?[\"')>\\s]")
    private val CHUNK = Regex("\"(chunk-[A-Za-z0-9~_-]+)\":\"([0-9a-f]{6,20})\"")
    private val OID = Regex("oid=([A-Za-z0-9_]+)")
    private val CGI = Regex("cgi-bin/([A-Za-z0-9_]+)")
    private val LITERAL = Regex(
        "[\"']([A-Za-z0-9_]*(?:cellwan|cell_?lock|pci_?lock|pci_?scan|cell_?scan|neighbou?r|atcmd|at_?command|earfcn)[A-Za-z0-9_]*)[\"']",
        RegexOption.IGNORE_CASE
    )
    private val RELEVANT = Regex("(?i)cell|lock|pci|scan|neighb|band|atcmd|at_?command|lte|nr5g|wwan")

    class Found(val files: List<String>, val oids: Set<String>, val paths: Set<String>)

    /** Script files referred to by [text], resolved against the file that contains it. */
    fun scripts(text: String, from: String): List<String> {
        val folder = from.substringBeforeLast('/', "")
        fun resolve(ref: String) = when {
            ref.startsWith("/") -> ref
            ref.startsWith("./") -> "$folder/${ref.removePrefix("./")}"
            // "js/x.js" style references are relative to the site root.
            '/' in ref -> "/$ref"
            else -> "$folder/$ref"
        }
        val direct = SCRIPT.findAll(text).map { it.groupValues[1] }
            .filter { !it.startsWith("//") && ".." !in it }.map { resolve(it) }
        val chunks = CHUNK.findAll(text).map { "${folder.ifEmpty { "/js" }}/${it.groupValues[1]}.${it.groupValues[2]}.js" }
        return (direct + chunks).distinct().toList()
    }

    /** Crawls from the start page. [fetch] returns the body of a file, or null if unavailable. */
    fun crawl(fetch: (String) -> String?): Found {
        val queue = ArrayDeque(listOf("/"))
        val seen = hashSetOf("/")
        val read = ArrayList<String>()
        val oids = sortedSetOf<String>()
        val paths = sortedSetOf<String>()
        while (queue.isNotEmpty() && read.size < MAX_FILES) {
            val file = queue.removeFirst()
            val text = fetch(file) ?: continue
            read.add(file)
            OID.findAll(text).forEach { oids.add(it.groupValues[1]) }
            LITERAL.findAll(text).forEach { oids.add(it.groupValues[1]) }
            CGI.findAll(text).forEach { paths.add(it.groupValues[1]) }
            scripts(text, file).filter { seen.add(it) }.forEach { queue.add(it) }
        }
        return Found(read, oids, paths)
    }

    /** The oids worth reading for cell lock: found or guessed, nothing that sounds like an action. */
    fun probes(found: Collection<String>, alreadyRead: Collection<String>): List<String> =
        (GUESSES + found.filter { RELEVANT.containsMatchIn(it) })
            .distinct()
            .filter { it !in alreadyRead && !WebCalls.UNSAFE.containsMatchIn(it) }
            .take(MAX_PROBES)
}
