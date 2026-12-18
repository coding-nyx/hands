package app.hermes.hands

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.media.ImageReader
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.*
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Owns the loopback API and preview lifetime independently of any chat application. */
class HandsHostService : Service(), AgentScreenHost {
    private val runtime get() = (application as HandsApplication).runtime
    private val main = Handler(Looper.getMainLooper())
    private val displayWorker = Executors.newSingleThreadExecutor()
    private val generation = AtomicLong()
    private val sessions = Any()
    @Volatile private var currentScreen: ScreenSession? = null
    @Volatile private var destroying = false
    private class ScreenSession(val generation: Long, val width: Int, val height: Int, val density: Int) {
        val ready = CountDownLatch(1)
        val closed = AtomicBoolean(false)
        val cleanupQueued = AtomicBoolean(false)
        @Volatile var displayId = -1
        @Volatile var failure: Throwable? = null
        var root: LinearLayout? = null
        var manager: WindowManager? = null
        var surface: Surface? = null
        var buffer: SurfaceTexture? = null
        var images: ImageReader? = null
        var resourcesReleased = false
        var collapsed = false
    }
    private var wake: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var lastNotificationKey: String? = null
    private val tick = object : Runnable {
        override fun run() {
            runtime.refresh()
            runtime.shizuku.refresh()
            val state = runtime.state.value
            val accessibilityReady = app.hermes.companion.device.CompanionAccessibilityService.bound &&
                !app.hermes.companion.device.CompanionAccessibilityService.explicitlyOff(this@HandsHostService) &&
                app.hermes.companion.device.CompanionAccessibilityService.listed(this@HandsHostService) == true
            if (state.serving && !accessibilityReady &&
                !app.hermes.companion.device.CompanionAccessibilityService.explicitlyOff(this@HandsHostService) &&
                app.hermes.companion.device.CompanionAccessibilityService.canWriteSecureSettings(this@HandsHostService)
            ) {
                runCatching {
                    app.hermes.companion.device.AccessibilitySettingsToggle.forContext(this@HandsHostService).setEnabled(true)
                }
            }
            val needsShizuku = state.target == "agent" || state.backend == "shizuku" ||
                (state.backend == "hybrid" && !accessibilityReady)
            val engine = runtime.shizuku.status.value
            if (state.serving && engine.running && engine.permissionGranted && !engine.bound) {
                runCatching { runtime.shizuku.autoConnectIfPermitted() }
            }
            if (state.consent && (runtime.screenControlExpected() || state.displayId > 0) && needsShizuku && (!engine.bound && !engine.running || !engine.permissionGranted)) runtime.stopSession()
            if (state.consent && (((runtime.screenControlExpected() && state.backend == "accessibility") && !accessibilityReady) ||
                    !getSystemService(NotificationManager::class.java).areNotificationsEnabled() ||
                    (state.target == "primary" && !android.provider.Settings.canDrawOverlays(this@HandsHostService)))) runtime.stopSession()
            val serving = runtime.state.value.serving
            if (serving && wake?.isHeld != true) {
                wake = runCatching {
                    getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:hands-service")
                        .apply { setReferenceCounted(false); acquire(24 * 60 * 60_000L) }
                }.getOrNull()
            } else if (!serving && wake?.isHeld == true) {
                runCatching { wake?.release() }
                wake = null
            }
            val keepWifi = serving && runtime.remoteAccess.value.enabled
            if (keepWifi && wifiLock?.isHeld != true) {
                wifiLock = runCatching {
                    val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    else @Suppress("DEPRECATION") WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    applicationContext.getSystemService(WifiManager::class.java)
                        ?.createWifiLock(mode, "$packageName:hands-wifi")
                        ?.apply { setReferenceCounted(false); acquire() }
                }.getOrNull()
            } else if (!keepWifi && wifiLock?.isHeld == true) {
                runCatching { wifiLock?.release() }
                wifiLock = null
            }
            val (key, built) = buildNotification()
            if (key != lastNotificationKey) {
                lastNotificationKey = key
                getSystemService(NotificationManager::class.java).notify(ID, built)
            }
            main.postDelayed(this, 1000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "Hands control", NotificationManager.IMPORTANCE_LOW))
        val (initialKey, initialNotification) = buildNotification()
        lastNotificationKey = initialKey
        startForeground(ID, initialNotification)
        runtime.screenHost = this
        try { runtime.startServer() }
        catch (_: Exception) { runtime.message("Couldn't start Hands. Another app may be using its local port (8765)."); stopSelf(); return }
        HandsAlwaysOn.clearResumeNotification(this)
        registerNetworkMonitor()
        main.post(tick)
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> {
                HandsAlwaysOn.setManuallyStopped(this, true)
                runtime.stopServer()
                stopSelf()
                return START_NOT_STICKY
            }
            DISARM -> runtime.disarm()
            STOP_STREAM -> runtime.stopStream()
            "hands.STOP_NOTIFICATIONS" -> runtime.notifications.close()
            else -> HandsAlwaysOn.setManuallyStopped(this, false)
        }
        return if (runtime.state.value.alwaysOn) START_STICKY else START_NOT_STICKY
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!destroying && runtime.state.value.alwaysOn && !HandsAlwaysOn.isManuallyStopped(this)) {
            HandsAlwaysOn.ensureRunning(applicationContext)
        }
    }
    override fun onDestroy() {
        destroying = true
        main.removeCallbacks(tick)
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        runtime.stopServer()
        closeScreen()
        runtime.screenHost = null
        runCatching { if (wake?.isHeld == true) wake?.release() }
        wake = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        displayWorker.shutdown()
        super.onDestroy()
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { main.post { runtime.refreshNetworkEndpoints() } }
            override fun onLost(network: Network) { main.post { runtime.refreshNetworkEndpoints() } }
            override fun onCapabilitiesChanged(network: Network, nc: NetworkCapabilities) { main.post { runtime.refreshNetworkEndpoints() } }
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) { main.post { runtime.refreshNetworkEndpoints() } }
        }
        if (runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess) {
            networkCallback = cb
        }
    }
    private fun buildNotification(): Pair<String, Notification> {
        val stop = PendingIntent.getService(this, 1, Intent(this, HandsHostService::class.java).setAction(DISARM), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopSharing = PendingIntent.getService(this, 3, Intent(this, HandsHostService::class.java).setAction("hands.STOP_NOTIFICATIONS"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopStream = PendingIntent.getService(this, 4, Intent(this, HandsHostService::class.java).setAction(STOP_STREAM), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val st = runtime.state.value
        val sharingOn = runtime.notifications.state.value.enabled
        val remoteOn = runtime.remoteAccess.value.enabled
        val title = when {
            st.streaming -> "Hands · live video streaming"
            st.armed -> "Hands · agent in control"
            st.consent -> "Hands · ready"
            else -> "Hands · on"
        }
        val text = when {
            st.streaming -> "${st.client} · ${st.streamSummary ?: "live stream"}"
            st.armed -> "${st.client} · ${if (st.target == "agent") "separate screen" else "your screen"}"
            st.consent -> "Waiting for an agent · tap Stop control to end"
            sharingOn -> "Notification sharing on · tap Stop sharing to pause"
            remoteOn -> "Ready for an agent · remote access on"
            else -> "Ready for an agent on this phone"
        }
        val key = "$title|$text|${st.streaming}|$sharingOn"
        val notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_hands)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true).setContentIntent(open).addAction(0, "Stop control", stop)
            .also { if (st.streaming) it.addAction(0, "Stop stream", stopStream) }
            .also { if (sharingOn) it.addAction(0, "Stop sharing", stopSharing) }.build()
        return key to notification
    }

    override fun start(width: Int, height: Int, density: Int): Int {
        check(Looper.myLooper() != Looper.getMainLooper())
        var fresh = false
        val screen = synchronized(sessions) {
            check(!destroying) { "service_unavailable" }
            currentScreen?.takeIf { !it.closed.get() }?.also {
                check(it.width == width && it.height == height && it.density == density) { "agent_screen_already_open" }
            } ?: ScreenSession(generation.incrementAndGet(), width, height, density).also {
                currentScreen = it
                fresh = true
            }
        }
        if (fresh) {
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
            val canOverlay = android.provider.Settings.canDrawOverlays(this)
            if (interactive && canOverlay) {
                main.post { showScreen(screen) }
            } else {
                startHeadlessScreen(screen)
            }
        }
        if (!screen.ready.await(8, TimeUnit.SECONDS) || screen.failure != null || screen.displayId <= 0 || screen.closed.get()) {
            closeSession(screen)
            throw IllegalStateException("agent_screen_failed", screen.failure)
        }
        return screen.displayId
    }

    private fun startHeadlessScreen(screen: ScreenSession) {
        displayWorker.execute {
            synchronized(sessions) {
                if (screen.closed.get() || currentScreen !== screen || destroying) {
                    screen.ready.countDown()
                    return@execute
                }
                try {
                    val images = ImageReader.newInstance(screen.width, screen.height, PixelFormat.RGBA_8888, 2)
                    images.setOnImageAvailableListener({ reader ->
                        runCatching { reader.acquireLatestImage()?.close() }
                    }, Handler(Looper.getMainLooper()))
                    screen.images = images
                    val surface = images.surface
                    screen.surface = surface
                    val id = runtime.shizuku.createAgentScreen(surface, screen.width, screen.height, screen.density)
                    screen.displayId = id
                    if (!screen.closed.get() && currentScreen === screen && !destroying) {
                        runtime.screenOpened(id)
                    }
                } catch (error: Throwable) {
                    screen.failure = error
                    closeSession(screen)
                } finally {
                    screen.ready.countDown()
                }
            }
        }
    }

    private fun showScreen(screen: ScreenSession) {
        if (screen.closed.get() || currentScreen !== screen || destroying) { screen.ready.countDown(); return }
        try {
            val manager = getSystemService(WindowManager::class.java)
            screen.manager = manager
            val scale = resources.displayMetrics.density
            val metrics = resources.displayMetrics
            val maxPreviewWidth = minOf((190 * scale).toInt(), metrics.widthPixels * 2 / 3).coerceAtLeast(1)
            val controlsHeight = (96 * scale).toInt() + 4
            val maxPreviewHeight = (metrics.heightPixels - controlsHeight - (24 * scale).toInt()).coerceAtLeast(1)
            // Constrain both axes first, then derive one scale. A short/landscape window
            // letterboxes the preview inside the control chrome instead of stretching apps.
            val previewWidth = minOf(maxPreviewWidth,
                (maxPreviewHeight.toDouble() * screen.width / screen.height).toInt().coerceAtLeast(1))
            val previewHeight = (previewWidth.toDouble() * screen.height / screen.width).toInt().coerceAtLeast(1)
            val shellWidth = maxOf(previewWidth, (112 * scale).toInt())
                .coerceAtMost((metrics.widthPixels - (16 * scale).toInt()).coerceAtLeast(1))
            val padPx = (6 * scale).toInt()
            val radiusPx = 12f * scale
            val strokePx = (1 * scale).toInt().coerceAtLeast(1)
            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = radiusPx
                    setColor(getColor(R.color.studio_background))
                    setStroke(strokePx, getColor(R.color.studio_card_border))
                }
                setPadding(padPx, padPx, padPx, padPx)
                clipToOutline = true
                contentDescription = "Independent agent screen"
            }
            screen.root = root
            val layout = WindowManager.LayoutParams(shellWidth, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                android.graphics.PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.TOP or Gravity.END
                x = (8 * scale).toInt()
                y = (100 * scale).toInt().coerceAtMost((metrics.heightPixels - previewHeight - controlsHeight).coerceAtLeast(0))
            }
            val title = TextView(this).apply {
                text = "Agent screen · drag"
                setTextColor(getColor(R.color.studio_text)); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER; minHeight = (48 * scale).toInt()
            }
            var initialY = 0; var downY = 0f; var initialX = 0; var downX = 0f
            title.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { initialY = layout.y; downY = event.rawY; initialX = layout.x; downX = event.rawX }
                    MotionEvent.ACTION_MOVE -> {
                        layout.y = (initialY + event.rawY - downY).toInt().coerceIn(0, (resources.displayMetrics.heightPixels - (96 * scale).toInt()).coerceAtLeast(0))
                        layout.x = (initialX - event.rawX + downX).toInt().coerceIn(0, (resources.displayMetrics.widthPixels - (64 * scale).toInt()).coerceAtLeast(0))
                        runCatching { manager.updateViewLayout(root, layout) }
                    }
                }; true
            }
            root.addView(title)
            val texture = TextureView(this)
            root.addView(texture, LinearLayout.LayoutParams(previewWidth, previewHeight).apply { gravity = Gravity.CENTER_HORIZONTAL })
            val buttons = LinearLayout(this).apply {
                setPadding(0, (4 * scale).toInt(), 0, 0)
            }
            fun button(label: String, danger: Boolean = false, onClick: (Button) -> Unit) = Button(this).apply {
                text = label; textSize = 11f; isAllCaps = false
                setTextColor(getColor(if (danger) R.color.studio_danger else R.color.studio_text))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 8f * scale
                    setColor(getColor(R.color.studio_surface_muted))
                }
                minWidth = (48 * scale).toInt(); minimumHeight = (48 * scale).toInt()
                setPadding((4 * scale).toInt(), 0, (4 * scale).toInt(), 0)
                setOnClickListener { onClick(this) }
            }
            val btnGap = (4 * scale).toInt()
            buttons.addView(button("Hide") { toggle ->
                screen.collapsed = !screen.collapsed
                // Keep the Surface attached while the non-focusable window becomes a bubble.
                layout.width = if (screen.collapsed) minOf((112 * scale).toInt(), shellWidth) else shellWidth
                layout.height = if (screen.collapsed) controlsHeight else WindowManager.LayoutParams.WRAP_CONTENT
                texture.alpha = if (screen.collapsed) 0f else 1f
                title.text = if (screen.collapsed) "Agent" else "Agent screen · drag"
                toggle.text = if (screen.collapsed) "Show" else "Hide"
                runCatching { manager.updateViewLayout(root, layout) }
            }, LinearLayout.LayoutParams(0, (48 * scale).toInt(), 1f).apply { marginEnd = btnGap })
            buttons.addView(button("Stop", danger = true) { runtime.disarm() }, LinearLayout.LayoutParams(0, (48 * scale).toInt(), 1f))
            root.addView(buttons, 1)
            texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(buffer: SurfaceTexture, w: Int, h: Int) {
                    synchronized(sessions) {
                        if (screen.closed.get() || currentScreen !== screen || destroying) {
                            buffer.release()
                            screen.ready.countDown()
                            return
                        }
                        buffer.setDefaultBufferSize(screen.width, screen.height)
                        screen.buffer = buffer
                        val surface = Surface(buffer)
                        screen.surface = surface
                        // Enqueue while holding the session lock. Teardown always lands behind
                        // this create and ahead of the next session's create on the same worker.
                        displayWorker.execute {
                            try {
                                if (!screen.closed.get()) {
                                    val id = runtime.shizuku.createAgentScreen(surface, screen.width, screen.height, screen.density)
                                    synchronized(sessions) {
                                        screen.displayId = id
                                        if (!screen.closed.get() && currentScreen === screen && !destroying) runtime.screenOpened(id)
                                    }
                                }
                            } catch (error: Throwable) {
                                screen.failure = error
                                closeSession(screen)
                            } finally { screen.ready.countDown() }
                        }
                    }
                }
                override fun onSurfaceTextureSizeChanged(buffer: SurfaceTexture, w: Int, h: Int) {
                    if (!screen.closed.get()) buffer.setDefaultBufferSize(screen.width, screen.height)
                }
                override fun onSurfaceTextureUpdated(buffer: SurfaceTexture) = Unit
                override fun onSurfaceTextureDestroyed(buffer: SurfaceTexture): Boolean {
                    // Returning false transfers ownership to this session. Its display is
                    // destroyed on the worker before Surface and SurfaceTexture are released.
                    closeSession(screen)
                    return false
                }
            }
            manager.addView(root, layout)
        } catch (error: Throwable) {
            screen.failure = error
            closeSession(screen)
            screen.ready.countDown()
        }
    }

    private fun closeSession(screen: ScreenSession) {
        synchronized(sessions) {
            screen.closed.set(true)
            screen.ready.countDown()
            if (currentScreen === screen) {
                currentScreen = null
                runtime.screenClosed()
            }
            if (screen.cleanupQueued.compareAndSet(false, true)) {
                // One-way revocation does not wait behind an in-flight input command.
                runtime.shizuku.cancelAsync()
                if (!displayWorker.isShutdown) displayWorker.execute {
                    try { runCatching { runtime.shizuku.destroyAgentScreen() } }
                    finally {
                        synchronized(sessions) {
                            if (!screen.resourcesReleased) {
                                screen.surface?.release()
                                screen.buffer?.release()
                                runCatching { screen.images?.close() }
                                screen.resourcesReleased = true
                            }
                        }
                    }
                }
            }
        }
        val remove = Runnable {
            screen.root?.let { root -> runCatching { screen.manager?.removeViewImmediate(root) } }
            screen.root = null
        }
        // onDestroy already runs on main: remove synchronously so its TextureView callbacks
        // finish before executor shutdown. There is no binder/privileged work on this thread.
        if (Looper.myLooper() == Looper.getMainLooper()) remove.run() else main.post(remove)
    }

    override fun closeScreen() {
        val screen = synchronized(sessions) { currentScreen }
        if (screen != null) closeSession(screen)
        else runtime.shizuku.cancelAsync()
    }

    override fun dimensions(): Pair<Int, Int>? = synchronized(sessions) {
        currentScreen?.takeIf { !it.closed.get() && it.displayId > 0 }?.let { it.width to it.height }
    }

    companion object {
        const val STOP = "app.hermes.hands.STOP"
        const val DISARM = "app.hermes.hands.DISARM"
        const val STOP_STREAM = "app.hermes.hands.STOP_STREAM"
        private const val CHANNEL = "hands.control"
        private const val ID = 4801
    }
}
