// SPDX-License-Identifier: GPL-3.0-or-later
package dev.shizuka.galaxy.core

object Paths {
    const val MODULE_DIR = "/data/adb/modules/shizuka_galaxy"

    /**
     * A module ZIP flashed in the root manager waits here until the next boot,
     * when it replaces [MODULE_DIR] whole, including files copied there since.
     */
    const val MODULE_UPDATE_DIR = "/data/adb/modules_update/shizuka_galaxy"
    const val OLD_MODULE_DIR = "/data/adb/modules/s25_aptx_adaptive"

    /** Root-only state: settings, trial records, helper log. */
    const val STATE_DIR = "/data/adb/shizuka_galaxy"
    const val HELPER_PID = "$STATE_DIR/helper.pid"

    /** Files the audio HAL reads (quality lock levels). */
    const val HAL_DIR = "/data/vendor/audio/shizuka_galaxy"
}
