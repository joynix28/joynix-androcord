// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material3.ButtonGroup
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.lyo.callrec.BuildConfig
import dev.lyo.callrec.R
import dev.lyo.callrec.di.AppContainer
import dev.lyo.callrec.recorder.DaemonHealth
import dev.lyo.callrec.settings.RecordingFormat
import dev.lyo.callrec.settings.TransportMode
import dev.lyo.callrec.ui.components.strategyQuality
import dev.lyo.callrec.ui.legal.LegalDisclaimerSheet
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val autoRecord by container.settings.autoRecord.collectAsState(initial = true)
    val ringback by container.settings.recordIncludingRingback.collectAsState(initial = true)
    val sampleRate by container.settings.sampleRate.collectAsState(initial = 16_000)
    val format by container.settings.format.collectAsState(initial = RecordingFormat.AAC)
    val sttBaseUrl by container.settings.sttBaseUrl.collectAsState(
        initial = dev.lyo.callrec.settings.AppSettings.DEFAULT_STT_BASE_URL,
    )
    val sttApiKey by container.settings.sttApiKey.collectAsState(initial = "")
    val sttModel by container.settings.sttModel.collectAsState(
        initial = dev.lyo.callrec.settings.AppSettings.DEFAULT_STT_MODEL,
    )
    val cleanupAgeDays by container.settings.autoCleanupMaxAgeDays.collectAsState(initial = null)
    val cleanupSizeGb by container.settings.autoCleanupMaxSizeGb.collectAsState(initial = null)
    val transportMode by container.settings.transportMode.collectAsState(initial = TransportMode.SHIZUKU)
    val shizukuHealth by container.shizuku.health.collectAsState()
    var shizukuTesting by remember { mutableStateOf(false) }
    var shizukuTestResult by remember { mutableStateOf<String?>(null) }
    val adbHost by container.settings.adbHost.collectAsState(initial = "127.0.0.1")
    val adbPairPort by container.settings.adbPairPort.collectAsState(initial = 0)
    val adbConnectPort by container.settings.adbConnectPort.collectAsState(initial = 0)
    val adbStatus by container.adb.status.collectAsState()
    val fallbackRemoteSubmix by container.settings.enableRemoteSubmixFallback.collectAsState(initial = true)
    val fallbackVoiceCommunication by container.settings.enableVoiceCommunicationFallback.collectAsState(initial = true)
    val fallbackRawMic by container.settings.enableRawMicFallback.collectAsState(initial = true)
    val capabilities by container.capabilities.flow.collectAsState(initial = null)
    val snackbar = remember { SnackbarHostState() }
    val cleanupAppliedMsg = stringResource(R.string.settings_cleanup_applied)
    var showLegalSheet by remember { mutableStateOf(false) }
    var adbPairCode by remember { mutableStateOf("") }
    var adbBusy by remember { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)) {

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = null)
                }
                Spacer(Modifier.size(4.dp))
                Text(
                    stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                )
            }

            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                // ── Transport privilégié ────────────────────────────────────
                SectionHeader(stringResource(R.string.settings_section_transport))
                SettingCard {
                    TransportRow(
                        current = transportMode,
                        onSelect = {
                            scope.launch {
                                container.settings.setTransportMode(it)
                                container.recorderClient.refresh()
                            }
                        },
                        shizukuHealth = shizukuHealth,
                        shizukuTesting = shizukuTesting,
                        shizukuTestResult = shizukuTestResult,
                        onTestShizuku = {
                            scope.launch {
                                shizukuTesting = true
                                shizukuTestResult = container.shizuku.testAndRepair()
                                shizukuTesting = false
                            }
                        },
                    )
                    if (transportMode == TransportMode.ADB) {
                        Divider()
                        Column(modifier = Modifier.padding(20.dp)) {
                            Text(
                                stringResource(R.string.settings_adb_status_title),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                adbStatus.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(12.dp))
                            OutlinedTextField(
                                value = adbHost,
                                onValueChange = { scope.launch { container.settings.setAdbHost(it) } },
                                label = { Text(stringResource(R.string.settings_adb_host)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = if (adbPairPort > 0) adbPairPort.toString() else "",
                                onValueChange = {
                                    val v = it.filter(Char::isDigit)
                                    scope.launch { container.settings.setAdbPairPort(v.toIntOrNull() ?: 0) }
                                },
                                label = { Text(stringResource(R.string.settings_adb_pair_port)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = adbPairCode,
                                onValueChange = { adbPairCode = it.filter(Char::isDigit).take(6) },
                                label = { Text(stringResource(R.string.settings_adb_pair_code)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = if (adbConnectPort > 0) adbConnectPort.toString() else "",
                                onValueChange = {
                                    val v = it.filter(Char::isDigit)
                                    scope.launch { container.settings.setAdbConnectPort(v.toIntOrNull() ?: 0) }
                                },
                                label = { Text(stringResource(R.string.settings_adb_connect_port)) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(12.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        adbBusy = true
                                        val r = container.adb.discoverPorts()
                                        snackbar.showSnackbar(r.getOrNull() ?: r.exceptionOrNull()?.message ?: "")
                                        adbBusy = false
                                    }
                                },
                                enabled = !adbBusy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.settings_adb_discover)) }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        adbBusy = true
                                        val r = container.adb.pair(adbHost, adbPairPort, adbPairCode)
                                        snackbar.showSnackbar(r.getOrNull() ?: r.exceptionOrNull()?.message ?: "")
                                        adbBusy = false
                                    }
                                },
                                enabled = !adbBusy && adbPairPort > 0 && adbPairCode.length == 6,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.settings_adb_pair)) }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        adbBusy = true
                                        val r = container.adb.connect(adbHost, adbConnectPort)
                                        snackbar.showSnackbar(r.getOrNull() ?: r.exceptionOrNull()?.message ?: "")
                                        adbBusy = false
                                    }
                                },
                                enabled = !adbBusy && adbConnectPort > 0,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.settings_adb_connect)) }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        adbBusy = true
                                        val r = container.adb.ensureDaemon()
                                        snackbar.showSnackbar(r.getOrNull() ?: r.exceptionOrNull()?.message ?: "")
                                        adbBusy = false
                                    }
                                },
                                enabled = !adbBusy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.settings_adb_start_daemon)) }
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        adbBusy = true
                                        val r = container.adb.testShell()
                                        snackbar.showSnackbar(r.getOrNull() ?: r.exceptionOrNull()?.message ?: "")
                                        adbBusy = false
                                    }
                                },
                                enabled = !adbBusy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.settings_adb_test_shell)) }
                        }
                    }
                }

                // ── Méthodes de secours ─────────────────────────────────────
                SectionHeader(stringResource(R.string.settings_section_fallbacks))
                SettingCard {
                    ToggleRow(
                        title = stringResource(R.string.settings_fallback_remote_submix),
                        desc = stringResource(R.string.settings_fallback_remote_submix_desc),
                        checked = fallbackRemoteSubmix,
                        onCheckedChange = { scope.launch { container.settings.setEnableRemoteSubmixFallback(it) } },
                    )
                    Divider()
                    ToggleRow(
                        title = stringResource(R.string.settings_fallback_voice_communication),
                        desc = stringResource(R.string.settings_fallback_voice_communication_desc),
                        checked = fallbackVoiceCommunication,
                        onCheckedChange = { scope.launch { container.settings.setEnableVoiceCommunicationFallback(it) } },
                    )
                    Divider()
                    ToggleRow(
                        title = stringResource(R.string.settings_fallback_raw_mic),
                        desc = stringResource(R.string.settings_fallback_raw_mic_desc),
                        checked = fallbackRawMic,
                        onCheckedChange = { scope.launch { container.settings.setEnableRawMicFallback(it) } },
                    )
                }

                // ── Recording behaviour ──────────────────────────────────────
                SectionHeader(stringResource(R.string.settings_section_recording))
                SettingCard {
                    ToggleRow(
                        title = stringResource(R.string.settings_auto_record),
                        desc = stringResource(R.string.settings_auto_record_desc),
                        checked = autoRecord,
                        onCheckedChange = { scope.launch { container.settings.setAutoRecord(it) } },
                    )
                    Divider()
                    ToggleRow(
                        title = stringResource(R.string.settings_ringback),
                        desc = stringResource(R.string.settings_ringback_desc),
                        checked = ringback,
                        onCheckedChange = { scope.launch { container.settings.setRecordIncludingRingback(it) } },
                    )
                    Divider()
                    SampleRateRow(
                        current = sampleRate,
                        onSelect = {
                            scope.launch {
                                container.settings.setSampleRate(it)
                                container.recorder.setSampleRate(it)
                            }
                        },
                    )
                    Divider()
                    FormatRow(
                        current = format,
                        onSelect = { scope.launch { container.settings.setFormat(it) } },
                    )
                }

                // ── Calibration ─────────────────────────────────────────────
                SectionHeader(stringResource(R.string.settings_section_calibration))
                SettingCard {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            stringResource(R.string.settings_calibration_status),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(6.dp))
                        val preferred = capabilities?.preferredStrategy
                        val statusText = if (preferred != null) {
                            strategyQuality(preferred)
                        } else {
                            stringResource(R.string.settings_calibration_unknown)
                        }
                        Text(
                            statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(16.dp))
                        Text(
                            stringResource(R.string.settings_calibration_reset_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        val calibrationDone = stringResource(R.string.settings_calibration_done)
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    container.capabilities.clear()
                                    snackbar.showSnackbar(calibrationDone)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.RestartAlt, contentDescription = null)
                            Spacer(Modifier.size(8.dp))
                            Text(stringResource(R.string.settings_calibration_reset))
                        }
                    }
                }

                // ── Transcription (cloud STT, BYOK) ─────────────────────────
                SectionHeader(stringResource(R.string.settings_section_transcribe))
                SettingCard {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            stringResource(R.string.settings_transcribe_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = sttBaseUrl,
                            onValueChange = { scope.launch { container.settings.setSttBaseUrl(it) } },
                            label = { Text(stringResource(R.string.settings_transcribe_base_url)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = sttApiKey,
                            onValueChange = { scope.launch { container.settings.setSttApiKey(it) } },
                            label = { Text(stringResource(R.string.settings_transcribe_api_key)) },
                            singleLine = true,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = sttModel,
                            onValueChange = { scope.launch { container.settings.setSttModel(it) } },
                            label = { Text(stringResource(R.string.settings_transcribe_model)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                // ── Auto-cleanup ────────────────────────────────────────────
                SectionHeader(stringResource(R.string.settings_section_cleanup))
                SettingCard {
                    CleanupChooserRow(
                        title = stringResource(R.string.settings_cleanup_age_title),
                        desc = stringResource(R.string.settings_cleanup_age_desc),
                        choices = AGE_CHOICES,
                        labelFor = { value ->
                            if (value == null) stringResource(R.string.settings_cleanup_off)
                            else if (value == 365) stringResource(R.string.settings_cleanup_year_short)
                            else stringResource(R.string.settings_cleanup_days_short, value)
                        },
                        current = cleanupAgeDays,
                        onSelect = { v ->
                            scope.launch {
                                container.settings.setAutoCleanupMaxAgeDays(v)
                                if (v != null) snackbar.showSnackbar(cleanupAppliedMsg)
                            }
                        },
                    )
                    Divider()
                    CleanupChooserRow(
                        title = stringResource(R.string.settings_cleanup_size_title),
                        desc = stringResource(R.string.settings_cleanup_size_desc),
                        choices = SIZE_CHOICES,
                        labelFor = { value ->
                            if (value == null) stringResource(R.string.settings_cleanup_off)
                            else stringResource(R.string.settings_cleanup_gb_short, value)
                        },
                        current = cleanupSizeGb,
                        onSelect = { v ->
                            scope.launch {
                                container.settings.setAutoCleanupMaxSizeGb(v)
                                if (v != null) snackbar.showSnackbar(cleanupAppliedMsg)
                            }
                        },
                    )
                }

                // ── About ───────────────────────────────────────────────────
                SectionHeader(stringResource(R.string.settings_section_about))
                SettingCard {
                    InfoRow(
                        title = stringResource(R.string.settings_version),
                        value = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    )
                    Divider()
                    InfoRow(
                        title = stringResource(R.string.settings_storage_path),
                        value = ctx.getExternalFilesDir(null)?.resolve("recordings")?.absolutePath
                            ?: ctx.filesDir.resolve("recordings").absolutePath,
                    )
                    Divider()
                    LinkRow(
                        title = stringResource(R.string.settings_legal_title),
                        subtitle = stringResource(R.string.settings_legal_subtitle),
                        onClick = { showLegalSheet = true },
                    )
                }

                Spacer(Modifier.height(40.dp))
            }
        }

        SnackbarHost(
            hostState = snackbar,
            modifier = Modifier
                .windowInsetsPadding(WindowInsets.systemBars)
                .padding(16.dp),
        )

        if (showLegalSheet) {
            LegalDisclaimerSheet(
                requireAck = false,
                onAccept = { showLegalSheet = false },
                onDismiss = { showLegalSheet = false },
            )
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 4.dp),
    )
}

@Composable
private fun SettingCard(content: @Composable () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column { content() }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    desc: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.size(12.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun SampleRateRow(
    current: Int,
    onSelect: (Int) -> Unit,
) {
    Column(modifier = Modifier.padding(20.dp)) {
        Text(
            stringResource(R.string.settings_sample_rate),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            stringResource(R.string.settings_sample_rate_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        // Expressive ButtonGroup: ToggleButton's default shapes() animates the
        // corner radius from rounded → square on press → checked-square. Reads
        // as "I committed" rather than the legacy chip's flat colour swap.
        ButtonGroup(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(8_000, 16_000, 48_000).forEach { rate ->
                ToggleButton(
                    checked = current == rate,
                    onCheckedChange = { onSelect(rate) },
                    shapes = ToggleButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) { Text("${rate / 1000} kHz") }
            }
        }
    }
}

@Composable
private fun TransportRow(
    current: TransportMode,
    onSelect: (TransportMode) -> Unit,
    shizukuHealth: DaemonHealth,
    shizukuTesting: Boolean,
    shizukuTestResult: String?,
    onTestShizuku: () -> Unit,
) {
    Column(modifier = Modifier.padding(20.dp)) {
        Text(
            stringResource(R.string.settings_transport_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            stringResource(R.string.settings_transport_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        val options = listOf(
            TransportMode.SHIZUKU to stringResource(R.string.settings_transport_shizuku),
            TransportMode.ADB to stringResource(R.string.settings_transport_adb),
        )
        ButtonGroup(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { (mode, label) ->
                ToggleButton(
                    checked = current == mode,
                    onCheckedChange = { onSelect(mode) },
                    shapes = ToggleButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) { Text(label) }
            }
        }
        if (current == TransportMode.SHIZUKU) {
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(
                    when (shizukuHealth) {
                        is DaemonHealth.Bound -> R.string.settings_shizuku_status_bound
                        DaemonHealth.Idle -> R.string.settings_shizuku_status_idle
                        DaemonHealth.NoPermission -> R.string.settings_shizuku_status_no_permission
                        DaemonHealth.NotRunning -> R.string.settings_shizuku_status_not_running
                        DaemonHealth.NotInstalled -> R.string.settings_shizuku_status_not_installed
                        DaemonHealth.Stale -> R.string.settings_shizuku_status_stale
                        is DaemonHealth.Unhealthy -> R.string.settings_shizuku_status_unhealthy
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onTestShizuku,
                enabled = !shizukuTesting,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    stringResource(
                        if (shizukuTesting) R.string.settings_shizuku_testing
                        else R.string.settings_shizuku_test,
                    ),
                )
            }
            shizukuTestResult?.let { result ->
                Spacer(Modifier.height(8.dp))
                Text(
                    result,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FormatRow(
    current: RecordingFormat,
    onSelect: (RecordingFormat) -> Unit,
) {
    Column(modifier = Modifier.padding(20.dp)) {
        Text(
            stringResource(R.string.settings_format),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            stringResource(R.string.settings_format_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        val options = listOf(
            RecordingFormat.AAC to stringResource(R.string.settings_format_aac),
            RecordingFormat.WAV to stringResource(R.string.settings_format_wav),
        )
        ButtonGroup(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { (fmt, label) ->
                ToggleButton(
                    checked = current == fmt,
                    onCheckedChange = { onSelect(fmt) },
                    shapes = ToggleButtonDefaults.shapes(),
                    modifier = Modifier.weight(1f),
                ) { Text(label) }
            }
        }
    }
}

@Composable
private fun LinkRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            Icons.Outlined.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun InfoRow(title: String, value: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(20.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Divider() {
    androidx.compose.material3.HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        modifier = Modifier.padding(horizontal = 20.dp),
    )
}

// Cleanup choice sets — first entry (`null`) is always "off" so the user
// can return to the default "no auto-cleanup" state. Day choices match the
// spec: 7 / 14 / 30 / 60 / 90 / 180 / 365.
private val AGE_CHOICES: List<Int?> = listOf(null, 7, 14, 30, 60, 90, 180, 365)

// GB choices: 1 / 2 / 5 / 10 / 20 / 50 + an "off" entry.
private val SIZE_CHOICES: List<Int?> = listOf(null, 1, 2, 5, 10, 20, 50)

/**
 * Generic title + description + horizontally-flowing chip group used by
 * both auto-cleanup rows. `null` in [choices] represents the OFF choice
 * (rendered as "Не очищати" via [labelFor]).
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun CleanupChooserRow(
    title: String,
    desc: String,
    choices: List<Int?>,
    labelFor: @Composable (Int?) -> String,
    current: Int?,
    onSelect: (Int?) -> Unit,
) {
    Column(modifier = Modifier.padding(20.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            desc,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        Text(
            stringResource(R.string.settings_cleanup_label_keep),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(6.dp))
        // FlowRow + ToggleButton — chip-style wrap because seven choices
        // wouldn't fit a single ButtonGroup row. The ToggleButton shape morph
        // still gives the "I committed" tactility of the M3 Expressive
        // canonical ButtonGroup picker.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            choices.forEach { value ->
                ToggleButton(
                    checked = current == value,
                    onCheckedChange = { onSelect(value) },
                    shapes = ToggleButtonDefaults.shapes(),
                ) { Text(labelFor(value)) }
            }
        }
    }
}
