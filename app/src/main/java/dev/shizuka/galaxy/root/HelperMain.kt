// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.root

import android.os.Looper
import dev.shizuka.galaxy.BuildConfig

/**
 * Resident root helper, started by the module's service.sh through app_process.
 *
 * Planned duties (docs/design-decisions.md #9, #16, #18, #20, #21):
 * - apply enabled features (on-device patching, mounts) and run the first-time trial
 * - watch A2DP connection / active device and write the per-earbud quality lock levels
 * - record level switches and quality lock results during playback
 */
object HelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val moduleDir = args.firstOrNull() ?: "/data/adb/modules/shizuka_galaxy"
        println("shizuka-helper ${BuildConfig.VERSION_NAME} started (module=$moduleDir)")
        Looper.prepareMainLooper()
        Looper.loop()
    }
}
