package app.hermes.hands.engine

import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import java.lang.reflect.Method
import kotlin.math.max

/**
 * Low-latency (<2ms) multi-display input injector for Shizuku UID 2000.
 * Avoids forking /system/bin/input (~250ms JVM startup) during live video control,
 * while supporting stateful touch down/move/up/cancel trajectories.
 */
internal class DirectInputInjector(
    private val motionSink: (displayId: Int, action: Int, downTime: Long, eventTime: Long, x: Float, y: Float) -> Boolean = Companion::injectMotion,
    private val keySink: (displayId: Int, action: Int, eventTime: Long, keyCode: Int) -> Boolean = Companion::injectKey,
    private val clock: () -> Long = SystemClock::uptimeMillis,
    private val sleeper: (Long) -> Unit = { ms -> if (ms > 0) Thread.sleep(ms) },
) {
    private data class HeldPointer(val downTime: Long, var lastX: Float, var lastY: Float)
    private val lock = Any()
    private val heldByDisplay = mutableMapOf<Int, HeldPointer>()

    fun tap(displayId: Int, x: Float, y: Float): Boolean {
        if (!touch(displayId, "down", x, y)) return false
        sleeper(12L)
        return touch(displayId, "up", x, y)
    }

    fun touch(displayId: Int, phase: String, x: Float, y: Float): Boolean = synchronized(lock) {
        if (phase != "cancel" && (!x.isFinite() || !y.isFinite())) return false
        val now = clock()
        when (phase) {
            "down" -> {
                heldByDisplay.remove(displayId)?.let { prev ->
                    motionSink(displayId, ACTION_CANCEL, prev.downTime, now, prev.lastX, prev.lastY)
                }
                val ok = motionSink(displayId, ACTION_DOWN, now, now, x, y)
                if (ok) heldByDisplay[displayId] = HeldPointer(now, x, y)
                ok
            }
            "move" -> {
                val held = heldByDisplay[displayId] ?: return false
                val ok = motionSink(displayId, ACTION_MOVE, held.downTime, now, x, y)
                if (ok) {
                    held.lastX = x
                    held.lastY = y
                }
                ok
            }
            "up" -> {
                val held = heldByDisplay.remove(displayId) ?: return false
                motionSink(displayId, ACTION_UP, held.downTime, now, x, y)
            }
            "cancel" -> {
                val held = heldByDisplay.remove(displayId) ?: return true
                motionSink(displayId, ACTION_CANCEL, held.downTime, now, held.lastX, held.lastY)
            }
            else -> false
        }
    }

    fun swipe(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean {
        val steps = max(2, durationMs / 16).coerceAtMost(120)
        val stepDelay = max(1L, durationMs.toLong() / steps)
        if (!touch(displayId, "down", x1, y1)) return false
        for (i in 1 until steps) {
            sleeper(stepDelay)
            val t = i.toFloat() / steps.toFloat()
            val cx = x1 + (x2 - x1) * t
            val cy = y1 + (y2 - y1) * t
            if (!touch(displayId, "move", cx, cy)) {
                touch(displayId, "cancel", cx, cy)
                return false
            }
        }
        sleeper(stepDelay)
        return touch(displayId, "up", x2, y2)
    }

    fun key(displayId: Int, keyCode: Int): Boolean {
        val now = clock()
        if (!keySink(displayId, KeyEvent.ACTION_DOWN, now, keyCode)) return false
        return keySink(displayId, KeyEvent.ACTION_UP, clock(), keyCode)
    }

    fun releaseAll(displayId: Int? = null) = synchronized(lock) {
        val now = clock()
        val targets = if (displayId != null) {
            listOfNotNull(heldByDisplay.remove(displayId)?.let { displayId to it })
        } else {
            heldByDisplay.entries.map { it.key to it.value }.also { heldByDisplay.clear() }
        }
        for ((id, held) in targets) {
            runCatching { motionSink(id, ACTION_CANCEL, held.downTime, now, held.lastX, held.lastY) }
        }
    }

    companion object {
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0

        private fun injectMotion(displayId: Int, action: Int, downTime: Long, eventTime: Long, x: Float, y: Float): Boolean = runCatching {
            val props = arrayOf(MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_FINGER
            })
            val coords = arrayOf(MotionEvent.PointerCoords().apply {
                this.x = x
                this.y = y
                pressure = if (action == ACTION_UP || action == ACTION_CANCEL) 0f else 1f
                size = 1f
            })
            val event = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                props,
                coords,
                0,
                0,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
            try {
                bindDisplay(event, displayId)
                injectInputEvent(event)
            } finally {
                event.recycle()
            }
        }.getOrDefault(false)

        private fun injectKey(displayId: Int, action: Int, eventTime: Long, keyCode: Int): Boolean = runCatching {
            val event = KeyEvent(
                eventTime,
                eventTime,
                action,
                keyCode,
                0,
                0,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD,
            )
            bindDisplay(event, displayId)
            injectInputEvent(event)
        }.getOrDefault(false)

        private val setDisplayIdMethod: Method? by lazy {
            runCatching { InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType) }.getOrNull()
        }

        private val cachedInject: Pair<Any, Method>? by lazy {
            resolveInjectorFromClassNames(
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager",
            )
        }

        internal fun resolveInjectorFromClassNames(vararg classNames: String): Pair<Any, Method>? {
            for (name in classNames) {
                val resolved = runCatching {
                    val cls = Class.forName(name)
                    val instance = cls.getMethod("getInstance").invoke(null) ?: return@runCatching null
                    val inject = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                    instance to inject
                }.getOrNull()
                if (resolved != null) return resolved
            }
            return null
        }

        private fun bindDisplay(event: InputEvent, displayId: Int) {
            val method = setDisplayIdMethod ?: throw NoSuchMethodException("InputEvent.setDisplayId")
            method.invoke(event, displayId)
        }

        private fun injectInputEvent(event: InputEvent): Boolean {
            val (instance, inject) = cachedInject ?: return false
            return inject.invoke(instance, event, INJECT_INPUT_EVENT_MODE_ASYNC) == true
        }
    }
}
