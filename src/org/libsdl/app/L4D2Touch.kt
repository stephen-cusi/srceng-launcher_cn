package org.libsdl.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import org.json.JSONObject
import kotlin.math.min

class L4D2Touch(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val controls = mutableListOf<Control>()
    private val pointers = mutableMapOf<Int, Control>()
    private val keys = mutableSetOf<Int>()
    private var mouseButtons = 0
    private var active = false
    private var lookId = -1
    private var lastX = 0f
    private var lastY = 0f

    private class Control(val spec: JSONObject, val icon: Bitmap) {
        val bounds = RectF()
        val action = spec.getString("action")
    }

    init {
        val json = context.assets.open("touch/l4d2.json").bufferedReader().use { it.readText() }
        val buttons = JSONObject(json).getJSONArray("buttons")
        for (i in 0 until buttons.length()) {
            val spec = buttons.getJSONObject(i)
            val icon = context.assets.open("touch/" + spec.getString("png")).use {
                requireNotNull(BitmapFactory.decodeStream(it))
            }
            controls.add(Control(spec, icon))
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        releaseAll()
        for (button in controls) {
            val radius = button.spec.getDouble("size").toFloat() * min(w, h) / 2
            val x = (button.spec.getDouble("x") * w).toFloat().coerceIn(radius, w - radius)
            val y = (button.spec.getDouble("y") * h).toFloat().coerceIn(radius, h - radius)
            button.bounds.set(x - radius, y - radius, x + radius, y + radius)
        }
    }

    override fun onDraw(canvas: Canvas) {
        for (button in controls) {
            if (!active && button.action != "toggle") continue
            paint.alpha = if (button in pointers.values) 230 else 148
            canvas.drawBitmap(button.icon, null, button.bounds, paint)
        }
    }

    private fun key(code: Int, down: Boolean) {
        if (down && keys.add(code)) SDLActivity.onNativeKeyDown(code)
        if (!down && keys.remove(code)) SDLActivity.onNativeKeyUp(code)
    }

    private fun move(button: Control, x: Float, y: Float) {
        val dx = x - button.bounds.centerX()
        val dy = y - button.bounds.centerY()
        val dead = button.bounds.width() * 0.11f
        key(KeyEvent.KEYCODE_W, dy < -dead)
        key(KeyEvent.KEYCODE_S, dy > dead)
        key(KeyEvent.KEYCODE_A, dx < -dead)
        key(KeyEvent.KEYCODE_D, dx > dead)
    }

    private fun send(button: Control, down: Boolean) {
        when (button.action) {
            "move" -> if (!down) move(button, button.bounds.centerX(), button.bounds.centerY())
            "primary", "secondary" -> {
                val flag = if (button.action == "primary") MotionEvent.BUTTON_PRIMARY else MotionEvent.BUTTON_SECONDARY
                val updated = if (down) mouseButtons or flag else mouseButtons and flag.inv()
                if (updated != mouseButtons) {
                    mouseButtons = updated
                    // SDL derives the button transition from the full Android button state.
                    SDLActivity.onNativeMouse(
                        mouseButtons,
                        if (down) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_UP,
                        0f, 0f, true
                    )
                }
            }
            else -> key(KeyEvent.keyCodeFromString("KEYCODE_" + button.action), down)
        }
    }

    private fun releaseAll() {
        pointers.values.forEach { send(it, false) }
        pointers.clear()
        lookId = -1
        invalidate()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) releaseAll()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val index = event.actionIndex
        val id = event.getPointerId(index)
        val x = event.getX(index)
        val y = event.getY(index)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val hit = controls.firstOrNull { it.bounds.contains(x, y) }
                if (hit?.action == "toggle") {
                    releaseAll()
                    active = !active
                } else if (!active) return false
                else if (hit != null) {
                    if (hit !in pointers.values) {
                        pointers[id] = hit
                        if (hit.action == "move") move(hit, x, y) else send(hit, true)
                    }
                } else if (lookId == -1) {
                    lookId = id
                    lastX = x
                    lastY = y
                }
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until event.pointerCount) {
                val finger = event.getPointerId(i)
                val button = pointers[finger]
                if (button?.action == "move") move(button, event.getX(i), event.getY(i))
                if (finger == lookId) {
                    SDLActivity.onNativeMouse(mouseButtons, MotionEvent.ACTION_MOVE,
                        event.getX(i) - lastX, event.getY(i) - lastY, true)
                    lastX = event.getX(i)
                    lastY = event.getY(i)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                pointers.remove(id)?.let { send(it, false) }
                if (lookId == id) lookId = -1
            }
            MotionEvent.ACTION_CANCEL -> releaseAll()
        }
        invalidate()
        return true
    }
}
