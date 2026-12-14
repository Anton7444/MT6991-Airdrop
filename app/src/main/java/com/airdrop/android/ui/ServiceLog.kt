package com.airdrop.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.airdrop.android.R
import com.airdrop.android.daemon.Hub
import com.airdrop.android.daemon.RadioInstaller
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One "== title" block of the service log. */
private class LogSection(val title: String, val lines: List<String>) {
    val trouble = title == "Problems" && lines.any { !it.startsWith("(") }
}

private fun isTrouble(line: String) = com.airdrop.android.daemon.LogDigest.isTrouble(line)

private fun parseLog(raw: String): List<LogSection> {
    val out = ArrayList<LogSection>()
    var title = ""
    var body = ArrayList<String>()
    fun flush() {
        val trimmed = body.dropLastWhile { it.isBlank() }.dropWhile { it.isBlank() }
        if (title.isNotEmpty() || trimmed.isNotEmpty()) out += LogSection(title.ifEmpty { "—" }, trimmed)
    }
    for (line in raw.lines()) {
        if (line.startsWith("== ")) {
            flush()
            title = line.removePrefix("== ").trim()
            body = ArrayList()
        } else body += line
    }
    flush()
    return out
}

/**
 * The service log, full screen. It opens at once and reads the log in the background (that takes a root
 * shell and a few hundred milliseconds); the old dialog only appeared after the read, so the tap looked dead.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServiceLogScreen(onClose: () -> Unit) {
    var raw by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var round by remember { mutableIntStateOf(0) }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val clipboard = LocalClipboardManager.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(round) {
        loading = true
        // Problems and short tails only; the full report is for share and save.
        raw = withContext(Dispatchers.IO) {
            runCatching { com.airdrop.android.daemon.Diagnostics.quick(context) }.getOrElse { "== Problems\n(could not read the logs: $it)\n" }
        }
        loading = false
    }
    val sections = remember(raw) { raw?.let(::parseLog).orEmpty() }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                Column {
                    TopAppBar(
                        title = { Text(stringResource(R.string.radio_log)) },
                        navigationIcon = {
                            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, stringResource(R.string.close)) }
                        },
                        actions = {
                            IconButton(enabled = !loading, onClick = { round++ }) {
                                Icon(Icons.Rounded.Refresh, stringResource(R.string.log_refresh))
                            }
                            IconButton(enabled = !loading, onClick = {
                                loading = true
                                scope.launch {
                                    withContext(Dispatchers.IO) { runCatching { RadioInstaller.clearLogs() } }
                                    expanded.clear()
                                    android.widget.Toast.makeText(context, context.getString(R.string.log_cleared), android.widget.Toast.LENGTH_SHORT).show()
                                    round++
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteSweep, stringResource(R.string.log_clear))
                            }
                            IconButton(enabled = raw != null, onClick = {
                                raw?.let { clipboard.setText(AnnotatedString(it)) }
                                android.widget.Toast.makeText(context, context.getString(R.string.copy_log), android.widget.Toast.LENGTH_SHORT).show()
                            }) {
                                Icon(Icons.Rounded.ContentCopy, stringResource(R.string.copy_log))
                            }
                            IconButton(enabled = !saving, onClick = {
                                saving = true
                                scope.launch {
                                    val path = withContext(Dispatchers.IO) { runCatching { RadioInstaller.saveReport(context) }.getOrNull() }
                                    saving = false
                                    android.widget.Toast.makeText(
                                        context,
                                        if (path != null) context.getString(R.string.report_saved, path) else context.getString(R.string.report_failed),
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }) {
                                if (saving) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                else Icon(Icons.Rounded.Save, stringResource(R.string.save_report))
                            }
                            IconButton(enabled = !saving, onClick = {
                                saving = true
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) { com.airdrop.android.daemon.Diagnostics.share(context) }
                                    saving = false
                                    if (!ok) android.widget.Toast.makeText(context, context.getString(R.string.report_failed), android.widget.Toast.LENGTH_LONG).show()
                                }
                            }) {
                                Icon(Icons.Rounded.Share, stringResource(R.string.share_report))
                            }
                        },
                    )
                    if (loading && raw != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
        ) { inner ->
            if (raw == null) {
                Column(
                    Modifier.fillMaxSize().padding(inner),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CircularProgressIndicator()
                    Text(
                        stringResource(R.string.log_loading),
                        modifier = Modifier.padding(top = 16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@Scaffold
            }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 12.dp, end = 12.dp, top = inner.calculateTopPadding() + 8.dp, bottom = inner.calculateBottomPadding() + 24.dp,
                ),
            ) {
                // One item per line: a section of hundreds of lines in one Text is what made the old screen stutter.
                sections.forEach { s ->
                    // Problems open by default; the rest stay folded to a single row.
                    val open = expanded[s.title] ?: (s.title == "Problems" || s.title == "Status")
                    item(key = "h:" + s.title) {
                        LogHeader(s, open, onToggle = { expanded[s.title] = !open }, onCopy = {
                            // One section alone, titled, ready to paste into a chat or an issue.
                            clipboard.setText(AnnotatedString("== ${s.title}\n" + s.lines.joinToString("\n")))
                            android.widget.Toast.makeText(context, context.getString(R.string.log_section_copied, s.title), android.widget.Toast.LENGTH_SHORT).show()
                        })
                    }
                    if (open) {
                        val lines = s.lines.ifEmpty { listOf("—") }
                        items(lines.size, key = { "l:${s.title}:$it" }) { i -> LogLine(lines[i], problem = s.title == "Problems") }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogHeader(s: LogSection, open: Boolean, onToggle: () -> Unit, onCopy: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).background(cs.surfaceContainer, MaterialTheme.shapes.medium)
            .clickable(onClick = onToggle).padding(start = 14.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (s.trouble) Icon(Icons.Rounded.Warning, null, tint = cs.error, modifier = Modifier.size(18.dp))
        Text(s.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Text("${s.lines.size}", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
        IconButton(onClick = onCopy, modifier = Modifier.size(32.dp)) {
            Icon(Icons.Rounded.ContentCopy, stringResource(R.string.log_copy_section), tint = cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
        Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, tint = cs.onSurfaceVariant)
    }
}

@Composable
private fun LogLine(line: String, problem: Boolean) {
    val cs = MaterialTheme.colorScheme
    val bad = problem || isTrouble(line)
    Text(
        line,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 1.dp),
        color = if (bad) cs.error else cs.onSurface,
        fontWeight = if (bad) FontWeight.SemiBold else FontWeight.Normal,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    )
}

/** What the background health check last found; shown on the home screen whether AirDrop is on or off. */
@Composable
fun HealthCard(health: Hub.Health, airdropOn: Boolean, onShowLog: () -> Unit) {
    // While AirDrop is on and everything works, the hero above already says so.
    if (health == Hub.Health.Ready && airdropOn) return
    if (health == Hub.Health.NotInstalled) return // the install card covers this
    val cs = MaterialTheme.colorScheme
    val bad = health == Hub.Health.NoRoot || health == Hub.Health.RadioDown || health == Hub.Health.ShareNotResponding ||
        health == Hub.Health.Outdated
    val busy = health == Hub.Health.Checking || health == Hub.Health.Starting
    val title = when (health) {
        Hub.Health.Checking -> R.string.health_checking
        Hub.Health.Ready -> R.string.health_ready
        Hub.Health.Starting -> R.string.health_starting
        Hub.Health.NoRoot -> R.string.health_noroot
        Hub.Health.RadioDown -> R.string.health_radiodown
        Hub.Health.ShareNotResponding -> R.string.health_share
        Hub.Health.Outdated -> R.string.health_outdated
        Hub.Health.NotInstalled -> return
    }
    Surface(
        Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = if (bad) cs.errorContainer else cs.surfaceContainer,
        contentColor = if (bad) cs.onErrorContainer else cs.onSurface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    busy -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    bad -> Icon(Icons.Rounded.Warning, null, tint = cs.error)
                    else -> Icon(Icons.Rounded.CheckCircle, null, tint = cs.primary)
                }
                Text(
                    stringResource(title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
            }
            if (bad && health != Hub.Health.Outdated) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(modifier = Modifier.weight(1f), onClick = Hub::checkHealthNow) {
                        Text(stringResource(R.string.health_check), maxLines = 1)
                    }
                    FilledTonalButton(modifier = Modifier.weight(1f), onClick = onShowLog) {
                        Text(stringResource(R.string.radio_log), maxLines = 1)
                    }
                }
            }
        }
    }
}
