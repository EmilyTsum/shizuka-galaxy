// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import org.junit.Assert.assertEquals
import org.junit.Test

class RestartPlanTest {
    @Test
    fun featuresAppliedTogetherRestartEachThingOnce() {
        val qualityLock = RestartPlan(services = setOf("vendor.audio-hal-aidl"))
        val aptx = RestartPlan(services = setOf("vendor.audio-hal-aidl"), bluetooth = true)
        val controllerFw = RestartPlan(bluetooth = true, controller = true)
        assertEquals(
            RestartPlan(services = setOf("vendor.audio-hal-aidl"), bluetooth = true, controller = true),
            listOf(qualityLock, aptx, controllerFw).reduce { a, b -> a + b },
        )
        // A controller power cycle always goes through Bluetooth off and on.
        assertEquals(RestartPlan(bluetooth = true, controller = true), RestartPlan() + RestartPlan(controller = true))
        assertEquals(qualityLock, qualityLock + RestartPlan())
    }
}
