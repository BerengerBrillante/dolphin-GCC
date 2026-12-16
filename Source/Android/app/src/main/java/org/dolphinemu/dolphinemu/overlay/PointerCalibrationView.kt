// SPDX-License-Identifier: GPL-2.0-or-later

package org.dolphinemu.dolphinemu.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.dolphinemu.dolphinemu.NativeLibrary
import org.dolphinemu.dolphinemu.R
import org.dolphinemu.dolphinemu.features.input.model.GccVirtualPads
import org.dolphinemu.dolphinemu.features.input.model.WiiPointerCalibration
import org.dolphinemu.dolphinemu.features.input.model.controlleremu.EmulatedController

/**
 * Shows two targets above the game, one after the other. The user moves the pointer of the game onto
 * each of them, which tells how the game converts the movements of the Wii Remote.
 *
 * Touches outside of the buttons go through, so that the pointer can also be moved by touch.
 */
@SuppressLint("ViewConstructor")
class PointerCalibrationView(context: Context, private val onFinished: () -> Unit) :
    FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val outlinePaint = createPaint(Color.BLACK, 6f)
    private val targetPaint = createPaint(Color.YELLOW, 3f)
    private val text: TextView
    private var center: DoubleArray? = null

    init {
        setWillNotDraw(false)

        text = TextView(context).apply {
            setText(R.string.gcc_pointer_calibration_center)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val buttons = LinearLayout(context).apply {
            gravity = Gravity.CENTER
            addView(createButton(R.string.cancel) { onFinished() })
            addView(createButton(R.string.gcc_pointer_calibration_default) {
                GccVirtualPads.resetPointerCalibration()
                onFinished()
            })
            addView(createButton(R.string.ok) { confirm() })
        }
        val padding = (8 * density).toInt()
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(200, 0, 0, 0))
            setPadding(padding, padding, padding, padding)
            isClickable = true
            addView(text)
            addView(buttons)
        }
        addView(
            panel,
            LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            )
        )
    }

    private fun createPaint(paintColor: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = paintColor
        style = Paint.Style.STROKE
        strokeWidth = width * density
    }

    private fun createButton(label: Int, onClick: () -> Unit) = Button(context).apply {
        setText(label)
        // The gamepad has to keep controlling the game.
        isFocusable = false
        setOnClickListener { onClick() }
    }

    private fun confirm() {
        val index = GccVirtualPads.getFirstWiiPad()
        if (index == null) {
            onFinished()
            return
        }

        val position = EmulatedController.getWiimotePointerPosition(index)
        val centerPosition = center
        if (centerPosition == null) {
            center = position
            text.setText(R.string.gcc_pointer_calibration_corner)
            invalidate()
            return
        }

        val success = GccVirtualPads.calibratePointer(centerPosition, position)
        Toast.makeText(
            context,
            if (success) {
                R.string.gcc_pointer_calibration_done
            } else {
                R.string.gcc_pointer_calibration_failed
            },
            Toast.LENGTH_LONG
        ).show()
        onFinished()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // The area of the screen used by the game, like in InputOverlayPointer.
        val gameAspectRatio = NativeLibrary.GetGameAspectRatio()
        var gameWidth = width.toFloat()
        var gameHeight = height.toFloat()
        if (gameAspectRatio <= gameWidth / gameHeight) {
            gameWidth = gameHeight * gameAspectRatio
        } else {
            gameHeight = gameWidth / gameAspectRatio
        }

        var x = width / 2f
        var y = height / 2f
        if (center != null) {
            x += gameWidth / 2 * WiiPointerCalibration.TARGET_X.toFloat()
            y -= gameHeight / 2 * WiiPointerCalibration.TARGET_Y.toFloat()
        }

        val radius = 20 * density
        for (paint in listOf(outlinePaint, targetPaint)) {
            canvas.drawCircle(x, y, radius, paint)
            canvas.drawLine(x - radius * 1.5f, y, x + radius * 1.5f, y, paint)
            canvas.drawLine(x, y - radius * 1.5f, x, y + radius * 1.5f, paint)
        }
    }
}
