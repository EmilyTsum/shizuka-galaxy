// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureManagerDispatchTest {
    @Test
    fun otherOpsIncludesAllNonFeatureHelperRequests() {
        val expected = setOf(
            "codec",
            "codec_auto",
            "qlea_config",
            "qlea_restart",
            "transport_policy",
            "hci_vendor",
            "notify",
            "lock",
        )
        assertEquals(expected, FeatureManager.OTHER_OPS)
    }

    @Test
    fun otherOpsDoesNotOverlapFeatureOps() {
        val featureOps = setOf("apply", "refresh", "enable", "disable", "confirm", "rollback")
        assertTrue(FeatureManager.OTHER_OPS.intersect(featureOps).isEmpty())
    }
}
