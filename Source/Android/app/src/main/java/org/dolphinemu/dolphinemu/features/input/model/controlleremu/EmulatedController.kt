// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.input.model.controlleremu

import androidx.annotation.Keep

/**
 * Represents a C++ ControllerEmu::ControlGroupContainer.
 *
 * The lifetime of this class is managed by C++ code. Calling methods on it after it's destroyed
 * in C++ is undefined behavior!
 */
@Keep
open class ControlGroupContainer constructor(private val pointer: Long) {
  external fun getGroupCount(): Int

  external fun getGroup(index: Int): ControlGroup
}

/**
 * Represents a C++ ControllerEmu::EmulatedController.
 *
 * The lifetime of this class is managed by C++ code. Calling methods on it after it's destroyed
 * in C++ is undefined behavior!
 */
@Keep
class EmulatedController private constructor(private val pointer: Long) : ControlGroupContainer(pointer) {
    fun isSameAs(other: EmulatedController): Boolean = pointer == other.pointer

    external fun getDefaultDevice(): String

    external fun setDefaultDevice(device: String)

    external fun updateReferences()

    external fun updateSingleControlReference(controlReference: ControlReference)

    external fun loadDefaultSettings()

    external fun clearSettings()

    /** Goes back to the mapping saved on disk, or to the default one if there is none. */
    external fun loadSavedSettings()

    /** Increases every time the mappings of this kind of controller are reloaded from disk. */
    external fun getConfigLoadCount(): Int

    /** Whether the current game uses an input profile of its own for this controller. */
    external fun hasGameProfile(controllerIndex: Int): Boolean

    external fun loadProfile(path: String)

    external fun saveProfile(path: String)

    external fun getProfileKey(): String

    external fun getUserProfileDirectoryPath(): String

    external fun getSysProfileDirectoryPath(): String

    companion object {
        @JvmStatic
        external fun getGcPad(controllerIndex: Int): EmulatedController

        @JvmStatic
        external fun getGcKeyboard(controllerIndex: Int): EmulatedController

        @JvmStatic
        external fun getWiimote(controllerIndex: Int): EmulatedController

        /**
         * The position of the emulated pointer with relative input, as x and y from -1 to 1. Up is
         * positive.
         */
        @JvmStatic
        external fun getWiimotePointerPosition(controllerIndex: Int): DoubleArray

        @JvmStatic
        external fun getHotkeys(): EmulatedController

        @JvmStatic
        external fun getSupportedHotkeyIndices(): IntArray

        @JvmStatic
        external fun getWiimoteAttachment(
            controllerIndex: Int,
            attachmentIndex: Int
        ): ControlGroupContainer

        @JvmStatic
        external fun getSelectedWiimoteAttachment(controllerIndex: Int): Int

        @JvmStatic
        external fun getSidewaysWiimoteSetting(controllerIndex: Int): NumericSetting
    }
}
