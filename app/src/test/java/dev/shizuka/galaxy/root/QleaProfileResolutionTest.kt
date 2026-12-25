// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import dev.shizuka.galaxy.core.DeviceProfile
import dev.shizuka.galaxy.patch.QleaProfile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QleaProfileResolutionTest {
    private val root = File(System.getenv("SHIZUKA_ROOT") ?: "..")
    private val fold8Qlea = File(root, "profiles/samsung-sm-f971b/qlea.json")
    private val s25Qlea = File(root, "profiles/samsung-sm-s931z-dzif/qlea.json")

    private fun detect(model: String): DeviceProfile {
        val props = mapOf(
            "ro.product.manufacturer" to "samsung",
            "ro.product.model" to model,
            "ro.hardware" to "qcom",
            "init.svc.vendor.audio-hal-aidl" to "running",
        )
        val profile = DeviceProfile.detect(root, property = { props[it].orEmpty() }, fileExists = { false })
        assertNotNull(profile)
        return profile!!
    }

    @Test
    fun resolvesS25FallbackInsteadOfAlphabeticallyFirstMatchingProfile() {
        val fold8 = QleaProfile.parse(fold8Qlea.readText())
        val s25 = QleaProfile.parse(s25Qlea.readText())
        assertEquals(s25.jni.stockSha256, fold8.jni.stockSha256)
        assertTrue(s25.qhsHciEnabled)
        assertFalse(fold8.qhsHciEnabled)

        val s25u = detect("SM-S938B")
        assertEquals("samsung-sm-s938b", s25u.id)
        assertEquals(
            s25Qlea.canonicalFile,
            QleaFeature.resolveQleaProfileFile(root, s25u, s25.jni.stockSha256).canonicalFile,
        )

        val generic = detect("SM-S928B")
        assertEquals(DeviceProfile.GENERIC_QCOM_ID, generic.id)
        assertEquals(
            s25Qlea.canonicalFile,
            QleaFeature.resolveQleaProfileFile(root, generic, s25.jni.stockSha256).canonicalFile,
        )

        val fold8Profile = detect("SM-F971B")
        assertEquals("samsung-sm-f971b", fold8Profile.id)
        assertEquals(
            fold8Qlea.canonicalFile,
            QleaFeature.resolveQleaProfileFile(root, fold8Profile, s25.jni.stockSha256).canonicalFile,
        )
    }
}
