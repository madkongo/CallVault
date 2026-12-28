/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SignalCellularAlt
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.baba.callvault.R
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.transcription.cloud.CloudEndpoint
import com.baba.callvault.transcription.cloud.CloudKeySaver
import com.baba.callvault.transcription.cloud.CloudKeyStore
import com.baba.callvault.transcription.cloud.CloudTranscriptionClient
import com.baba.callvault.system.net.CleartextConsent
import com.baba.callvault.system.net.CustomServerNet
import com.baba.callvault.transcription.HttpOkRequeue
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.ui.theme.LocalCvBrand
import com.baba.callvault.ui.viewmodels.SettingsActions
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Where to transcribe" (issue #48, approved design A): on this phone, or a cloud service with the
 * user's own key. The chosen cloud row opens to its key, a Test button and where to get a key; under
 * the list sit the mobile-data switch and a note saying plainly where the audio goes.
 *
 * Choosing a cloud service for the first time asks first; Cancel keeps what was chosen before.
 * No prices, costs or "free" anywhere: we do not charge for this and do not speak for those who do.
 */
@Composable
internal fun TranscriptionServiceRows(preferences: AppPreferences, updateTrigger: Int, actions: SettingsActions) {
    val service = remember(updateTrigger) { preferences.getTranscriptionService() }
    val mobileData = remember(updateTrigger) { preferences.getTranscriptionCloudMobileData() }
    var pendingConsent by remember { mutableStateOf<TranscriptionService?>(null) }

    // The http OK notice's request (general r1 M1) is taken here once Settings shows these rows.
    // The custom server's rows act on it (CloudServiceDetails); with another service chosen there is no question to open.
    val httpOkWanted by HttpOkQuestion.wanted.collectAsStateWithLifecycle()
    LaunchedEffect(httpOkWanted, service) { if (httpOkWanted && service != TranscriptionService.CUSTOM) HttpOkQuestion.take() }

    SettingsSubHeader(stringResource(R.string.transcription_where_title))
    Column(Modifier.selectableGroup()) {
        TranscriptionService.entries.forEach { option ->
            val selected = option == service
            CloudServiceOption(option, selected) {
                when {
                    selected -> Unit
                    option.isCloud && !preferences.hasCloudConsent(option) -> pendingConsent = option
                    else -> actions.setTranscriptionService(option)
                }
            }
            if (selected && option.isCloud) CloudServiceDetails(option, preferences)
        }
    }

    if (service.isCloud) {
        SettingsToggleRow(
            icon = Icons.Filled.SignalCellularAlt,
            label = stringResource(R.string.transcription_cloud_mobile_data),
            description = stringResource(R.string.transcription_cloud_mobile_data_desc),
            checked = mobileData,
            onCheckedChange = { actions.setTranscriptionCloudMobileData(it) },
        )
        CloudPrivacyFootnote(serviceLabel(service))
    }

    pendingConsent?.let { asked ->
        CloudConsentDialog(
            serviceName = serviceLabel(asked),
            onConfirm = {
                preferences.recordCloudConsent(asked)
                actions.setTranscriptionService(asked)
                pendingConsent = null
            },
            onDismiss = { pendingConsent = null },
        )
    }
}

/** The name the user sees for [service]: the preset's, or "your server" for Custom. */
@Composable
private fun serviceLabel(service: TranscriptionService): String =
    service.preset?.displayName ?: stringResource(R.string.transcription_where_custom_service)

@Composable
private fun CloudServiceOption(option: TranscriptionService, selected: Boolean, onSelect: () -> Unit) {
    val title = when (option) {
        TranscriptionService.ON_DEVICE -> stringResource(R.string.transcription_where_on_device)
        TranscriptionService.CUSTOM -> stringResource(R.string.transcription_where_custom)
        else -> option.preset?.displayName.orEmpty()
    }
    val description = when (option) {
        TranscriptionService.ON_DEVICE -> stringResource(R.string.transcription_where_on_device_desc)
        TranscriptionService.GROQ -> stringResource(R.string.transcription_where_groq_desc)
        TranscriptionService.OPENROUTER -> stringResource(R.string.transcription_where_openrouter_desc)
        TranscriptionService.CUSTOM -> stringResource(R.string.transcription_where_custom_desc)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        // Display only; the row owns the tap and the semantics. Colours stated: see the M3-red rule.
        RadioButton(
            selected = selected,
            onClick = null,
            colors = RadioButtonDefaults.colors(
                selectedColor = MaterialTheme.colorScheme.primary,
                unselectedColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            modifier = Modifier.minimumInteractiveComponentSize(),
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                if (option == TranscriptionService.RECOMMENDED) RecommendedChip()
            }
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RecommendedChip() {
    Text(
        text = stringResource(R.string.transcription_where_recommended).uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    )
}

/** What the Test button last said, or null before it is pressed. */
private enum class TestState { RUNNING, WORKS, BAD_KEY, NO_TIMINGS, UNREACHABLE, REFUSED, NO_KEY, INCOMPLETE }

/**
 * The open cloud row: (Custom: address and model,) the key, Test, and where to get a key.
 *
 * The key is saved as it is typed — a moment after the last keystroke, off the main thread, sealed by
 * the Keystore — so there is no Save button to forget. Closing the page sooner saves it at once
 * ([CloudKeySaver.flush]). It is never logged.
 */
@Composable
private fun CloudServiceDetails(service: TranscriptionService, preferences: AppPreferences) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyStore = remember(service) { CloudKeyStore(context) }
    var key by remember(service) { mutableStateOf<String?>(null) }
    // Saves outside this page's lifetime, and flushes what is unsaved when the row leaves (review C27).
    val keySaver = remember { CloudKeySaver.shared(context) }
    DisposableEffect(service) { onDispose { keySaver.flush() } }
    var keyVisible by remember(service) { mutableStateOf(false) }
    var baseUrl by remember(service) { mutableStateOf(preferences.getTranscriptionCustomBaseUrl()) }
    var model by remember(service) { mutableStateOf(preferences.getTranscriptionCustomModel()) }
    var test by remember(service) { mutableStateOf<TestState?>(null) }
    val label = serviceLabel(service)
    // W3-G13 §2.5/§17.6: an http address that needs the user's OK before anything is sent (the warning row), and the open
    // question (the dialog), pinned to the host and network it was asked for.
    var httpWaiting by rememberSaveable(service) { mutableStateOf<HttpConsentAsk?>(null) }
    var httpAsk by rememberSaveable(service) { mutableStateOf<HttpConsentAsk?>(null) }
    // #640: the every-network OK is kept for this address (read back from prefs after each status read); a bump re-reads both.
    var httpAlways by rememberSaveable(service) { mutableStateOf(false) }
    var httpReread by rememberSaveable(service) { mutableStateOf(0) }

    // The "waiting for your OK" notice was tapped (general r1 M3): ask at once, or, when this network already has the OK,
    // queue the waiting recordings again at once. Read off the main thread (a bounded name lookup).
    val httpOkWanted by HttpOkQuestion.wanted.collectAsStateWithLifecycle()
    LaunchedEffect(service, httpOkWanted) {
        if (!httpOkWanted || service != TranscriptionService.CUSTOM || !HttpOkQuestion.take()) return@LaunchedEffect
        val status = withContext(Dispatchers.IO) { CustomServerNet.status(context, baseUrl) }
        when (HttpOkQuestion.onTap(status)) {
            HttpOkQuestion.OnTap.ASK -> httpAsk = HttpConsentAsk.of(status as CleartextConsent.Status.Ask, forTest = false)
            HttpOkQuestion.OnTap.QUEUE_AGAIN -> withContext(Dispatchers.IO) { HttpOkRequeue.afterOk(context) }
            HttpOkQuestion.OnTap.NOTHING -> {
                AppLogger.i(TAG, "The http OK notice was tapped, but the address cannot be sent to")
                HttpOkQuestion.reasonRes(status)?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
            }
        }
    }

    // What the address needs, read off the main thread (a bounded name lookup) a moment after the last keystroke.
    LaunchedEffect(service, baseUrl, httpReread) {
        if (service != TranscriptionService.CUSTOM || CloudEndpoint.validCustomBaseUrl(baseUrl) == null) {
            httpWaiting = null
            httpAlways = false
            return@LaunchedEffect
        }
        delay(HTTP_STATUS_DEBOUNCE_MS)
        val status = withContext(Dispatchers.IO) { CustomServerNet.status(context, baseUrl) }
        httpWaiting = (status as? CleartextConsent.Status.Ask)?.let { HttpConsentAsk.of(it, forTest = false) }
        httpAlways = withContext(Dispatchers.IO) { preferences.hasCustomHttpConsentEveryNetwork(CleartextConsent.originOf(baseUrl)) }
    }

    /** Runs the Test, after the http question when the address needs one. [pinnedOrigin]: a one-off "Send anyway". */
    fun startTest(endpoint: CloudEndpoint, typed: String, askFirst: Boolean, pinnedOrigin: String?) {
        test = TestState.RUNNING
        scope.launch {
            if (askFirst && service == TranscriptionService.CUSTOM) {
                val status = withContext(Dispatchers.IO) { CustomServerNet.status(context, endpoint.baseUrl) }
                if (status is CleartextConsent.Status.Ask) {
                    test = null
                    httpAsk = HttpConsentAsk.of(status, forTest = true)
                    return@launch
                }
            }
            val outcome = withContext(Dispatchers.IO) {
                runCatching { keyStore.set(service, typed) }
                    // The engine may now be set up: runs held for want of one are asked again (BabApps #576).
                    .onSuccess { com.baba.callvault.transcription.TranscriptionKick.request(context, com.baba.callvault.transcription.TranscriptionKick.Reason.MODEL_READY) }
                // Never a crash from a button: anything unexpected reads as "refused".
                runCatching { CloudTranscriptionClient.forEndpoint(context, endpoint, pinnedOrigin).test(endpoint, typed) }
                    .onFailure { AppLogger.w(TAG, "Key test failed (${it.javaClass.simpleName})") }
                    .getOrDefault(CloudTranscriptionClient.TestOutcome.REFUSED)
            }
            test = outcome.toTestState()
        }
    }

    /** After an OK asked by the Test: run it, if the address is still the one the OK was for. */
    fun testAfterOk(ask: HttpConsentAsk, pinnedOrigin: String?) {
        val endpoint = CloudEndpoint.resolve(service, baseUrl, model)
        if (ask.forTest && endpoint != null && CloudConsent.originIs(endpoint, ask.origin)) {
            startTest(endpoint, key.orEmpty(), askFirst = false, pinnedOrigin = pinnedOrigin)
        }
    }

    httpAsk?.let { ask ->
        HttpConsentDialog(
            ask = ask,
            onSend = {
                httpAsk = null
                scope.launch {
                    // The OK is kept only for a network that can be told apart; otherwise it covers this one Test.
                    // A kept OK also queues again the recordings that waited for it (general r1 M1), once each.
                    ask.networkKey?.let { key ->
                        withContext(Dispatchers.IO) {
                            preferences.grantCustomHttpConsent(ask.origin, key, ask.isPrivate)
                            HttpOkRequeue.afterOk(context)
                        }
                    }
                    // No key to keep it under (general r2 M1): one waiting recording is sent now, on a one-run token that
                    // is never stored; a failure ends FAILED with its own cause and the notice says so.
                    if (ask.networkKey == null && !ask.forTest) {
                        withContext(Dispatchers.IO) { HttpOkRequeue.oneNow(context, ask.origin, ask.isPrivate) }
                    }
                    httpWaiting = null
                    testAfterOk(ask, pinnedOrigin = ask.origin.takeIf { ask.networkKey == null })
                }
            },
            // #640: the OK for this server on every network; it is read back, so the row under the address says it only once kept.
            onAlways = {
                httpAsk = null
                scope.launch {
                    withContext(Dispatchers.IO) { HttpAlwaysOk.give(context, preferences, ask.origin, ask.isPrivate) }
                    httpReread++
                    testAfterOk(ask, pinnedOrigin = null)
                }
            },
            // Cancel sends nothing.
            onCancel = {
                httpAsk = null
                if (ask.forTest) test = null
            },
        )
    }

    // Read once, off the main thread: decrypting goes through the Keystore.
    LaunchedEffect(service) {
        // Through the saver: a key the previous page (before a rotation) is still saving wins over the
        // store, and a load that lands after typing began leaves the typing alone.
        val stored = keySaver.load(service)
        key = CloudKeySaver.fieldAfterLoad(current = key, loaded = stored)
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, top = 2.dp, bottom = 12.dp),
    ) {
        if (service == TranscriptionService.CUSTOM) {
            val urlInvalid = baseUrl.isNotBlank() && CloudEndpoint.validCustomBaseUrl(baseUrl) == null
            OutlinedTextField(
                value = baseUrl,
                onValueChange = {
                    baseUrl = it
                    preferences.setTranscriptionCustomBaseUrl(it)
                    test = null
                },
                label = { Text(stringResource(R.string.transcription_cloud_custom_url)) },
                placeholder = { Text(stringResource(R.string.transcription_cloud_custom_url_hint)) },
                isError = urlInvalid,
                supportingText = if (urlInvalid) {
                    { Text(stringResource(R.string.transcription_cloud_custom_url_invalid)) }
                } else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                colors = fieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            httpWaiting?.let { HttpConsentWarning(it, onOpen = { httpAsk = it }) }
            if (httpAlways) {
                HttpAlwaysAllowedLine(onForget = {
                    scope.launch {
                        withContext(Dispatchers.IO) { HttpAlwaysOk.forget(context, preferences) }
                        httpReread++
                    }
                })
            }
            OutlinedTextField(
                value = model,
                onValueChange = {
                    model = it
                    preferences.setTranscriptionCustomModel(it)
                    test = null
                },
                label = { Text(stringResource(R.string.transcription_cloud_custom_model)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                colors = fieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }

        OutlinedTextField(
            value = key.orEmpty(),
            onValueChange = {
                if (it != key) keySaver.typed(service, it)
                key = it
                test = null
            },
            label = {
                Text(
                    // Custom gets its own wording: "Your %1$s key" with "your server" read "Your your server key".
                    if (service.preset == null) stringResource(R.string.transcription_cloud_key_label_custom)
                    else stringResource(R.string.transcription_cloud_key_label, label)
                )
            },
            singleLine = true,
            visualTransformation = if (keyVisible) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            trailingIcon = {
                IconButton(onClick = { keyVisible = !keyVisible }) {
                    Icon(
                        imageVector = if (keyVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = stringResource(
                            if (keyVisible) R.string.transcription_cloud_key_hide else R.string.transcription_cloud_key_show
                        ),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            colors = fieldColors(),
            modifier = Modifier.fillMaxWidth(),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = test != TestState.RUNNING,
                onClick = {
                    val typed = key.orEmpty()
                    val endpoint = CloudEndpoint.resolve(service, baseUrl, model)
                    test = when {
                        endpoint == null -> TestState.INCOMPLETE
                        typed.isBlank() -> TestState.NO_KEY
                        else -> TestState.RUNNING
                    }
                    if (test != TestState.RUNNING || endpoint == null) return@Button
                    startTest(endpoint, typed, askFirst = true, pinnedOrigin = null)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Text(
                    stringResource(
                        if (test == TestState.RUNNING) R.string.transcription_cloud_testing else R.string.transcription_cloud_test
                    )
                )
            }
            Spacer(Modifier.width(12.dp))
            test?.takeIf { it != TestState.RUNNING }?.let { TestResultText(it, Modifier.weight(1f)) }
        }

        service.preset?.let { preset ->
            val uriHandler = LocalUriHandler.current
            TextButton(
                onClick = { runCatching { uriHandler.openUri(preset.keyPageUrl) } },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
            ) {
                Text(stringResource(R.string.transcription_cloud_get_key, preset.displayName))
                Spacer(Modifier.width(6.dp))
                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
    }
}

private fun CloudTranscriptionClient.TestOutcome.toTestState(): TestState = when (this) {
    CloudTranscriptionClient.TestOutcome.WORKS -> TestState.WORKS
    CloudTranscriptionClient.TestOutcome.BAD_KEY -> TestState.BAD_KEY
    CloudTranscriptionClient.TestOutcome.NO_TIMINGS -> TestState.NO_TIMINGS
    CloudTranscriptionClient.TestOutcome.UNREACHABLE -> TestState.UNREACHABLE
    CloudTranscriptionClient.TestOutcome.REFUSED -> TestState.REFUSED
}

@Composable
private fun TestResultText(state: TestState, modifier: Modifier) {
    val text = when (state) {
        TestState.WORKS -> R.string.transcription_cloud_test_ok
        TestState.BAD_KEY -> R.string.transcription_cloud_test_bad_key
        TestState.NO_TIMINGS -> R.string.transcription_cloud_test_no_timings
        TestState.UNREACHABLE -> R.string.transcription_cloud_test_unreachable
        TestState.REFUSED -> R.string.transcription_cloud_test_refused
        TestState.NO_KEY -> R.string.transcription_cloud_test_no_key
        TestState.INCOMPLETE, TestState.RUNNING -> R.string.transcription_cloud_test_incomplete
    }
    Text(
        text = stringResource(text),
        style = MaterialTheme.typography.bodySmall,
        color = if (state == TestState.WORKS) LocalCvBrand.current.success else MaterialTheme.colorScheme.error,
        modifier = modifier,
    )
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    focusedLabelColor = MaterialTheme.colorScheme.primary,
    cursorColor = MaterialTheme.colorScheme.primary,
)

/** Says, every time a cloud service is on, where the audio goes. Always shown: it is the consequence. */
@Composable
private fun CloudPrivacyFootnote(serviceName: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Lock,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp).padding(top = 1.dp),
        )
        Text(
            text = stringResource(R.string.transcription_cloud_privacy_note, serviceName),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Asked once per service, the first time it is chosen. Cancel changes nothing. */
@Composable
private fun CloudConsentDialog(serviceName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Cloud, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(stringResource(R.string.transcription_cloud_consent_title, serviceName)) },
        text = { Text(stringResource(R.string.transcription_cloud_consent_body, serviceName)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
            ) { Text(stringResource(R.string.transcription_cloud_consent_confirm, serviceName)) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.primary),
            ) { Text(stringResource(R.string.general_cancel)) }
        },
    )
}

private const val TAG = "CV:CloudSettings"

/** How long after the last keystroke the http address is classified (a name lookup, bounded to 2 s). */
private const val HTTP_STATUS_DEBOUNCE_MS = 600L

/** The http question is answered only for the address it was asked about (checklist Q9). */
private object CloudConsent {
    fun originIs(endpoint: CloudEndpoint, origin: String): Boolean = CleartextConsent.originOf(endpoint.baseUrl) == origin
}

/** How long after the last keystroke the key is sealed and saved. */
