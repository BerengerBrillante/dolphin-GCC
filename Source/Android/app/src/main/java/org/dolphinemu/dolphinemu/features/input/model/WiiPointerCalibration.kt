// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.input.model

import org.dolphinemu.dolphinemu.features.settings.model.IntSetting
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import java.io.File
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.tan

/**
 * How far the emulated Wii Remote has to turn for the pointer to reach the edges of the screen, and
 * where the center is. Every game converts what the camera of the Wii Remote sees in its own way, so
 * the right values depend on the game.
 *
 * @param totalYaw in degrees
 * @param totalPitch in degrees
 * @param verticalOffset in centimeters
 */
data class WiiPointerCalibration(
    val totalYaw: Double,
    val totalPitch: Double,
    val verticalOffset: Double
) {
    val settings: Map<String, Double>
        get() = mapOf(
            TOTAL_YAW_KEY to totalYaw,
            TOTAL_PITCH_KEY to totalPitch,
            VERTICAL_OFFSET_KEY to verticalOffset
        )

    /** Values with which the pointer can reach every target, whatever the game. */
    fun forCalibrating() = copy(totalYaw = 40.0, totalPitch = 40.0)

    /**
     * Calculates the values with which the pointer is exactly on the target, from the positions
     * which the pointer needed to be on two targets with the current values.
     *
     * @param center the position for the target in the center of the screen
     * @param corner the position for the target at ([TARGET_X], [TARGET_Y])
     * @return null if the positions make no sense.
     */
    fun corrected(center: DoubleArray, corner: DoubleArray): WiiPointerCalibration? {
        val yaw = totalYaw * (corner[0] - center[0]) / TARGET_X
        val pitch = totalPitch * (corner[1] - center[1]) / TARGET_Y

        // With the sensor bar on top of the screen, a larger offset moves the pointer down.
        val barOnTop = IntSetting.SYSCONF_SENSOR_BAR_POSITION.int != 0
        val centerAngle = Math.toRadians(totalPitch / 2) * center[1] * (if (barOnTop) -1 else 1)
        val offsetAngle = atan(verticalOffset / SENSOR_BAR_DISTANCE) + centerAngle
        if (offsetAngle <= -PI / 4 || offsetAngle >= PI / 4) {
            return null
        }
        val offset = SENSOR_BAR_DISTANCE * tan(offsetAngle)

        val validAngles = 5.0..60.0
        if (yaw !in validAngles || pitch !in validAngles || offset !in -100.0..100.0) {
            return null
        }
        return WiiPointerCalibration(round(yaw), round(pitch), round(offset))
    }

    private fun round(value: Double) = Math.round(value * 100) / 100.0

    companion object {
        const val TOTAL_YAW_KEY = "IR/Total Yaw"
        const val TOTAL_PITCH_KEY = "IR/Total Pitch"
        const val VERTICAL_OFFSET_KEY = "IR/Vertical Offset"

        /** The second target, relative to the center of the screen. Up is positive. */
        const val TARGET_X = -0.6
        const val TARGET_Y = 0.6

        // The distance in centimeters at which Dolphin places the emulated Wii Remote.
        private const val SENSOR_BAR_DISTANCE = 200.0

        // Right in some games, and a compromise for the others.
        private val DEFAULT = WiiPointerCalibration(20.5, 19.5, 15.0)

        // Measured values. The key is the start of the game ID, without the region.
        private val KNOWN_GAMES = mapOf(
            // Bomberman Land
            "RBB" to WiiPointerCalibration(18.85, 18.85, 14.8),
            // Angry Birds Trilogy
            "SAW" to DEFAULT,
            // Bust-A-Move
            "RBM" to DEFAULT,
            // Metroid Prime Trilogy
            "R3M" to WiiPointerCalibration(24.15, 28.7, 1.25),
            // Link's Crossbow Training
            "RZP" to WiiPointerCalibration(13.84, 7.67, 15.16)
        )

        // Games in which the trigger (B) shoots.
        private val SHOOTERS = setOf(
            "RBU", // Resident Evil: The Umbrella Chronicles
            "RCJ", // The Conduit
            "RCS", // Chicken Shoot
            "RD2", // Red Steel 2
            "RED", // Red Steel
            "RGD", // Target: Terror
            "RGS", // Ghost Squad
            "RHD", // The House of the Dead 2 & 3 Return
            "RHO", // The House of the Dead: Overkill
            "RM2", // Medal of Honor: Heroes 2
            "RQ5", // Mad Dog McCree: Gunslinger Pack
            "RQ7", // Martian Panic
            "RZJ", // Dead Space: Extraction
            "RZP", // Link's Crossbow Training
            "S2R", // Reload
            "SBD", // Resident Evil: The Darkside Chronicles
            "SBQ", // Big Buck Hunter Pro
            "SC2", // Conduit 2
            "SH4", // Heavy Fire: Afghanistan
            "SJB", // GoldenEye 007
            "SJU", // Dino Strike
            "SQD", // Gunblade NY & L.A. Machineguns
            "ST9", // Top Shot Arcade
            "STD"  // Reload
        )

        fun isShooter(gameId: String): Boolean = gameId.take(3) in SHOOTERS

        private val userFile: File
            get() = File(DirectoryInitialization.getUserDirectory(), "Config/GCC/Pointer.ini")

        private var userCalibrations: MutableMap<String, WiiPointerCalibration>? = null

        fun forGame(gameId: String?): WiiPointerCalibration {
            if (gameId == null) {
                return DEFAULT
            }
            return getUserCalibrations()[gameId] ?: KNOWN_GAMES[gameId.take(3)] ?: DEFAULT
        }

        /** Reads the values from a mapping saved by Dolphin, which leaves out its own defaults. */
        fun fromMapping(mapping: String): WiiPointerCalibration {
            fun value(key: String, default: Double) =
                mapping.lines().find { it.startsWith("$key = ") }
                    ?.substringAfter(" = ")?.toDoubleOrNull() ?: default

            return WiiPointerCalibration(
                value(TOTAL_YAW_KEY, 25.0),
                value(TOTAL_PITCH_KEY, 20.0),
                value(VERTICAL_OFFSET_KEY, 10.0)
            )
        }

        /** @param calibration null to go back to the default values. */
        fun setForGame(gameId: String, calibration: WiiPointerCalibration?) {
            val calibrations = getUserCalibrations()
            if (calibration != null) {
                calibrations[gameId] = calibration
            } else {
                calibrations.remove(gameId)
            }

            val lines = calibrations.map { (id, values) ->
                "$id = ${values.totalYaw} ${values.totalPitch} ${values.verticalOffset}\n"
            }
            userFile.parentFile?.mkdirs()
            userFile.writeText(lines.joinToString("", "[Pointer]\n"))
        }

        private fun getUserCalibrations(): MutableMap<String, WiiPointerCalibration> {
            userCalibrations?.let { return it }

            val calibrations = HashMap<String, WiiPointerCalibration>()
            if (userFile.exists()) {
                for (line in userFile.readLines()) {
                    val values = line.substringAfter('=', "").trim().split(' ')
                        .mapNotNull { it.toDoubleOrNull() }
                    if (values.size == 3) {
                        calibrations[line.substringBefore('=').trim()] =
                            WiiPointerCalibration(values[0], values[1], values[2])
                    }
                }
            }
            userCalibrations = calibrations
            return calibrations
        }
    }
}
