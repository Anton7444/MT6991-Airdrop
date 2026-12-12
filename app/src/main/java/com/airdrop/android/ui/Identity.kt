package com.airdrop.android.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.airdrop.android.R
import com.airdrop.android.daemon.AppleIdentity
import com.airdrop.android.daemon.Hub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Import of a Mac's Apple ID identity, and what to do with it. */
@Composable
fun IdentityCard() {
    val state by AppleIdentity.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var cert by remember { mutableStateOf<Uri?>(null) }
    var key by remember { mutableStateOf<Uri?>(null) }
    var record by remember { mutableStateOf<Uri?>(null) }
    var password by remember { mutableStateOf("") }

    fun work(block: () -> String?) {
        busy = true
        scope.launch {
            error = withContext(Dispatchers.IO) { block() }
            busy = false
            Hub.checkHealthNow() // starts or stops the receive filter to match
        }
    }

    val pickCert = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { cert = it }
    val pickKey = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { key = it }
    val pickRecord = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { record = it }
    val pickContacts = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work { AppleIdentity.importContacts(uri) }
    }
    LaunchedEffect(state.imported) {
        while (state.imported) {
            withContext(Dispatchers.IO) { AppleIdentity.refreshProxyState() }
            delay(3_000)
        }
    }

    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.id_title), style = MaterialTheme.typography.titleMedium)
            if (!state.imported) {
                Text(stringResource(R.string.id_intro), style = MaterialTheme.typography.bodyMedium)
                PickButton("certificate.pem", cert) { pickCert.launch(arrayOf("*/*")) }
                PickButton("key.pem", key) { pickKey.launch(arrayOf("*/*")) }
                PickButton("validation_record.cms", record) { pickRecord.launch(arrayOf("*/*")) }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text(stringResource(R.string.id_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    enabled = !busy && cert != null && key != null && record != null,
                    onClick = {
                        val (c, k, r) = Triple(cert!!, key!!, record!!)
                        val p = password
                        password = ""
                        work { AppleIdentity.import(c, k, r, p) }
                    },
                ) { Text(stringResource(R.string.id_import)) }
            } else {
                Text(
                    stringResource(R.string.id_imported, DateFormat.getDateInstance().format(Date(state.notAfter * 1000))),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.id_contacts_only), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(
                        checked = state.contactsOnly,
                        enabled = !busy,
                        onCheckedChange = { on ->
                            AppleIdentity.setContactsOnly(on)
                            Hub.checkHealthNow()
                        },
                    )
                }
                Text(stringResource(R.string.id_contacts_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(enabled = !busy, onClick = { pickContacts.launch(arrayOf("text/*", "*/*")) }) {
                    Text(stringResource(R.string.id_import_contacts, state.contacts))
                }
                Text(
                    stringResource(
                        if (!state.contactsOnly) R.string.id_everyone else when (state.proxy) {
                            "ACTIVE" -> R.string.id_filter_active
                            "WAITING" -> R.string.id_filter_waiting
                            "" -> R.string.id_filter_off
                            else -> R.string.id_filter_failed
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.contactsOnly) Text(
                    stringResource(R.string.id_filter_notice),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.proxy == "ACTIVE") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                )
                TextButton(enabled = !busy, onClick = { work { AppleIdentity.clear(); null } }) {
                    Text(stringResource(R.string.id_clear))
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun PickButton(wanted: String, picked: Uri?, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(if (picked == null) wanted else "$wanted ✓")
    }
}
