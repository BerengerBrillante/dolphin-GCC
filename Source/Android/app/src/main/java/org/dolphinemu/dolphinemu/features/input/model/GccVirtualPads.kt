// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.features.input.model

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import androidx.annotation.StringRes
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.dolphinemu.dolphinemu.DolphinApplication
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.features.input.model.controlleremu.EmulatedController
import org.dolphinemu.dolphinemu.features.settings.model.BooleanSetting
import org.dolphinemu.dolphinemu.features.settings.model.IntSetting
import org.dolphinemu.dolphinemu.features.settings.model.NativeConfig
import org.dolphinemu.dolphinemu.utils.AfterDirectoryInitializationRunner
import org.dolphinemu.dolphinemu.utils.DirectoryInitialization
import java.io.File

/**
 * Automatically assigns the virtual gamepads of Gaming Control Center (GCC) to GameCube ports and
 * to emulated Wii Remotes.
 *
 * GCC merges physical controllers into virtual gamepads named "Virtual-P1" to "Virtual-P8", where
 * the number is the player number. While Virtual-Pn is connected, GameCube port n and Wii Remote n
 * use it with a default mapping. Once it has been gone for [RELEASE_DELAY_MS], they go back to the
 * mapping chosen by the user.
 *
 * While GCC is running, the GameCube ports whose virtual gamepad isn't connected yet are prepared:
 * if the user has no mapping for them, they get the default one, but they stay unplugged in the
 * game.
 *
 * Wii games expect various kinds of controllers, see [WiiType]. The choice is saved for each game.
 *
 * The user's own configuration is never modified: the mapping only exists in memory (see [save]),
 * and the port type is only overridden in the config layer which isn't saved to disk. A mapping
 * edited by the user while GCC holds the port is saved in a separate file.
 *
 * Everything in this class runs on the main thread.
 */
object GccVirtualPads {
    private const val PORT_COUNT = 4

    // GCC recreates its gamepads when its service restarts, which can take up to 20 seconds.
    private const val RELEASE_DELAY_MS = 30000L

    // Booting a game reloads the mappings from disk, without any notification.
    private const val CHECK_INTERVAL_MS = 1000L

    private const val TYPE_SHORTCUT_DELAY_MS = 1000L

    // Turning the screen, among others, makes Android report a change of every gamepad at once.
    private const val DEVICES_CHANGED_DELAY_MS = 300L

    private const val SI_DEVICE_NONE = 0
    private const val SI_DEVICE_GC_CONTROLLER = 6

    // The native code gives ID 1 to the gamepads of GCC, and ID 2 to the copies of them which the
    // firmware of certain handhelds exposes. Sometimes only the copy is visible.
    private val VIRTUAL_PAD_REGEX = Regex("Android/(\\d+)/Virtual-P([1-$PORT_COUNT])")
    private const val ORIGINAL_ID = 1
    private const val COPY_ID = 2

    private const val ALWAYS_CONNECTED_KEY = "Options/Always Connected"

    private const val WIIMOTE_SOURCE_NONE = 0
    private const val WIIMOTE_SOURCE_EMULATED = 1

    private const val WII_TYPE_PREFERENCE_PREFIX = "GccWiiType_"
    private const val DOUBLE_TAP_PREFERENCE_PREFIX = "GccDoubleTap_"

    /** The controllers which a virtual gamepad can act as in Wii games. */
    enum class WiiType(@StringRes val label: Int) {
        NUNCHUK(R.string.gcc_wii_type_nunchuk),
        REMOTE(R.string.gcc_wii_type_remote),
        SIDEWAYS(R.string.gcc_wii_type_sideways),
        CLASSIC(R.string.gcc_wii_type_classic)
    }

    private class Port(val index: Int, val isWii: Boolean) {
        var held = false

        // Whether the port is only held in advance, while its virtual gamepad isn't connected.
        var prepared = false

        // The load count for which it's known that the port can't be prepared.
        var unpreparableLoadCount: Int? = null

        var lostSince: Long? = null

        // The automatic mapping which was last applied, in the form in which Dolphin saves it.
        var automaticMapping: String? = null

        // What automaticMapping was made from.
        var automaticMappingSource: String? = null
        var portTypeOverridden = false

        // The kind of controller which the current mapping is for. Only used if isWii is true.
        var wiiType = WiiType.NUNCHUK
        var pointer = WiiPointerCalibration.forGame(null)

        // Reloading the mappings from disk replaces the one of the virtual gamepad. The default
        // device isn't enough to notice it, since loading an empty mapping doesn't change it.
        var loadCount = 0
        val hasVirtualPadMapping: Boolean
            get() = held && loadCount == controller.getConfigLoadCount() &&
                controller.getDefaultDevice().matches(VIRTUAL_PAD_REGEX)

        val controller: EmulatedController
            get() = if (isWii) {
                EmulatedController.getWiimote(index)
            } else {
                EmulatedController.getGcPad(index)
            }
        val portType: IntSetting
            get() = if (isWii) {
                IntSetting.getSettingForWiimoteSource(index)
            } else {
                IntSetting.getSettingForSIDevice(index)
            }
        val unpluggedType = if (isWii) WIIMOTE_SOURCE_NONE else SI_DEVICE_NONE
        val pluggedType = if (isWii) WIIMOTE_SOURCE_EMULATED else SI_DEVICE_GC_CONTROLLER

        // The mapping which the user made for the virtual gamepad, if any.
        val customMapping: File
            get() = File(
                DirectoryInitialization.getUserDirectory(),
                if (isWii) {
                    "Config/GCC/Virtual-P${index + 1} Wii ${wiiType.name}.ini"
                } else {
                    "Config/GCC/Virtual-P${index + 1}.ini"
                }
            )
    }

    private val handler = Handler(Looper.getMainLooper())
    private val gcPorts = List(PORT_COUNT) { Port(it, isWii = false) }
    private val wiiPorts = List(PORT_COUNT) { Port(it, isWii = true) }
    private val ports = gcPorts + wiiPorts
    private var emulationVisible = false

    private var onWiiGameRunning: ((gameId: String) -> Unit)? = null
    private val syncRunnable = Runnable { sync() }
    private val devicesChangedRunnable = Runnable { sync(devicesChanged = true) }
    private val checkRunnable = object : Runnable {
        override fun run() {
            sync()
            val gameId = wiiGameId
            if (gameId != null && hasWiiPads()) {
                onWiiGameRunning?.invoke(gameId)
            }
            if (emulationVisible) {
                handler.postDelayed(this, CHECK_INTERVAL_MS)
            }
        }
    }

    /** Must be called once, when the app starts. */
    fun start() {
        AfterDirectoryInitializationRunner().runWithoutLifecycle {
            ControllerInterface.devicesChanged.observeForever {
                handler.removeCallbacks(devicesChangedRunnable)
                handler.postDelayed(devicesChangedRunnable, DEVICES_CHANGED_DELAY_MS)
            }
        }
    }

    /** @param onWiiGame called regularly while a Wii game is played with a virtual gamepad. */
    fun setEmulationVisible(visible: Boolean, onWiiGame: ((gameId: String) -> Unit)? = null) {
        emulationVisible = visible
        onWiiGameRunning = onWiiGame
        handler.removeCallbacks(checkRunnable)
        if (visible) {
            handler.post(checkRunnable)
        }
    }

    /** Makes every port match the gamepads which are currently connected. */
    fun sync(devicesChanged: Boolean = false) {
        if (!DirectoryInitialization.areDolphinDirectoriesReady()) {
            return
        }

        if (!BooleanSetting.MAIN_GCC_VIRTUAL_PADS.boolean) {
            ports.filter { it.held }.forEach { release(it) }
            return
        }

        val devices = findVirtualPads()
        // All virtual gamepads normally have the same controls.
        val model = devices.values.firstOrNull()
        for (port in ports) {
            val device = devices[port.index]
            if (device != null) {
                port.lostSince = null
                hold(port, device, devicesChanged)
                continue
            }

            if (port.held && (!port.prepared || model == null)) {
                releaseAfterDelay(port)
            }
            if (model != null && !port.isWii && (!port.held || port.prepared)) {
                port.lostSince = null
                prepare(port, model, devicesChanged)
            }
        }
        if (model != null) {
            assignFastForward()
        }
    }

    /**
     * Saves all mappings, except that for the ports held by GCC, the mapping of the user is left
     * as it is on disk.
     */
    fun save() {
        for (port in ports) {
            if (port.hasVirtualPadMapping) {
                saveCustomMapping(port)
            } else if (port.prepared && port.loadCount == port.controller.getConfigLoadCount()) {
                // The user has chosen another device.
                forget(port)
            }
        }
        MappingCommon.save(
            BooleanArray(PORT_COUNT) { gcPorts[it].held },
            BooleanArray(PORT_COUNT) { wiiPorts[it].held }
        )
    }

    /** Whether at least one Wii Remote is played with a virtual gamepad. */
    fun hasWiiPads(): Boolean = wiiPorts.any { it.held }

    /**
     * The kind of controller used in the current game: the one chosen by the user, or else the one
     * which suits the game.
     */
    fun getWiiType(): WiiType {
        val gameId = wiiGameId ?: return WiiType.NUNCHUK
        val name = preferences.getString(WII_TYPE_PREFERENCE_PREFIX + gameId, null)
        return WiiType.entries.find { it.name == name } ?: WiiGameControllers.forGame(gameId)
    }

    /** Changes the kind of controller, and remembers it for the current game. */
    fun setWiiType(type: WiiType) {
        val gameId = wiiGameId ?: return
        preferences.edit { putString(WII_TYPE_PREFERENCE_PREFIX + gameId, type.name) }
        sync()
    }

    /**
     * Holding Select and the right stick together switches to the next kind of Wii controller. They
     * have to be held for a moment, since both buttons are also used by games.
     *
     * @param onTypeChanged called later on the main thread, if the kind of controller has changed.
     */
    fun handleKeyEvent(event: KeyEvent, onTypeChanged: () -> Unit) {
        if (event.keyCode != KeyEvent.KEYCODE_BUTTON_SELECT &&
            event.keyCode != KeyEvent.KEYCODE_BUTTON_THUMBR
        ) {
            return
        }

        val isVirtualPad = event.device?.name?.startsWith("Virtual-P") == true
        if (event.action != KeyEvent.ACTION_DOWN || !isVirtualPad) {
            cancelTypeShortcut()
            return
        }
        if (event.repeatCount != 0) {
            return
        }

        if (event.deviceId != shortcutDevice) {
            cancelTypeShortcut()
            shortcutDevice = event.deviceId
        }
        shortcutKeys.add(event.keyCode)
        if (shortcutKeys.size == 2 && hasWiiPads() && wiiGameId != null) {
            val runnable = Runnable {
                cancelTypeShortcut()
                setWiiType(WiiType.entries[(getWiiType().ordinal + 1) % WiiType.entries.size])
                onTypeChanged()
            }
            typeShortcutRunnable = runnable
            handler.postDelayed(runnable, TYPE_SHORTCUT_DELAY_MS)
        }
    }

    /** Must also be called when key events may be missed, for instance when a dialog is shown. */
    fun cancelTypeShortcut() {
        typeShortcutRunnable?.let { handler.removeCallbacks(it) }
        typeShortcutRunnable = null
        shortcutKeys.clear()
    }

    private val shortcutKeys = HashSet<Int>()
    private var shortcutDevice = 0
    private var typeShortcutRunnable: Runnable? = null

    /** The first Wii Remote which is played with a virtual gamepad, or null if there is none. */
    fun getFirstWiiPad(): Int? = wiiPorts.find { it.held }?.index

    /** Whether the pointer can be calibrated in the current game. */
    fun canCalibratePointer(): Boolean =
        hasWiiPads() && wiiGameId != null && getWiiType() != WiiType.CLASSIC

    // Not empty while the pointer is being calibrated.
    private val mappingsBeforeCalibration = HashMap<Port, String>()

    /**
     * Makes the pointer able to go much further, since otherwise the targets can be out of reach in
     * certain games. [stopPointerCalibration] must be called afterwards.
     */
    fun startPointerCalibration() {
        stopPointerCalibration()
        for (port in wiiPorts.filter { it.hasVirtualPadMapping }) {
            val mapping = readMapping(port)
            mappingsBeforeCalibration[port] = mapping
            val calibration = WiiPointerCalibration.fromMapping(mapping).forCalibrating()
            loadMapping(port, replacePointerCalibration(mapping, calibration))
        }
    }

    fun stopPointerCalibration() {
        for ((port, mapping) in mappingsBeforeCalibration) {
            if (port.hasVirtualPadMapping) {
                loadMapping(port, mapping)
            }
        }
        mappingsBeforeCalibration.clear()
    }

    private fun replacePointerCalibration(
        mapping: String,
        calibration: WiiPointerCalibration
    ): String {
        val lines = mapping.trimEnd().lines().filterNot {
            it.substringBefore(" = ") in calibration.settings
        }
        return (lines + calibration.settings.map { (key, value) -> "$key = $value" })
            .joinToString("\n")
    }

    /**
     * The button which is pressed by tapping the screen twice in the current game, or null if it's
     * the one chosen in the settings. Shooters are played with the trigger of the Wii Remote.
     */
    fun getDoubleTapButton(): Int? {
        if (!BooleanSetting.MAIN_GCC_VIRTUAL_PADS.boolean) {
            return null
        }
        val gameId = wiiGameId ?: return null
        val preference = DOUBLE_TAP_PREFERENCE_PREFIX + gameId
        return when {
            preferences.contains(preference) -> preferences.getInt(preference, 0)
            WiiPointerCalibration.isShooter(gameId) -> NativeLibrary.ButtonType.WIIMOTE_BUTTON_B
            else -> null
        }
    }

    /**
     * Remembers the button for the current game.
     *
     * @return false if no virtual gamepad is used, in which case nothing was done.
     */
    fun setDoubleTapButton(button: Int): Boolean {
        val gameId = wiiGameId ?: return false
        if (!BooleanSetting.MAIN_GCC_VIRTUAL_PADS.boolean || !hasWiiPads()) {
            return false
        }
        preferences.edit { putInt(DOUBLE_TAP_PREFERENCE_PREFIX + gameId, button) }
        return true
    }

    /**
     * Changes the calibration of the pointer, and remembers it for the current game.
     *
     * @param center see [WiiPointerCalibration.corrected]
     * @param corner see [WiiPointerCalibration.corrected]
     * @return false if the positions make no sense, in which case nothing was changed.
     */
    fun calibratePointer(center: DoubleArray, corner: DoubleArray): Boolean {
        val gameId = wiiGameId ?: return false
        val port = wiiPorts.find { it.held } ?: return false
        val current = WiiPointerCalibration.fromMapping(readMapping(port))
        val calibration = current.corrected(center, corner) ?: return false
        stopPointerCalibration()
        discardCustomPointer()
        WiiPointerCalibration.setForGame(gameId, calibration)
        sync()
        return true
    }

    /** Goes back to the default calibration for the current game. */
    fun resetPointerCalibration() {
        val gameId = wiiGameId ?: return
        stopPointerCalibration()
        discardCustomPointer()
        WiiPointerCalibration.setForGame(gameId, null)
        sync()
    }

    // Values which the user has entered in the mapping would take precedence over the calibration.
    private fun discardCustomPointer() {
        for (port in wiiPorts.filter { it.hasVirtualPadMapping }) {
            loadMapping(port, replacePointerCalibration(readMapping(port), port.pointer))
        }
    }

    private val preferences
        get() = PreferenceManager.getDefaultSharedPreferences(DolphinApplication.getAppContext())

    private val wiiGameId: String?
        get() = if (NativeLibrary.IsGameMetadataValid() && NativeLibrary.IsEmulatingWii()) {
            NativeLibrary.GetCurrentGameID()
        } else {
            null
        }

    /**
     * Loads the default mapping of the virtual gamepad if GCC holds the port of this controller.
     *
     * @return false if GCC doesn't hold the port, in which case nothing was done.
     */
    fun loadDefaultSettings(controller: EmulatedController): Boolean {
        val port = ports.find { it.held && it.controller.isSameAs(controller) } ?: return false
        val devices = findVirtualPads()
        val device = devices[port.index] ?: getOriginalDevice(port.index)
        applyAutomaticMapping(port, device, devices[port.index] ?: devices.values.firstOrNull())
        return true
    }

    private fun findVirtualPads(): Map<Int, String> {
        return ControllerInterface.getAllDeviceStrings()
            .mapNotNull { VIRTUAL_PAD_REGEX.matchEntire(it) }
            .sortedByDescending { it.groupValues[1].toInt() == ORIGINAL_ID }
            .distinctBy { it.groupValues[2] }
            .associate { it.groupValues[2].toInt() - 1 to it.value }
    }

    private fun getOriginalDevice(index: Int) = getDevice(ORIGINAL_ID, index)

    private fun getDevice(id: Int, index: Int) = "Android/$id/Virtual-P${index + 1}"

    private fun hold(port: Port, device: String, devicesChanged: Boolean) {
        val wiiType = getWiiType()
        val pointer = WiiPointerCalibration.forGame(wiiGameId)
        val wiiSettingsChanged =
            port.isWii && (port.wiiType != wiiType || port.pointer != pointer)
        if (port.prepared || !port.hasVirtualPadMapping ||
            port.controller.getDefaultDevice() != device ||
            wiiSettingsChanged
        ) {
            // A profile chosen for the current game takes precedence over GCC.
            if (port.controller.hasGameProfile(port.index)) {
                forget(port)
                return
            }

            if (port.hasVirtualPadMapping && (port.prepared || wiiSettingsChanged)) {
                saveCustomMapping(port)
            }
            port.prepared = false
            port.wiiType = wiiType
            port.pointer = pointer
            applyMapping(port, device, device)
        } else if (devicesChanged &&
            createMapping(port, device, device) != port.automaticMappingSource &&
            readMapping(port) == port.automaticMapping
        ) {
            // The gamepad has been replaced by one of another kind, with other controls.
            applyAutomaticMapping(port, device, device)
        }

        // If the user has chosen something else than "None", it's on purpose.
        if (port.portType.int == port.unpluggedType && !isPortTypeSetByGame(port)) {
            port.portType.setInt(NativeConfig.LAYER_CURRENT, port.pluggedType)
            port.portTypeOverridden = true
        }
    }

    private fun prepare(port: Port, model: String, devicesChanged: Boolean) {
        val loadCount = port.controller.getConfigLoadCount()
        if (port.prepared) {
            if (port.hasVirtualPadMapping) {
                return
            }
            val reloaded = port.loadCount != loadCount
            forget(port)
            if (!reloaded) {
                // The user has chosen another device.
                port.unpreparableLoadCount = loadCount
                return
            }
        }

        if (port.unpreparableLoadCount == loadCount && !devicesChanged) {
            return
        }
        if (!isEmpty(readMapping(port)) || port.controller.hasGameProfile(port.index)) {
            port.unpreparableLoadCount = loadCount
            return
        }

        port.unpreparableLoadCount = null
        port.prepared = true
        applyMapping(port, getOriginalDevice(port.index), model)
    }

    private fun isEmpty(mapping: String): Boolean {
        return mapping.lines().all {
            it.isBlank() || it.startsWith("[") || it.startsWith("Device =")
        }
    }

    /**
     * Makes pressing the left stick toggle fast forward, since neither GameCube nor Wii controllers
     * have this button. This is only done once, so that the user can change or remove the hotkey.
     */
    private fun assignFastForward() {
        val assigned = BooleanSetting.MAIN_GCC_FAST_FORWARD_ASSIGNED
        if (!assigned.boolean) {
            val expression = gcPorts.flatMap { port ->
                listOf(ORIGINAL_ID, COPY_ID).map { id -> "`${getDevice(id, port.index)}:Button L3`" }
            }.joinToString(" | ")
            Hotkeys.setDefaultFastForwardControl(expression)
            assigned.setBoolean(NativeConfig.LAYER_BASE, true)
            NativeConfig.save(NativeConfig.LAYER_BASE)
        }
    }

    private fun isPortTypeSetByGame(port: Port): Boolean {
        return port.portType.isOverridden && !port.portTypeOverridden
    }

    private fun releaseAfterDelay(port: Port) {
        val now = SystemClock.elapsedRealtime()
        val lostSince = port.lostSince ?: now.also { port.lostSince = it }
        val remaining = RELEASE_DELAY_MS - (now - lostSince)
        if (remaining <= 0) {
            release(port)
        } else {
            handler.removeCallbacks(syncRunnable)
            handler.postDelayed(syncRunnable, remaining)
        }
    }

    private fun release(port: Port) {
        // If the mappings have been reloaded from disk in the meantime, there is nothing to undo.
        if (port.hasVirtualPadMapping) {
            port.controller.loadSavedSettings()
        }
        forget(port)
    }

    private fun forget(port: Port) {
        port.held = false
        port.prepared = false
        port.lostSince = null
        port.automaticMapping = null
        if (port.portTypeOverridden) {
            port.portType.delete(NativeConfig.LAYER_CURRENT)
            port.portTypeOverridden = false
        }
    }

    private fun readMapping(port: Port): String {
        val file = File(NativeLibrary.GetCacheDirectory(), "gcc_mapping.ini")
        // Dolphin adds to the file if it exists
        file.delete()
        port.controller.saveProfile(file.path)
        return if (file.exists()) file.readText() else ""
    }

    private fun loadMapping(port: Port, mapping: String) {
        val file = File(NativeLibrary.GetCacheDirectory(), "gcc_mapping.ini")
        // Keeps the controller plugged in while GCC is restarting, but a controller which is only
        // prepared has to stay unplugged.
        val lines = mapping.trimEnd().lines().filterNot { it.startsWith(ALWAYS_CONNECTED_KEY) }
        val option = if (port.prepared || port.isWii) {
            emptyList()
        } else {
            listOf("$ALWAYS_CONNECTED_KEY = True")
        }
        file.writeText((lines + option).joinToString("\n", postfix = "\n"))
        port.controller.loadProfile(file.path)
    }

    /** Uses the mapping which the user made for the virtual gamepad, or else the default one. */
    private fun applyMapping(port: Port, device: String, model: String) {
        port.held = true
        port.loadCount = port.controller.getConfigLoadCount()
        applyAutomaticMapping(port, device, model)
        if (port.customMapping.exists()) {
            loadMapping(port, addPointerCalibration(port, port.customMapping.readText()))
            port.controller.setDefaultDevice(device)
            port.controller.updateReferences()
        }
    }

    /** @param model The connected gamepad whose controls are used, which can be another one. */
    private fun applyAutomaticMapping(port: Port, device: String, model: String?) {
        val mapping = createMapping(port, device, model)
        port.automaticMappingSource = mapping
        loadMapping(port, mapping)
        port.automaticMapping = readMapping(port)
    }

    private fun saveCustomMapping(port: Port) {
        if (mappingsBeforeCalibration.isNotEmpty()) {
            return
        }
        val mapping = readMapping(port)
        if (mapping != port.automaticMapping) {
            port.customMapping.parentFile?.mkdirs()
            port.customMapping.writeText(removePointerCalibration(port, mapping))
        } else {
            port.customMapping.delete()
        }
    }

    // The calibration of the pointer depends on the game, unlike the mapping made by the user. It's
    // only part of the latter if the user has changed it there.
    private fun removePointerCalibration(port: Port, mapping: String): String {
        val settings = port.pointer.settings
        return mapping.lines().filterNot {
            val value = settings[it.substringBefore(" = ")]
            value != null && it.substringAfter(" = ").toDoubleOrNull() == value
        }.joinToString("\n")
    }

    private fun addPointerCalibration(port: Port, mapping: String): String {
        if (!port.isWii) {
            return mapping
        }
        val lines = mapping.trimEnd().lines()
        val missing = port.pointer.settings.filter { (key, _) ->
            lines.none { it.startsWith("$key = ") }
        }
        return (lines + missing.map { (key, value) -> "$key = $value" }).joinToString("\n")
    }

    private fun createMapping(port: Port, device: String, model: String?): String {
        val coreDevice = model?.let { ControllerInterface.getDevice(it) }
        val inputs = coreDevice?.getInputs()?.map { it.getName() }?.toSet() ?: emptySet()
        val outputs = coreDevice?.getOutputs()?.map { it.getName() }?.toSet() ?: emptySet()

        // Any of the given controls which exist. All of them have the same effect.
        fun anyOf(available: Set<String>, vararg names: String) =
            names.filter { it in available }.joinToString(" | ") { "`$it`" }

        fun input(vararg names: String) = anyOf(inputs, *names)

        // The right stick normally is Z/RZ, but without dedicated trigger axes, Z/RZ are triggers.
        val hasTriggerAxes = "Axis 17+" in inputs || "Axis 23+" in inputs
        val stickIsZ = hasTriggerAxes && "Axis 11-" in inputs && "Axis 14-" in inputs
        val cStickX = if (stickIsZ) 11 else 12
        val cStickY = if (stickIsZ) 14 else 13

        val triggerL = arrayOf("Axis 17+", "Axis 23+", "Button L2")
        val triggerR = arrayOf("Axis 18+", "Axis 22+", "Button R2")

        fun leftStick(group: String) = listOf(
            "$group/Up" to input("Axis 1-"),
            "$group/Down" to input("Axis 1+"),
            "$group/Left" to input("Axis 0-"),
            "$group/Right" to input("Axis 0+")
        )

        fun rightStick(group: String) = listOf(
            "$group/Up" to input("Axis $cStickY-"),
            "$group/Down" to input("Axis $cStickY+"),
            "$group/Left" to input("Axis $cStickX-"),
            "$group/Right" to input("Axis $cStickX+")
        )

        fun dPad(group: String, withLeftStick: Boolean = false): List<Pair<String, String>> {
            fun direction(stick: String, vararg names: String) =
                if (withLeftStick) input(*names, stick) else input(*names)
            return listOf(
                "$group/Up" to direction("Axis 1-", "Axis 16-", "Up"),
                "$group/Down" to direction("Axis 1+", "Axis 16+", "Down"),
                "$group/Left" to direction("Axis 0-", "Axis 15-", "Left"),
                "$group/Right" to direction("Axis 0+", "Axis 15+", "Right")
            )
        }

        val gameCube = {
            listOf(
                "Buttons/A" to input("Button A"),
                "Buttons/B" to input("Button B"),
                "Buttons/X" to input("Button X"),
                "Buttons/Y" to input("Button Y"),
                "Buttons/Z" to input("Button R1"),
                "Buttons/Start" to input("Start"),
                "Main Stick/Calibration" to "100.00",
                "C-Stick/Modifier" to input("Button R3"),
                "C-Stick/Calibration" to "100.00",
                "Triggers/L" to input(*triggerL),
                "Triggers/R" to input(*triggerR),
                "Triggers/L-Analog" to input(*triggerL),
                "Triggers/R-Analog" to input(*triggerR)
            ) + leftStick("Main Stick") + rightStick("C-Stick") + dPad("D-Pad")
        }

        // Dolphin's names assume that Z points up when the device lies flat, which is right for a
        // handheld. Gamepads follow the convention of Sony instead: Y points up, Z to the player.
        val motion = {
            listOf(
                "IMUAccelerometer/Up" to input("Accel Forward"),
                "IMUAccelerometer/Down" to input("Accel Backward"),
                "IMUAccelerometer/Left" to input("Accel Left"),
                "IMUAccelerometer/Right" to input("Accel Right"),
                "IMUAccelerometer/Forward" to input("Accel Down"),
                "IMUAccelerometer/Backward" to input("Accel Up"),
                "IMUGyroscope/Pitch Up" to input("Gyro Pitch Up"),
                "IMUGyroscope/Pitch Down" to input("Gyro Pitch Down"),
                "IMUGyroscope/Roll Left" to input("Gyro Yaw Left"),
                "IMUGyroscope/Roll Right" to input("Gyro Yaw Right"),
                "IMUGyroscope/Yaw Left" to input("Gyro Roll Right"),
                "IMUGyroscope/Yaw Right" to input("Gyro Roll Left"),
                "IMUIR/Enabled" to "False"
            )
        }

        // The Nunchuk and the Wii Remote are the same gamepad, so they always move together.
        val nunchukMotion = {
            listOf(
                "Nunchuk/IMUAccelerometer/Up" to input("Accel Forward"),
                "Nunchuk/IMUAccelerometer/Down" to input("Accel Backward"),
                "Nunchuk/IMUAccelerometer/Left" to input("Accel Left"),
                "Nunchuk/IMUAccelerometer/Right" to input("Accel Right"),
                "Nunchuk/IMUAccelerometer/Forward" to input("Accel Down"),
                "Nunchuk/IMUAccelerometer/Backward" to input("Accel Up")
            )
        }

        // The pointer is moved by the right stick or by touching the screen, not by the motion sensors.
        val wiiPointerAndShake = {
            listOf(
                "IR/Independent of Motion" to "True",
                "IR/Relative Input" to "True",
                // Sticks rarely rest exactly in the center, which would make the pointer drift.
                "IR/Dead Zone" to "10",
                "IR/Recenter" to input("Button R3"),
                "Shake/X" to input("Button R1"),
                "Shake/Y" to input("Button R1"),
                "Shake/Z" to input("Button R1")
            ) + rightStick("IR") + port.pointer.settings.map { (key, value) -> key to "$value" }
        }

        val wiiButtons = {
            listOf(
                "Buttons/-" to input("Select"),
                "Buttons/+" to input("Start"),
                "Buttons/Home" to input("Mode")
            )
        }

        val controls = if (!port.isWii) gameCube() else motion() + when (port.wiiType) {
            WiiType.NUNCHUK -> wiiPointerAndShake() + wiiButtons() + listOf(
                "Buttons/A" to input("Button A"),
                "Buttons/B" to input("Button B", *triggerR),
                "Buttons/1" to input("Button X"),
                "Buttons/2" to input("Button Y"),
                "Extension" to "Nunchuk",
                "Nunchuk/Buttons/C" to input("Button L1"),
                "Nunchuk/Buttons/Z" to input(*triggerL),
                "Nunchuk/Stick/Calibration" to "100.00"
            ) + nunchukMotion() + leftStick("Nunchuk/Stick") + dPad("D-Pad")

            WiiType.REMOTE -> wiiPointerAndShake() + wiiButtons() + listOf(
                "Buttons/A" to input("Button A"),
                "Buttons/B" to input("Button B", *triggerR),
                "Buttons/1" to input("Button X"),
                "Buttons/2" to input("Button Y"),
                "Extension" to "None"
            ) + dPad("D-Pad", withLeftStick = true)

            WiiType.SIDEWAYS -> wiiPointerAndShake() + wiiButtons() + listOf(
                "Buttons/A" to input("Button Y"),
                "Buttons/B" to input("Button B", *triggerR),
                "Buttons/1" to input("Button X"),
                "Buttons/2" to input("Button A"),
                "Extension" to "None",
                "Options/Sideways Wiimote" to "True"
            ) + dPad("D-Pad", withLeftStick = true)

            WiiType.CLASSIC -> listOf(
                "Extension" to "Classic",
                "Classic/Buttons/A" to input("Button A"),
                "Classic/Buttons/B" to input("Button B"),
                "Classic/Buttons/X" to input("Button X"),
                "Classic/Buttons/Y" to input("Button Y"),
                "Classic/Buttons/ZL" to input("Button L1"),
                "Classic/Buttons/ZR" to input("Button R1"),
                "Classic/Buttons/-" to input("Select"),
                "Classic/Buttons/+" to input("Start"),
                "Classic/Buttons/Home" to input("Mode"),
                "Classic/Triggers/L" to input(*triggerL),
                "Classic/Triggers/R" to input(*triggerR),
                "Classic/Triggers/L-Analog" to input(*triggerL),
                "Classic/Triggers/R-Analog" to input(*triggerR),
                "Classic/Left Stick/Calibration" to "100.00",
                "Classic/Right Stick/Calibration" to "100.00"
            ) + leftStick("Classic/Left Stick") + rightStick("Classic/Right Stick") +
                dPad("Classic/D-Pad")
        }

        val rumble = "Rumble/Motor" to anyOf(outputs, "Motor 0", "Motor 1")
        return (listOf("Device" to device) + controls + rumble)
            .joinToString("\n", "[Profile]\n", "\n") { (key, value) -> "$key = $value" }
    }
}
