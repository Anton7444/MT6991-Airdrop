package com.airdrop.android.daemon

/**
 * Turns the service's many logs into what a person needs first: the problems, newest last, each once.
 * Pure, so it can be unit-tested.
 */
internal object LogDigest {
    private val TROUBLE = Regex(
        "(?i)\\b(error|errors|fail|fails|failed|failure|fatal|panic|not running|timed out|refused|denied|cannot|can't|" +
            "no session|unhealthy|collapsed|rejected|killing)\\b",
    )

    /** Lines that are routine even though they contain a trouble word. */
    private val BENIGN = Regex("(?i)(error=-|errors?=0\\b|no error|0 failed|fail(ed)?=0\\b)")

    private val STAMP = Regex("^\\s*(\\[[^]]*]\\s*)?(\\d{4}-\\d\\d-\\d\\d[T ])?(\\d\\d-\\d\\d )?\\d\\d:\\d\\d:\\d\\d(\\.\\d+)?Z?\\s*")
    private val NUMBER = Regex("\\d+")

    fun isTrouble(line: String) = TROUBLE.containsMatchIn(line) && !BENIGN.containsMatchIn(line)

    /** The line without its timestamp and with numbers folded, so repeats of one problem match. */
    fun key(line: String) = NUMBER.replace(STAMP.replace(line, ""), "#").trim()

    /**
     * The problem lines of each source, oldest first, each distinct problem once with how often it
     * appeared and its newest copy. At most [max] in all; the newest win.
     */
    fun problems(sources: List<Pair<String, List<String>>>, max: Int = 30): List<String> {
        val out = ArrayList<String>()
        for ((name, lines) in sources) {
            val seen = LinkedHashMap<String, Pair<String, Int>>()
            for (line in lines) {
                if (!isTrouble(line)) continue
                val k = key(line)
                val count = (seen.remove(k)?.second ?: 0) + 1
                seen[k] = line.trim() to count
            }
            seen.values.forEach { (line, n) -> out += "[$name] $line" + if (n > 1) "  (x$n)" else "" }
        }
        return out.takeLast(max)
    }
}
