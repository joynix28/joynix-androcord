// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.recorder

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Validates the natural order of [Strategy] — the fallback ladder is encoded
 * in the enum declaration, so the test pins it. If a future change tries to
 * reorder (e.g. move `SingleMic` higher because of a Samsung workaround),
 * this test forces an explicit decision instead of a silent regression.
 */
class StrategyOrderTest {

    @Test fun `enum declaration order is the fallback ladder`() {
        assertThat(Strategy.values().toList()).containsExactly(
            Strategy.DualUplinkDownlink,
            Strategy.DualMicDownlink,
            Strategy.DualUnprocessedDownlink,
            Strategy.SingleVoiceCallStereo,
            Strategy.SingleVoiceCallMono,
            Strategy.DualUnprocessedRemoteSubmix,
            Strategy.DualMicRemoteSubmix,
            Strategy.SingleRemoteSubmixStereo,
            Strategy.SingleVoiceCommunication,
            Strategy.SingleUnprocessed,
            Strategy.SingleCamcorder,
            Strategy.SingleMic,
        ).inOrder()
    }

    @Test fun `half-silent duals are demoted below every other strategy`() {
        // Xiaomi case: DualMicDownlink drops the local voice (MIC dead
        // in-call), DualUnprocessedDownlink drops the remote one
        // (downlink dead). The pairing that captures both voices —
        // DualUnprocessedRemoteSubmix — must be tried before either.
        val ladder = demoteHalfSilent(
            Strategy.values().toList(),
            setOf(Strategy.DualMicDownlink, Strategy.DualUnprocessedDownlink),
        )
        assertThat(ladder.indexOf(Strategy.DualUnprocessedRemoteSubmix))
            .isLessThan(ladder.indexOf(Strategy.DualMicDownlink))
        assertThat(ladder.indexOf(Strategy.DualUnprocessedRemoteSubmix))
            .isLessThan(ladder.indexOf(Strategy.DualUnprocessedDownlink))
        // Demotion preserves relative order and drops nothing.
        assertThat(ladder).containsExactlyElementsIn(Strategy.values().toList())
        assertThat(ladder.takeLast(2)).containsExactly(
            Strategy.DualMicDownlink,
            Strategy.DualUnprocessedDownlink,
        ).inOrder()
    }

    @Test fun `demotion with no half-silent strategies is a no-op`() {
        val natural = Strategy.values().toList()
        assertThat(demoteHalfSilent(natural, emptySet())).containsExactlyElementsIn(natural).inOrder()
    }

    @Test fun `every strategy has exactly the right shape`() {
        Strategy.values().forEach { s ->
            if (s.isDual) {
                assertThat(s.uplinkSource).isNotNull()
                assertThat(s.downlinkSource).isNotNull()
                assertThat(s.singleSource).isNull()
                assertThat(s.stereo).isFalse()
            } else {
                assertThat(s.uplinkSource).isNull()
                assertThat(s.downlinkSource).isNull()
                assertThat(s.singleSource).isNotNull()
            }
        }
    }
}
