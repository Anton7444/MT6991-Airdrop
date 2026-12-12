package com.airdrop.android.daemon

import java.security.MessageDigest

/**
 * Takes personal details out of text that goes into a diagnostic report, while keeping it useful: the same
 * MAC, address or name always becomes the same short token, so lines about one device can still be followed.
 */
object Redact {
    private val MAC = Regex("(?i)\\b(?:airdrop:)?([0-9a-f]{2}(?::[0-9a-f]{2}){5})\\b")
    private val LINK_LOCAL = Regex("(?i)\\bfe80:(?::[0-9a-f]{0,4}){1,7}(?:%[\\w.]+)?")
    private val EMAIL = Regex("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+")
    private val PHONE = Regex("(?<![\\w.:/-])\\+\\d[\\d -]{7,16}\\d\\b")
    private val MODELS = listOf("iPhone", "iPad", "MacBook", "iMac", "Mac", "Vision")

    fun token(value: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(value.lowercase().toByteArray())
        return d.take(3).joinToString("") { "%02x".format(it) }
    }

    /** A device name as "iPhone#1a2b3c": the kind of device stays, who owns it does not. */
    fun name(name: String): String {
        if (name.isBlank()) return "device#none"
        val kind = MODELS.firstOrNull { name.contains(it, ignoreCase = true) } ?: "device"
        return "$kind#${token(name)}"
    }

    fun mac(mac: String): String = "mac#" + token(mac.removePrefix("airdrop:"))

    /** A file name as "file#1a2b3c.jpg": the type stays, the name does not. */
    fun file(name: String): String {
        val ext = name.substringAfterLast('.', "").take(6)
        return "file#" + token(name) + if (ext.isNotEmpty()) ".$ext" else ""
    }

    private val JSON_ONE = Regex("\"(name|from|path|file|title|text|url)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val JSON_MANY = Regex("\"(paths|names|files|urls)\"\\s*:\\s*\\[((?:\"(?:[^\"\\\\]|\\\\.)*\"|[\\s,])*)\\]")
    private val JSON_STRING = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")

    /**
     * A daemon or relay JSON line with its device names, file names, paths, links and text replaced, then
     * passed through [text] for MACs and addresses. Only the values change; the shape stays readable.
     */
    fun json(line: String): String {
        fun one(key: String, v: String): String = when (key) {
            "name", "from" -> name(v)
            "url", "urls", "text" -> "<${key}>"
            else -> file(v.substringAfterLast('/'))
        }
        var out = JSON_ONE.replace(line) { m -> "\"${m.groupValues[1]}\":\"${one(m.groupValues[1], m.groupValues[2])}\"" }
        out = JSON_MANY.replace(out) { m ->
            val key = m.groupValues[1]
            val items = JSON_STRING.findAll(m.groupValues[2]).joinToString(",") { "\"" + one(key, it.groupValues[1]) + "\"" }
            "\"$key\":[$items]"
        }
        return text(out)
    }

    /** Replaces MACs, AWDL addresses, emails, phone numbers and every name in [names] in [text]. */
    fun text(text: String, names: Collection<String> = emptyList()): String {
        var out = text
        for (n in names.filter { it.length >= 3 || (it.length == 2 && it.any { c -> c.code > 127 }) }.sortedByDescending { it.length }) out = out.replace(n, name(n))
        out = EMAIL.replace(out) { "<email>" }
        out = LINK_LOCAL.replace(out) { "fe80::#" + token(it.value.substringBefore('%')) }
        out = MAC.replace(out) { mac(it.groupValues[1]) }
        out = PHONE.replace(out) { "<phone>" }
        return out
    }
}
