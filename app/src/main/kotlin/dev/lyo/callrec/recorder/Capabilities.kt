// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import android.content.Context
import android.media.MediaRecorder.AudioSource
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Persisted knowledge about which capture strategy actually worked on this
 * exact device + OS build. Critical for two reasons:
 *
 *   1. Avoids burning ~3 seconds of every call on the fallback ladder when
 *      we already know the answer.
 *   2. Acts as the "we observed silence on strategy X — don't try it again
 *      this OS build" memory, so a one-time HAL refusal doesn't haunt every
 *      future call.
 *
 * Cache is keyed on [Build.FINGERPRINT] so an OS update auto-invalidates it.
 */
@Serializable
data class Capabilities(
    val fingerprint: String,
    /** Last strategy we *successfully* recorded with (audible). */
    val preferredStrategy: Strategy?,
    /** Strategies we observed produce silence on this build — skip them. */
    val knownSilent: Set<Strategy> = emptySet(),
    /** Strategies whose AudioRecord ctor failed outright on the device. */
    val knownFailedInit: Set<Strategy> = emptySet(),
    /**
     * Dual strategies observed with exactly one side silent for a whole
     * call (e.g. MIC dead in-call on some Xiaomi HALs while the downlink
     * works). Not blacklisted — the live side may still be the best
     * fallback — but demoted below every other strategy so a dual pairing
     * the live side with a live complement gets its chance first.
     */
    val halfSilent: Set<Strategy> = emptySet(),
    /**
     * Per-strategy count of consecutive silent probes. We only promote to
     * [knownSilent] after [SILENT_STRIKES_BEFORE_BLACKLIST] in a row, because
     * Samsung modems are non-deterministically slow to open the audio path —
     * one silent probe may simply mean "we sampled before the path was hot".
     * Audible verdict resets the counter for that strategy.
     */
    val silentStrikes: Map<Strategy, Int> = emptyMap(),
) {
    companion object {
        const val SILENT_STRIKES_BEFORE_BLACKLIST = 3
    }
}

/** Optional fallback families tried after the cellular VOICE_* sources. */
enum class FallbackGroup { CORE, REMOTE_SUBMIX, VOICE_COMMUNICATION, RAW_MIC, MIC }

data class FallbackOptions(
    val remoteSubmix: Boolean = true,
    val voiceCommunication: Boolean = true,
    val rawMic: Boolean = true,
) {
    fun allows(strategy: Strategy): Boolean = when (strategy.fallbackGroup) {
        FallbackGroup.CORE, FallbackGroup.MIC -> true
        FallbackGroup.REMOTE_SUBMIX -> remoteSubmix
        FallbackGroup.VOICE_COMMUNICATION -> voiceCommunication
        FallbackGroup.RAW_MIC -> rawMic
    }
}

/**
 * Moves [halfSilent] strategies to the end of [ladder], preserving the
 * relative order of everything else. Pure function so the ordering rule
 * is unit-testable without Android.
 */
internal fun demoteHalfSilent(ladder: List<Strategy>, halfSilent: Set<Strategy>): List<Strategy> =
    if (halfSilent.isEmpty()) ladder
    else ladder.filterNot { it in halfSilent } + ladder.filter { it in halfSilent }

/** A capture attempt, ordered from most-preferred to last-resort. */
@Serializable
enum class Strategy(
    val uplinkSource: Int?,
    val downlinkSource: Int?,
    val singleSource: Int?,
    val stereo: Boolean,
    val isDual: Boolean,
    val fallbackGroup: FallbackGroup = FallbackGroup.CORE,
) {
    DualUplinkDownlink(AudioSource.VOICE_UPLINK, AudioSource.VOICE_DOWNLINK, null, false, true),
    DualMicDownlink(AudioSource.MIC, AudioSource.VOICE_DOWNLINK, null, false, true),
    // Sur certains HAL (Xiaomi), MIC est muet pendant un appel alors que le
    // micro brut UNPROCESSED capte encore la voix locale : le jumeler à la
    // descente avant de passer aux sources uniques.
    DualUnprocessedDownlink(AudioSource.UNPROCESSED, AudioSource.VOICE_DOWNLINK, null, false, true),
    SingleVoiceCallStereo(null, null, AudioSource.VOICE_CALL, true, false),
    SingleVoiceCallMono(null, null, AudioSource.VOICE_CALL, false, false),

    // Secours hors VOICE_* : REMOTE_SUBMIX capte le mix de sortie système.
    // Sur certains appareils/VoIP il contient la voix distante ; sur un appel
    // cellulaire il peut être silencieux, donc l’échelle le vérifie comme les
    // autres stratégies avant de l’adopter.
    // REMOTE_SUBMIX ne contient que la voix distante. Le jumeler au micro
    // brut (qui capte la voix locale même quand MIC est muet pendant
    // l’appel) pour ne pas perdre son propre côté.
    DualUnprocessedRemoteSubmix(AudioSource.UNPROCESSED, AudioSource.REMOTE_SUBMIX, null, false, true, FallbackGroup.REMOTE_SUBMIX),
    DualMicRemoteSubmix(AudioSource.MIC, AudioSource.REMOTE_SUBMIX, null, false, true, FallbackGroup.REMOTE_SUBMIX),
    SingleRemoteSubmixStereo(null, null, AudioSource.REMOTE_SUBMIX, true, false, FallbackGroup.REMOTE_SUBMIX),

    // Secours micro optimisé communication : annulation d’écho/réduction de
    // bruit orientées VoIP. Utile si le HAL expose mieux cette voie que MIC.
    SingleVoiceCommunication(null, null, AudioSource.VOICE_COMMUNICATION, false, false, FallbackGroup.VOICE_COMMUNICATION),

    // Secours micro brut : moins de traitement, meilleur en haut-parleur pour
    // capter acoustiquement les deux côtés quand les sources d’appel refusent.
    SingleUnprocessed(null, null, AudioSource.UNPROCESSED, false, false, FallbackGroup.RAW_MIC),
    SingleCamcorder(null, null, AudioSource.CAMCORDER, false, false, FallbackGroup.RAW_MIC),

    SingleMic(null, null, AudioSource.MIC, false, false, FallbackGroup.MIC);

    val displayName: String get() = when (this) {
        DualUplinkDownlink -> "Double : montée + descente"
        DualMicDownlink -> "Double : micro + descente"
        DualUnprocessedDownlink -> "Double : micro brut + descente"
        SingleVoiceCallStereo -> "Appel stéréo"
        SingleVoiceCallMono -> "Appel mono"
        DualUnprocessedRemoteSubmix -> "Secours : micro brut + sortie système"
        DualMicRemoteSubmix -> "Secours : micro + sortie système"
        SingleRemoteSubmixStereo -> "Secours : sortie système"
        SingleVoiceCommunication -> "Secours : micro communication"
        SingleUnprocessed -> "Secours : micro brut"
        SingleCamcorder -> "Secours : micro caméra"
        SingleMic -> "Micro seul"
    }
}

private val Context.capsDataStore by preferencesDataStore("callrec.capabilities")

/**
 * Capability cache backed by DataStore. Reads return the deserialised value;
 * writes are atomic. We use a single JSON-encoded string preference rather
 * than splitting into many keys because it keeps the migration story simple
 * (one schema bump = one new field).
 */
class CapabilitiesStore(private val ctx: Context) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val store: DataStore<Preferences> get() = ctx.capsDataStore
    private val KEY = stringPreferencesKey("v1")

    val flow: Flow<Capabilities?> = store.data.map { prefs ->
        prefs[KEY]?.let { runCatching { json.decodeFromString<Capabilities>(it) }.getOrNull() }
            ?.takeIf { it.fingerprint == Build.FINGERPRINT }
    }

    suspend fun current(): Capabilities? = flow.first()

    suspend fun update(transform: (Capabilities) -> Capabilities) {
        val cur = current() ?: Capabilities(Build.FINGERPRINT, null)
        val next = transform(cur)
        store.edit { it[KEY] = json.encodeToString(Capabilities.serializer(), next) }
    }

    suspend fun clear() {
        store.edit { it.remove(KEY) }
    }
}

