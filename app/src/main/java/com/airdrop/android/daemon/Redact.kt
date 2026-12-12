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

    /** Replaces MACs, AWDL addresses, emails, phone numbers and every name in [names] in [text]. */
    fun text(text: String, names: Collection<String> = emptyList()): String {
        var out = text
        for (n in names.filter { it.length >= 3 }.sortedByDescending { it.length }) out = out.replace(n, name(n))
        out = EMAIL.replace(out) { "<email>" }
        out = LINK_LOCAL.replace(out) { "fe80::#" + token(it.value.substringBefore('%')) }
        out = MAC.replace(out) { mac(it.groupValues[1]) }
        out = PHONE.replace(out) { "<phone>" }
        return out
    }
}
