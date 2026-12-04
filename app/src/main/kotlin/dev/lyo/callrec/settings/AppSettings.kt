// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** On-disk container choice. AAC defaults — ~5–8x smaller than WAV for voice. */
enum class RecordingFormat { WAV, AAC }

/**
 * Privileged transport used to reach the shell-UID recorder.
 *
 * Shizuku is the default. ADB is an integrated alternative selectable in
 * Settings: the app pairs with wireless debugging once, starts the same
 * shell recorder as a local daemon, then talks to it over loopback.
 */
enum class TransportMode { SHIZUKU, ADB }

/**
 * User-tunable knobs. Defaults reflect our recommendations from
 * IMPLEMENTATION_GUIDE §1.5 and §10:
 *  - 16 kHz (HAL native; doubles the bandwidth vs an 8 kHz baseline).
 *  - Auto-record on OFFHOOK including ringback.
 *  - Onboarding completed flag — drives the launch destination.
 */
class AppSettings(private val store: DataStore<Preferences>) {

    val sampleRate: Flow<Int> = store.data.map { it[KEY_SAMPLE_RATE] ?: 16_000 }
    suspend fun setSampleRate(v: Int) = store.edit { it[KEY_SAMPLE_RATE] = v }

    val autoRecord: Flow<Boolean> = store.data.map { it[KEY_AUTO_RECORD] ?: true }
    suspend fun setAutoRecord(v: Boolean) = store.edit { it[KEY_AUTO_RECORD] = v }

    val onboardingDone: Flow<Boolean> = store.data.map { it[KEY_ONBOARDING_DONE] ?: false }
    suspend fun setOnboardingDone(v: Boolean) = store.edit { it[KEY_ONBOARDING_DONE] = v }

    // Versioned key (`_v1`) so a future material change to the disclaimer text
    // can be republished by bumping to `_v2` — all users see the refreshed
    // sheet again without a one-shot migration.
    val disclaimerAccepted: Flow<Boolean> = store.data.map { it[KEY_DISCLAIMER_ACCEPTED] ?: false }
    suspend fun setDisclaimerAccepted(v: Boolean) = store.edit { it[KEY_DISCLAIMER_ACCEPTED] = v }

    val recordIncludingRingback: Flow<Boolean> = store.data.map { it[KEY_RING_INCLUDED] ?: true }
    suspend fun setRecordIncludingRingback(v: Boolean) = store.edit { it[KEY_RING_INCLUDED] = v }

    val format: Flow<RecordingFormat> = store.data.map {
        runCatching { RecordingFormat.valueOf(it[KEY_FORMAT] ?: RecordingFormat.AAC.name) }
            .getOrDefault(RecordingFormat.AAC)
    }
    suspend fun setFormat(v: RecordingFormat) = store.edit { it[KEY_FORMAT] = v.name }

    val transportMode: Flow<TransportMode> = store.data.map {
        runCatching { TransportMode.valueOf(it[KEY_TRANSPORT_MODE] ?: TransportMode.SHIZUKU.name) }
            .getOrDefault(TransportMode.SHIZUKU)
    }
    suspend fun setTransportMode(v: TransportMode) = store.edit { it[KEY_TRANSPORT_MODE] = v.name }

    val adbHost: Flow<String> = store.data.map { it[KEY_ADB_HOST] ?: "127.0.0.1" }
    suspend fun setAdbHost(v: String) = store.edit { it[KEY_ADB_HOST] = v.ifBlank { "127.0.0.1" } }

    val adbPairPort: Flow<Int> = store.data.map { it[KEY_ADB_PAIR_PORT] ?: 0 }
    suspend fun setAdbPairPort(v: Int) = store.edit { it[KEY_ADB_PAIR_PORT] = v }

    val adbConnectPort: Flow<Int> = store.data.map { it[KEY_ADB_CONNECT_PORT] ?: 0 }
    suspend fun setAdbConnectPort(v: Int) = store.edit { it[KEY_ADB_CONNECT_PORT] = v }

    val adbPaired: Flow<Boolean> = store.data.map { it[KEY_ADB_PAIRED] ?: false }
    suspend fun setAdbPaired(v: Boolean) = store.edit { it[KEY_ADB_PAIRED] = v }

    val adbDaemonPort: Flow<Int> = store.data.map { it[KEY_ADB_DAEMON_PORT] ?: DEFAULT_ADB_DAEMON_PORT }
    suspend fun setAdbDaemonPort(v: Int) = store.edit { it[KEY_ADB_DAEMON_PORT] = v }

    val adbToken: Flow<String> = store.data.map { it[KEY_ADB_TOKEN] ?: "" }
    suspend fun setAdbToken(v: String) = store.edit { it[KEY_ADB_TOKEN] = v }

    val enableRemoteSubmixFallback: Flow<Boolean> = store.data.map { it[KEY_FALLBACK_REMOTE_SUBMIX] ?: true }
    suspend fun setEnableRemoteSubmixFallback(v: Boolean) = store.edit { it[KEY_FALLBACK_REMOTE_SUBMIX] = v }

    val enableVoiceCommunicationFallback: Flow<Boolean> = store.data.map { it[KEY_FALLBACK_VOICE_COMMUNICATION] ?: true }
    suspend fun setEnableVoiceCommunicationFallback(v: Boolean) = store.edit { it[KEY_FALLBACK_VOICE_COMMUNICATION] = v }

    val enableRawMicFallback: Flow<Boolean> = store.data.map { it[KEY_FALLBACK_RAW_MIC] ?: true }
    suspend fun setEnableRawMicFallback(v: Boolean) = store.edit { it[KEY_FALLBACK_RAW_MIC] = v }

    // Cloud STT via OpenAI-compatible API. Default = Google's compat layer
    // with a multimodal Gemini Flash, which natively accepts audio input.
    // The user supplies their own API key (BYOK) — we never proxy.
    val sttBaseUrl: Flow<String> = store.data.map {
        it[KEY_STT_BASE_URL] ?: DEFAULT_STT_BASE_URL
    }
    suspend fun setSttBaseUrl(v: String) = store.edit { it[KEY_STT_BASE_URL] = v }

    // Stored encrypted via Android Keystore-backed AES/GCM (see CryptoBox);
    // legacy plaintext keys load via passthrough until the next save re-encrypts.
    val sttApiKey: Flow<String> = store.data.map {
        val raw = it[KEY_STT_API_KEY] ?: ""
        if (raw.isBlank()) "" else dev.lyo.callrec.core.CryptoBox.decryptOrPassthrough(raw)
    }
    suspend fun setSttApiKey(v: String) = store.edit {
        if (v.isBlank()) it.remove(KEY_STT_API_KEY)
        else it[KEY_STT_API_KEY] = dev.lyo.callrec.core.CryptoBox.encrypt(v)
    }

    val sttModel: Flow<String> = store.data.map { it[KEY_STT_MODEL] ?: DEFAULT_STT_MODEL }
    suspend fun setSttModel(v: String) = store.edit { it[KEY_STT_MODEL] = v }

    /**
     * Auto-cleanup: max-age policy. `null` (the default) means OFF — no
     * recordings are deleted by age. When set, recordings older than N days
     * are pruned at app start. Allowed values: 7 / 14 / 30 / 60 / 90 / 180 / 365.
     */
    val autoCleanupMaxAgeDays: Flow<Int?> = store.data.map {
        val v = it[KEY_CLEANUP_MAX_AGE_DAYS] ?: 0
        if (v <= 0) null else v
    }
    suspend fun setAutoCleanupMaxAgeDays(v: Int?) = store.edit {
        if (v == null || v <= 0) it.remove(KEY_CLEANUP_MAX_AGE_DAYS)
        else it[KEY_CLEANUP_MAX_AGE_DAYS] = v
    }

    /**
     * Auto-cleanup: max-size policy in whole gigabytes. `null` means OFF.
     * When set, oldest non-favourite recordings are pruned until total
     * recording size is below the cap. Allowed values: 1 / 2 / 5 / 10 / 20 / 50.
     */
    val autoCleanupMaxSizeGb: Flow<Int?> = store.data.map {
        val v = it[KEY_CLEANUP_MAX_SIZE_GB] ?: 0
        if (v <= 0) null else v
    }
    suspend fun setAutoCleanupMaxSizeGb(v: Int?) = store.edit {
        if (v == null || v <= 0) it.remove(KEY_CLEANUP_MAX_SIZE_GB)
        else it[KEY_CLEANUP_MAX_SIZE_GB] = v
    }

    companion object {
        // OpenRouter — proxies the same OpenAI chat-completions schema across
        // hundreds of providers, accepts audio attachments natively for
        // multimodal models. The default model uses OpenRouter's slug format.
        const val DEFAULT_STT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_STT_MODEL = "gemini-3.5-transcribe"
        const val DEFAULT_ADB_DAEMON_PORT = 49_321
    }

    private object Keys {
        val SAMPLE_RATE = intPreferencesKey("sample_rate")
        val AUTO_RECORD = booleanPreferencesKey("auto_record")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val DISCLAIMER_ACCEPTED = booleanPreferencesKey("disclaimer_accepted_v1")
        val RING_INCLUDED = booleanPreferencesKey("ring_included")
        val FORMAT = stringPreferencesKey("recording_format")
        val STT_BASE_URL = stringPreferencesKey("stt_base_url")
        val STT_API_KEY = stringPreferencesKey("stt_api_key")
        val STT_MODEL = stringPreferencesKey("stt_model")
        val CLEANUP_MAX_AGE_DAYS = intPreferencesKey("auto_cleanup_max_age_days")
        val CLEANUP_MAX_SIZE_GB = intPreferencesKey("auto_cleanup_max_size_gb")
        val TRANSPORT_MODE = stringPreferencesKey("transport_mode")
        val ADB_HOST = stringPreferencesKey("adb_host")
        val ADB_PAIR_PORT = intPreferencesKey("adb_pair_port")
        val ADB_CONNECT_PORT = intPreferencesKey("adb_connect_port")
        val ADB_PAIRED = booleanPreferencesKey("adb_paired")
        val ADB_DAEMON_PORT = intPreferencesKey("adb_daemon_port")
        val ADB_TOKEN = stringPreferencesKey("adb_token")
        val FALLBACK_REMOTE_SUBMIX = booleanPreferencesKey("fallback_remote_submix")
        val FALLBACK_VOICE_COMMUNICATION = booleanPreferencesKey("fallback_voice_communication")
        val FALLBACK_RAW_MIC = booleanPreferencesKey("fallback_raw_mic")
    }

    private val KEY_SAMPLE_RATE get() = Keys.SAMPLE_RATE
    private val KEY_AUTO_RECORD get() = Keys.AUTO_RECORD
    private val KEY_ONBOARDING_DONE get() = Keys.ONBOARDING_DONE
    private val KEY_DISCLAIMER_ACCEPTED get() = Keys.DISCLAIMER_ACCEPTED
    private val KEY_RING_INCLUDED get() = Keys.RING_INCLUDED
    private val KEY_FORMAT get() = Keys.FORMAT
    private val KEY_STT_BASE_URL get() = Keys.STT_BASE_URL
    private val KEY_STT_API_KEY get() = Keys.STT_API_KEY
    private val KEY_STT_MODEL get() = Keys.STT_MODEL
    private val KEY_CLEANUP_MAX_AGE_DAYS get() = Keys.CLEANUP_MAX_AGE_DAYS
    private val KEY_CLEANUP_MAX_SIZE_GB get() = Keys.CLEANUP_MAX_SIZE_GB
    private val KEY_TRANSPORT_MODE get() = Keys.TRANSPORT_MODE
    private val KEY_ADB_HOST get() = Keys.ADB_HOST
    private val KEY_ADB_PAIR_PORT get() = Keys.ADB_PAIR_PORT
    private val KEY_ADB_CONNECT_PORT get() = Keys.ADB_CONNECT_PORT
    private val KEY_ADB_PAIRED get() = Keys.ADB_PAIRED
    private val KEY_ADB_DAEMON_PORT get() = Keys.ADB_DAEMON_PORT
    private val KEY_ADB_TOKEN get() = Keys.ADB_TOKEN
    private val KEY_FALLBACK_REMOTE_SUBMIX get() = Keys.FALLBACK_REMOTE_SUBMIX
    private val KEY_FALLBACK_VOICE_COMMUNICATION get() = Keys.FALLBACK_VOICE_COMMUNICATION
    private val KEY_FALLBACK_RAW_MIC get() = Keys.FALLBACK_RAW_MIC
}
