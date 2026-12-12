package com.airdrop.android.daemon

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * The diagnostic report: everything needed to understand a problem on someone else's device, in one text
 * file. Device names, MACs, AWDL addresses, emails, phone numbers and file names are replaced by stable
 * tokens (see [Redact]); certificates, keys, passwords and contact hashes are never read into it.
 */
object Diagnostics {
    private const val TAG = "AirDrop"

    fun build(ctx: Context): String {
        val names = HashSet<String>()
        Hub.peers.value.forEach { names += it.name }
        AppleIdentity.targets.value.forEach { names += it.name }
        Hub.incoming.value.forEach { names += it.from }
        names += Hub.seenNames()
        // File names in older log lines: what is in the received list, moved files and recent sends.
        Hub.inbox.value.forEach { names += it.name }
        SaveDirs.moved(ctx).forEach { names += it.name; names += it.from }
        names += Hub.airDropName.value
        Hub.sent.value.values.forEach { item -> names += item.names }
        runCatching { Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()?.let { names += it }
        runCatching { Settings.Secure.getString(ctx.contentResolver, "bluetooth_name") }.getOrNull()?.let { names += it }

        val raw = buildString {
            section("Summary") {
                line("Generated", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.US).format(java.util.Date()))
                line("App", DiagLog.appVersion(ctx))
                line("Device", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE})")
                line("Supported model", RadioInstaller.isMt6991().toString())
                line("Build", android.os.Build.DISPLAY)
                line("Android", "${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}, patch ${android.os.Build.VERSION.SECURITY_PATCH})")
                line("Kernel", RadioInstaller.rootOutput("uname -r", 10).trim().ifBlank { System.getProperty("os.version").orEmpty() })
                line("Root", RadioInstaller.rootOutput("su -v 2>/dev/null; id -u", 10).trim().replace('\n', ' ').ifBlank { "no answer" })
                line("LSPosed", Hub.lsposed.value?.let { "db=${it.dbFound} module known=${it.known} enabled=${it.enabled} scoped=${it.scoped}" } ?: "not checked")
                line("Radio bundled / installed", "${RadioInstaller.bundledVersion(ctx)} / ${RadioInstaller.installedVersion()}")
                line("Health", Hub.health.value.name)
                line("AirDrop switch", Hub.airdrop.value.toString())
                line("AirDrop channel", Hub.channel.value.name + " / " + RadioInstaller.rootOutput(
                    "echo pin=\$(cat /data/adb/owly/channel-pin 2>/dev/null || echo none) " +
                        "wifi=\$(iw dev wlan0 link 2>/dev/null | awk '/freq:/ { print int(\$2); exit }') " +
                        "daemon=\$(for p in \$(pidof owly); do readlink /proc/\$p/exe; done | sed 's,.*/profiles/\\([0-9]*\\)/.*,\\1,; s,.*/owly\$,149,' | head -1)",
                    10,
                ).trim())
                line("AirDrop name", if (Hub.airDropName.value.isBlank()) "device name" else "custom")
                line("Save folders", "media=${SaveDirs.mediaDir(ctx)} other=${SaveDirs.otherDir(ctx)} auto-open=${Hub.autoOpenReceived} fast-send=${Hub.fastSend.value}")
                line("Daemon connected", Hub.connected.value.toString())
                line("Daemon responsive", runCatching { RadioInstaller.daemonResponsive() }.getOrDefault(false).toString())
                val st = Hub.status.value
                line("Daemon status", "state=${st.state} share=${st.share} version=${st.version} error=${st.error.ifBlank { "-" }} " +
                    "coex wanted=${st.coexWanted} available=${st.coexAvailable} active=${st.coexActive} (${st.coexReason.ifBlank { "-" }}) " +
                    "module=${st.moduleState}")
                line("Interfaces", RadioInstaller.rootOutput("for i in awdl0 wonder0 wlan0; do [ -e /sys/class/net/\$i ] && echo \"\$i \$(cat /sys/class/net/\$i/operstate) rx=\$(cat /sys/class/net/\$i/statistics/rx_bytes) tx=\$(cat /sys/class/net/\$i/statistics/tx_bytes)\"; done", 10).trim().replace("\n", "; "))
                line("TCP", RadioInstaller.rootOutput("cd /proc/sys/net; echo wmem_max=\$(cat core/wmem_max) tcp_wmem=\$(cat ipv4/tcp_wmem) slow_start_after_idle=\$(cat ipv4/tcp_slow_start_after_idle)", 10).trim())
            }
            section("Apple ID (Contacts Only)") {
                val id = AppleIdentity.state.value
                line("Imported", id.imported.toString())
                if (id.imported) {
                    line("Certificate valid until", if (id.notAfter > 0) java.util.Date(id.notAfter * 1000).toString() else "?")
                    line("Contacts imported", id.contacts.toString())
                    line("Contacts-only receive filter", "${id.contactsOnly}, filter state ${id.proxy.ifBlank { "not running" }}")
                    line("BLE contact hashes loaded", (AppleIdentity.bleHashes != null).toString())
                    line("Devices found with the Apple ID", AppleIdentity.targets.value.size.toString())
                }
            }
            section("Devices now") {
                val peers = Hub.peers.value
                if (peers.isEmpty()) appendLine("(none listed)")
                peers.forEach { appendLine("${Redact.name(it.name)} ${Redact.mac(it.mac)} model=${it.model.ifBlank { "-" }}") }
                appendLine("presence: ${Hub.presenceSummary()}")
            }
            section("Transfers now") {
                Hub.outgoing.value.values.forEach { appendLine("out ${Redact.mac(it.mac)} ${it.state} ${it.sent}/${it.total} ${it.error}") }
                Hub.incoming.value.forEach { appendLine("in ${it.id} ${it.state} ${it.received}/${it.total} ${it.reason}") }
            }
            section("App log") { appendLine(DiagLog.dump()) }
            section("Receive filter log") {
                appendLine(runCatching { File(ctx.filesDir, "airid-proxy.log").readLines().takeLast(80).joinToString("\n") }.getOrDefault("(none)"))
            }
            section("Service") { appendLine(RadioInstaller.log()) }
            section("Last reboot") {
                // Why the device last restarted. A kernel panic leaves its last kernel messages in pstore,
                // which survives a warm reboot; the panic's call trace names the driver that caused it.
                appendLine(
                    RadioInstaller.rootOutput(
                        "echo \"uptime: \$(cut -d' ' -f1 /proc/uptime) s\"; " +
                            "for p in sys.boot.reason sys.boot.reason.last ro.boot.bootreason persist.sys.boot.reason; do " +
                            "echo \"\$p=\$(getprop \$p)\"; done; " +
                            "ls -l /sys/fs/pstore 2>/dev/null; " +
                            "for f in /sys/fs/pstore/console-ramoops* /sys/fs/pstore/dmesg-ramoops* /proc/last_kmsg; do " +
                            "[ -r \"\$f\" ] || continue; echo \"--- \$f\"; " +
                            "grep -a -i -E 'panic|oops|BUG:|Unable to handle|Call trace|watchdog|owly|wonder|awdl|coex|reboot' \"\$f\" | tail -n 80; " +
                            "echo '--- tail'; tail -c 6000 \"\$f\"; done",
                        20,
                    ).ifBlank { "(not readable)" },
                )
            }
            section("Share app module (LSPosed log)") {
                appendLine(
                    RadioInstaller.rootOutput(
                        "f=\$(ls -t /data/adb/lspd/log/modules_*.log 2>/dev/null | head -1); " +
                            "[ -n \"\$f\" ] && grep -a -E 'AirDrop|owly' \"\$f\" | tail -n 300",
                        20,
                    ).ifBlank { "(no LSPosed module log found)" },
                )
            }
            section("logcat") {
                appendLine(
                    RadioInstaller.rootOutput(
                        "logcat -d -v threadtime -t 6000 2>/dev/null | grep -a -i -E 'AirDrop|owly|oshare|LSPosed|BtGatt.*Advertis' | tail -n 500",
                        25,
                    ).ifBlank { "(logcat not readable)" },
                )
            }
        }
        return "AirDrop diagnostic report. Names, MACs, addresses, emails, phone numbers and file names are " +
            "replaced by tokens like iPhone#1a2b3c; the same device always gets the same token.\n\n" +
            Redact.text(raw, names)
    }

    /** Builds the report into the app's cache and opens the system share sheet for it. */
    fun share(ctx: Context): Boolean = runCatching {
        val dir = File(ctx.cacheDir, "reports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val name = "AirDrop-report-${java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())}.txt"
        val file = File(dir, name).apply { writeText(build(ctx)) }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.sharefiles", file)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.onFailure { DiagLog.w(TAG, "could not share the report", it) }.getOrDefault(false)

    private inline fun StringBuilder.section(title: String, body: StringBuilder.() -> Unit) {
        append("== ").append(title).append('\n')
        runCatching { body() }.onFailure { append("(failed: ").append(it).append(")\n") }
        append('\n')
    }

    private fun StringBuilder.line(key: String, value: String) {
        append(key).append(": ").append(value).append('\n')
    }
}
