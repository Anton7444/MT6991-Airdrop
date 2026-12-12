package com.airdrop.android

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airdrop.android.daemon.Hub
import com.airdrop.android.ui.DeviceAvatar
import com.airdrop.android.ui.AirDropTheme

class ShareTargetActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = sharedUris(intent)
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        if (uris.isEmpty() && text.isBlank()) { finish(); return }
        Hub.init(this)
        Hub.discover(true, wake = WAKE)
        // A new share starts clean; a rotation keeps the send in progress and its "preparing" state.
        if (savedInstanceState == null) { preparing.value = false; prepared.value = false }
        setContent {
            AirDropTheme {
                val peers by Hub.peers.collectAsStateWithLifecycle()
                val connected by Hub.connected.collectAsStateWithLifecycle()
                val busy by preparing.collectAsStateWithLifecycle()
                val done by prepared.collectAsStateWithLifecycle()
                // Whichever instance is showing when the files are read closes; one rotated away cannot.
                LaunchedEffect(done) { if (done) finish() }
                ModalBottomSheet(
                    onDismissRequest = { if (!busy) finish() },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 12.dp),
                    ) {
                        Text(
                            stringResource(R.string.share_title),
                            style = MaterialTheme.typography.titleLarge,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
                        )
                        Spacer(Modifier.height(8.dp))
                        if (busy) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(22.dp))
                                Text(stringResource(R.string.share_preparing), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        when {
                            !connected -> {
                                Surface(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                    shape = MaterialTheme.shapes.large,
                                    color = MaterialTheme.colorScheme.errorContainer,
                                ) {
                                    Text(
                                        stringResource(R.string.share_noradio),
                                        modifier = Modifier.padding(16.dp),
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                            }
                            peers.isEmpty() -> {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    CircularProgressIndicator(strokeWidth = 3.dp, modifier = Modifier.size(22.dp))
                                    Text(stringResource(R.string.searching), color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            else -> peers.forEachIndexed { index, p ->
                                if (index > 0) {
                                    HorizontalDivider(
                                        Modifier.padding(start = 80.dp, end = 16.dp),
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                }
                                ListItem(
                                    // Stays open until the files are read: the read grant may end with this screen.
                                    modifier = Modifier.clickable(enabled = !busy) {
                                        preparing.value = true
                                        Hub.send(p.mac, uris, text) { prepared.value = true }
                                    },
                                    leadingContent = { DeviceAvatar(p.model, p.mac) },
                                    headlineContent = {
                                        Text(p.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    },
                                    supportingContent = {
                                        Text(
                                            p.model.ifBlank { stringResource(R.string.apple_device) },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    trailingContent = {
                                        Icon(
                                            Icons.AutoMirrored.Rounded.Send,
                                            stringResource(R.string.send),
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    },
                                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        /** Outlive a rotation: the send started by the old instance finishes the new one. */
        private val preparing = kotlinx.coroutines.flow.MutableStateFlow(false)
        private val prepared = kotlinx.coroutines.flow.MutableStateFlow(false)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) Hub.discover(false, wake = WAKE) else Hub.sleepReceiver(WAKE)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(i: Intent): List<Uri> {
        val streams = when (i.action) {
            Intent.ACTION_SEND -> listOfNotNull(i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }
        // Some apps put the files only in the clip, which also carries the read grant.
        val clip = i.clipData
        val clipped = if (clip == null) emptyList() else (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        return (streams + clipped).distinct()
    }
}

private const val WAKE = "share-sheet"
