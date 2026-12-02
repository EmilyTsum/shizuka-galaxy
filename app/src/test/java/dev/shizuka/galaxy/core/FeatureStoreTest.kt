// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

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
    fun bootPlanListsOnlyConfirmedFeatures() {
        val on = FeatureRecord(Phase.ON, listOf(gsl), setOf("e8cf"))
        assertEquals(
            "quality_lock /vendor/lib64/libar-gsl.so 4d72 /data/adb/shizuka_galaxy/payload/quality_lock/libar-gsl.so e8cf u:object_r:vendor_file:s0\n",
            FeatureStore.bootPlan(mapOf(FeatureId.QUALITY_LOCK to on)),
        )
        assertEquals("", FeatureStore.bootPlan(mapOf(FeatureId.QUALITY_LOCK to on.copy(phase = Phase.TRIAL))))
        assertEquals("e8cf", on.digest)
    }
}
