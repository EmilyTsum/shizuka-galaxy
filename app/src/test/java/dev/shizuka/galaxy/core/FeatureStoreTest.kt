// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

import dev.shizuka.galaxy.root.FeatureManager
import dev.shizuka.galaxy.root.RestartPlan
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class FeatureStoreTest {
    private val gsl = FeatureMount("/vendor/lib64/libar-gsl.so", "4d72", "/data/adb/shizuka_galaxy/payload/quality_lock/libar-gsl.so",
        "e8cf", "u:object_r:vendor_file:s0")

    @Test
    fun recordsRoundTrip() {
        val records = mapOf(FeatureId.QUALITY_LOCK to FeatureRecord(Phase.TRIAL, listOf(gsl), setOf("abcd"), 123L, "trial"))
        val back = JSONObject(FeatureStore.toJson(records).toString()).getJSONObject("features")
        assertEquals(records[FeatureId.QUALITY_LOCK], FeatureRecord.parse(back.getJSONObject("quality_lock")))
        assertEquals(FeatureRecord(), FeatureRecord.parse(JSONObject(FeatureRecord().toJson().toString())))
    }

    @Test
    fun legacyJsonDefaultsRecipeVersionToOne() {
        val legacy = JSONObject(
            """{"phase":"on","mounts":[],"confirmed":["abcd"],"trial_deadline_ms":0,"note":null,"note_ms":0}""",
        )
        val parsed = FeatureRecord.parse(legacy)
        assertEquals(Phase.ON, parsed.phase)
        assertEquals(1, parsed.recipeVersion)
    }

    @Test
    fun recipeVersionRoundTrip() {
        val records = mapOf(
            FeatureId.CONTROLLER_FW to FeatureRecord(Phase.ON, listOf(gsl), setOf("abcd"), recipeVersion = 2),
        )
        val back = JSONObject(FeatureStore.toJson(records).toString()).getJSONObject("features")
        val parsed = FeatureRecord.parse(back.getJSONObject("controller_fw"))
        assertEquals(2, parsed.recipeVersion)
        assertEquals(records[FeatureId.CONTROLLER_FW], parsed)
    }

    @Test
    fun reconfigureUnmountsNamespacesMatchingRestartPlan() {
        val initOnly = gsl
        val zygoteOnly = FeatureMount(
            "/apex/com.android.bt/app/Bluetooth/Bluetooth.apk", "aa", "/data/adb/shizuka_galaxy/payload/aptx/Bluetooth.apk",
            "bb", "u:object_r:system_file:s0", listOf(FeatureMount.ZYGOTE),
        )
        val bothNs = FeatureMount(
            "/vendor/lib64/dual.so", "cc", "/data/adb/shizuka_galaxy/payload/aptx/dual.so",
            "dd", "u:object_r:vendor_file:s0", listOf(FeatureMount.INIT, FeatureMount.ZYGOTE),
        )
        val all = listOf(initOnly, zygoteOnly, bothNs)

        // aptx full plan (HAL + Bluetooth): unmounts both init and zygote targets.
        assertEquals(
            all,
            FeatureManager.mountsToUnmountForReconfigure(all, RestartPlan(services = setOf("vendor.audio-hal"), bluetooth = true)),
        )

        // QLEA Bluetooth-only plan: unmounts only zygote namespace, leaving init mounts intact.
        assertEquals(
            listOf(zygoteOnly, bothNs.copy(namespaces = listOf(FeatureMount.ZYGOTE))),
            FeatureManager.mountsToUnmountForReconfigure(all, RestartPlan(bluetooth = true)),
        )

        // Controller-only plan: unmounts init targets only.
        assertEquals(
            listOf(initOnly, bothNs.copy(namespaces = listOf(FeatureMount.INIT))),
            FeatureManager.mountsToUnmountForReconfigure(all, RestartPlan(controller = true)),
        )
    }
}
