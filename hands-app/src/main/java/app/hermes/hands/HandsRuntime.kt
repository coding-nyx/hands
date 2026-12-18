package app.hermes.hands

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.util.Base64
import app.hermes.companion.device.*
import app.hermes.companion.domain.DeviceLanePolicy
import app.hermes.companion.domain.CompactTree
import app.hermes.companion.domain.SwipeSpec
import app.hermes.companion.device.AccessibilitySettingsToggle
import app.hermes.hands.engine.InstallFailure
import app.hermes.hands.engine.ShizukuController
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock

internal object AccessibilityArmPolicy {
    fun shouldRecover(directOnly: Boolean, target: String, backend: String, shizukuReady: Boolean,
        accessibilityBound: Boolean, explicitlyOff: Boolean, secureGrant: Boolean): Boolean =
        !directOnly && target == "primary" && !accessibilityBound && !explicitlyOff && secureGrant &&
            (backend == "accessibility" || (backend == "hybrid" && !shizukuReady))
}

internal object AccessibilityReadiness {
    fun allows(bound: Boolean, explicitlyOff: Boolean, listed: Boolean?): Boolean =
        bound && !explicitlyOff && listed == true
}

data class HandsState(
    val serving: Boolean = false,
    val alwaysOn: Boolean = false,
    val allowUnattendedRearm: Boolean = true,
    val batteryUnrestricted: Boolean = false,
    val consent: Boolean = false,
    val armed: Boolean = false,
    val backend: String = "hybrid",
    val target: String = "agent",
    val displayId: Int = -1,
    val client: String = "No active controller",
    val message: String = "Start the service and choose a screen for control.",
    val protectedPackages: Set<String> = emptySet(),
    val streaming: Boolean = false,
    val streamSummary: String? = null,
)

interface AgentScreenHost {
    fun start(width: Int, height: Int, density: Int): Int
    fun closeScreen()
    fun dimensions(): Pair<Int, Int>? = null
}

/** Agent-neutral policy/executor. No Hermes profile, model or gateway dependency. */
class HandsRuntime(
    private val context: Context,
    val shizuku: ShizukuController,
    private val tlsIdentityFactory: (Context) -> TlsIdentity = { TlsIdentity(it) },
) {
    val tokens = ClientTokens(context)
    val remotePairing = RemotePairing(tokens::issue)
    val installHistory = HandsInstallHistory(context)
    internal val appInstaller by lazy {
        HandsAppInstaller(
            context = context,
            requirePackageAllowed = ::requirePackageAllowed,
            targetIsAgent = { state.value.target == "agent" },
            wallClock = { wallClock() },
        )
    }
    internal var sourceResolver: AppSourceResolver = AppSourceResolver()
    private val preferences = context.getSharedPreferences("hands.settings", Context.MODE_PRIVATE)
    private val _remoteAccess = MutableStateFlow(RemoteAccessState(
        autoStart = preferences.getBoolean("remote_enabled", true),
    ))
    val remoteAccess: StateFlow<RemoteAccessState> = _remoteAccess
    private val _localAuthorization = MutableStateFlow<String?>(null)
    val localAuthorization: StateFlow<String?> = _localAuthorization
    private val _state = MutableStateFlow(HandsState(
        alwaysOn = preferences.getBoolean("always_on", false),
        allowUnattendedRearm = preferences.getBoolean("allow_unattended_rearm", true),
        batteryUnrestricted = HandsAlwaysOn.isBatteryUnrestricted(context),
        backend = preferences.getString("backend", "hybrid") ?: "hybrid",
        target = preferences.getString("target", "agent") ?: "agent",
        protectedPackages = preferences.getStringSet("protected", emptySet()).orEmpty().toSet(),
    ))
    val state: StateFlow<HandsState> = _state
    internal val lease = ControlLease(SystemClock::elapsedRealtime)
    private val commands = ReentrantLock()
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pairingBoundary = LocalPairingBoundary(commands, { revokeControl() },
        remotePairing::openWindow, ::requirePairingReady,
        { _localAuthorization.value != null || remotePairing.state.value.let { it.open || it.pending != null } })
    val secureEntry by lazy { HandsSecureEntryController(context, this) }
    internal val eventEngine: HandsEventEngine by lazy {
        HandsEventEngine(context).also { engine ->
            engine.mayReadNotificationContent = { id -> notifications.state.value.let { it.enabled && it.clientId == id } }
        }
    }
    val notifications: HandsNotifications by lazy {
        HandsNotifications(context, { state.value.protectedPackages },
            { DevicePrivacy.active || pairingBoundary.isProtected }).also { n ->
            n.onAcceptedEvent = { payload -> eventEngine.emit("notification", payload) }
        }
    }
    private val deviceTools by lazy { HandsDeviceTools(context, protectedPackages = { state.value.protectedPackages }, targetIsAgent = { state.value.target == "agent" }) }
    private val secureSettingsTools by lazy { HandsSecureSettingsTools(context, protectedPackages = { state.value.protectedPackages }) }
    private val connectivityTools by lazy { HandsConnectivityTools(context) { cmd -> runShizukuShell(cmd) } }
    private val pimTelephonyTools by lazy { HandsPimTelephonyTools(context) }
    private val packageIntentTools by lazy {
        HandsPackageIntentTools(
            context = context,
            isProtectedPackage = { pkg -> DeviceLanePolicy.isProtected(pkg, state.value.protectedPackages + context.packageName) },
            runShell = { cmd -> runShizukuShell(cmd) },
        )
    }
    private val cameraOcrTools by lazy { HandsCameraOcrTools(context, captureScreen = { captureScreenForOcr() }) }
    val streamController by lazy { app.hermes.hands.stream.HandsStreamController(context, this) }
    @Volatile private var approvedPermissions: String? = null
    @Volatile var screenHost: AgentScreenHost? = null
    @Volatile private var observation: ScreenObservation? = null
    @Volatile private var controllerLabel = "No active controller"
    @Volatile private var activeClientId: String? = null
    private var server: HandsHttpServer? = null
    private var remoteServer: HandsHttpServer? = null
    private val directOnlyHolders = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val holderClassification = Any()
    private val physicalHold = HandsKeepAwake(context, "hands-armed")
    private val standaloneHold = HandsKeepAwake(context, "hands-standalone")
    @Volatile private var standaloneDeadline = 0L
    @Volatile private var privilegedSession = 0L

    fun configure(backend: String = state.value.backend, target: String = state.value.target) {
        require(backend in setOf("accessibility", "shizuku", "hybrid"))
        require(target in setOf("primary", "agent", "auto"))
        disarmControl()
        preferences.edit().putString("backend", backend).putString("target", target).apply()
        _state.value = state.value.copy(backend = backend, target = target)
    }

    @Synchronized fun setAlwaysOn(enabled: Boolean) {
        HandsAlwaysOn.setEnabled(context, enabled)
        _state.value = state.value.copy(
            alwaysOn = enabled,
            batteryUnrestricted = HandsAlwaysOn.isBatteryUnrestricted(context),
        )
    }

    @Synchronized fun setAllowUnattendedRearm(enabled: Boolean) {
        preferences.edit().putBoolean("allow_unattended_rearm", enabled).apply()
        _state.value = state.value.copy(allowUnattendedRearm = enabled)
    }

    private fun runShizukuShell(cmd: String): JSONObject {
        if (!shizuku.status.value.bound) {
            if (shizuku.status.value.running && shizuku.status.value.permissionGranted) {
                runCatching { shizuku.connect(waitMs = 1000) }
            }
        }
        check(shizuku.status.value.bound) { "shizuku_required" }
        val res = shizuku.execute("device.shell.exec", JSONObject().put("command", cmd), 0)
        if (!res.optBoolean("ok")) {
            val code = res.optJSONObject("error")?.optString("code").takeIf { !it.isNullOrBlank() } ?: "shizuku_command_failed"
            throw IllegalStateException(code)
        }
        return res.optJSONObject("result") ?: JSONObject()
    }

    private fun captureScreenForOcr(): JSONObject {
        val reply = screenCommand("device.screenshot", JSONObject()) {}
        if (!reply.optBoolean("ok")) {
            val code = reply.optJSONObject("error")?.optString("code").takeIf { !it.isNullOrBlank() } ?: "screenshot_failed"
            throw IllegalStateException(code)
        }
        return reply.getJSONObject("result")
    }

    /** [owner] is the client that scheduled the run; only it is shown the arguments. */
    fun executeScheduled(id: String, action: String, args: JSONObject, owner: String? = null) {
        eventEngine.emit(
            "scheduler",
            JSONObject()
                .put("id", id)
                .put("action", action)
                .put("args", args),
            owner,
        )
    }

    @Synchronized fun refreshNetworkEndpoints() {
        if (_remoteAccess.value.enabled) {
            _remoteAccess.value = _remoteAccess.value.copy(endpoints = remoteEndpoints())
        }
    }

    fun protect(packages: Set<String>) {
        require(packages.size <= 100 && packages.all { DeviceLanePolicy.normalizePackage(it) == it })
        disarmControl()
        preferences.edit().putStringSet("protected", packages).apply()
        _state.value = state.value.copy(protectedPackages = packages.toSet())
    }

    /** Destinations agents asked to send phone events to, and which of them the owner has allowed. */
    val webhookDestinations: StateFlow<List<WebhookDestination>> get() = eventEngine.destinations
    fun allowWebhookDestination(authority: String) = eventEngine.approveDestination(authority)
    fun removeWebhookDestination(authority: String) = eventEngine.removeDestination(authority)

    fun revokeClient(id: String) {
        // The credential goes first: even if stopping what the client held fails, the token no longer works.
        try { tokens.revoke(id) } finally { forgetClientImpl(id) }
    }

    /**
     * Ends everything a client held (control, notification scope, event subscriptions). The token itself is removed
     * separately, and first. Each step is tried even if an earlier one fails, failures are logged, and if stopping control
     * itself fails the lease is revoked directly: a client's lease must never outlive its token.
     */
    private fun forgetClient(id: String) {
        try {
            if (activeClientId == id || lease.holders().any { it.owner.startsWith("$id:") }) {
                try { stopControlForRemovedClient() }
                catch (failure: Exception) {
                    android.util.Log.w("HandsRuntime", "Stopping control for a removed client failed; stopping it directly", failure)
                    emergencyStop()
                }
            }
        } finally {
            try { streamController.stopIfOwner(clientId = id) } catch (failure: Exception) { android.util.Log.w("HandsRuntime", "Could not stop a removed client's live stream", failure) }
            try { notifications.onClientRevoked(id) } catch (failure: Exception) { android.util.Log.w("HandsRuntime", "Could not end a removed client's notification sharing", failure) }
            try { eventEngine.onClientRevoked(id) } catch (failure: Exception) { android.util.Log.w("HandsRuntime", "Could not end a removed client's event subscriptions", failure) }
        }
    }

    /** Replaceable in tests: ends everything a removed client held. */
    internal var forgetClientImpl: (String) -> Unit = ::forgetClient
    /** Replaceable in tests: the normal way control is stopped for a removed client. */
    internal var stopControlForRemovedClient: () -> Unit = ::disarmControl

    /**
     * Last resort when [disarmControl] itself fails: every step is tried on its own, so one failure cannot leave the lease,
     * the agent screen or the privileged session running. Mirrors [revokeControl] without anything that could throw again.
     */
    internal fun emergencyStop() {
        fun step(name: String, block: () -> Unit) { try { block() } catch (failure: Throwable) { android.util.Log.w("HandsRuntime", "Emergency stop: $name failed", failure) } }
        step("lease") { synchronized(holderClassification) { lease.revoke(); directOnlyHolders.clear() } }
        approvedPermissions = null
        privilegedSession = 0
        activeClientId = null
        step("privileged session") { shizuku.cancelAsync() }
        step("live stream") { streamController.stop() }
        step("agent screen") { screenHost?.closeScreen() }
        step("screen hold") { physicalHold.release(); standaloneHold.release() }
        step("private entry") { secureEntry.cancelPending() }
        step("speech") { SpeechToolbox.stop() }
        step("state") { _state.value = state.value.copy(consent = false, armed = false, displayId = -1, client = "No active controller", message = "Control is off.", streaming = false, streamSummary = null) }
    }

    fun configureNotifications(enabled: Boolean, clientId: String?, packages: Set<String>, content: String,
        retentionMinutes: Int, includeCalls: Boolean, approvalId: String) {
        check(_localAuthorization.value == approvalId) { "approval_cancelled" }
        requireLocalAuthorizationReady()
        require(clientId == null || tokens.clients().any { it.id == clientId }) { "unknown_client" }
        if (enabled) {
            check(state.value.serving) { "service_required" }
            check(context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) { "service_notifications_required" }
            check(MobilePermissions.states(context).first { it.id == "notifications" }.granted) { "notification_access_required" }
        }
        notifications.configureLocal(enabled, clientId, packages, content, retentionMinutes, includeCalls)
    }

    /** Android callers and manual token dialogs share the same pause/drain boundary. */
    fun beginLocalAuthorization(): String {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { "Prepare local approval from a worker." }
        val id = java.util.UUID.randomUUID().toString()
        pairingBoundary.open(show = { _localAuthorization.value = id }, ready = ::requireLocalAuthorizationReady)
        return id
    }

    fun endLocalAuthorization(id: String) {
        pairingBoundary.cancelIf({ _localAuthorization.value == id }) { _localAuthorization.value = null }
        notifications.refresh()
    }

    fun closePairingDialog() {
        remotePairing.close()
        pairingBoundary.cancel {
            _localAuthorization.value = null
        }
        notifications.refresh()
    }

    fun issueLocalClient(label: String, approvalId: String, protectedAdditions: Set<String> = emptySet(),
        callerPackage: String? = null): Pair<ClientTokens.Client, String> {
        check(_localAuthorization.value == approvalId) { "approval_cancelled" }
        requireLocalAuthorizationReady()
        if (protectedAdditions.isNotEmpty()) {
            val combined = state.value.protectedPackages + protectedAdditions
            require(combined.size <= 100 && combined.all { DeviceLanePolicy.normalizePackage(it) == it })
            preferences.edit().putStringSet("protected", combined).apply()
            _state.value = state.value.copy(protectedPackages = combined)
        }
        // The old credential stays valid until the new one is confirmed: a cancelled approval undoes only the new one.
        val issued = tokens.issueFor(label, callerPackage, replaceExisting = false)
        if (_localAuthorization.value != approvalId) {
            tokens.revoke(issued.client.id)
            throw IllegalStateException("approval_cancelled")
        }
        // Re-approving an app replaces its old access. Remove the old tokens first, then what they held. Anything that
        // fails from here on withdraws the new credential too, so the outcome is all or nothing and no slot (of 32) leaks
        // behind a credential the caller never received.
        try {
            if (issued.replaced.isNotEmpty()) tokens.revokeAll(issued.replaced.map { it.id })
            issued.replaced.forEach { forgetClientImpl(it.id) }
        } catch (failure: Throwable) {
            runCatching { tokens.revoke(issued.client.id) }
            throw failure
        }
        return issued.client to issued.token
    }

    private fun requireLocalAuthorizationReady() {
        check(isScreenOn() && !isLocked() && !DevicePrivacy.active) { "Unlock the phone before approving a client." }
    }

    /** Local UI only. No command can enable a listener or open a pairing window. */
    @Synchronized fun enableRemote() {
        check(server != null) { "Start the connection service first." }
        check(isScreenOn() && !isLocked() && !DevicePrivacy.active) { "Unlock the phone before enabling remote access." }
        preferences.edit().putBoolean("remote_enabled", true).apply()
        startRemoteInternal()
    }

    internal fun startRemoteInternal() {
        if (remoteServer != null) return
        _remoteAccess.value = RemoteAccessState(message = "Starting encrypted access…", starting = true, autoStart = true)
        try {
            val identity = tlsIdentityFactory(context)
            val next = HandsHttpServer(
                tokens::authenticate,
                { status() },
                ::command,
                port = 8766,
                remoteIdentity = identity,
                pair = remotePairing::request,
                streamEvents = { reader, listener -> eventEngine.addClientStreamListener(reader.id, listener) },
                stream = streamController::handleHttpStream,
                uploadInstall = ::handleInstallUpload,
            )
            next.start()
            remoteServer = next
            _remoteAccess.value = RemoteAccessState(true, identity.fingerprint, remoteEndpoints(),
                "Encrypted access is available to paired agents. Screen control uses the screen and backend selected in Hands.",
                autoStart = true)
        } catch (failure: Exception) {
            _remoteAccess.value = RemoteAccessState(message = "Could not start encrypted access. ${failure.message ?: "Try again."}",
                autoStart = true)
            throw failure
        }
    }

    @Synchronized fun disableRemote(clearPreference: Boolean = true) {
        if (clearPreference) {
            preferences.edit().putBoolean("remote_enabled", false).apply()
        }
        remotePairing.close()
        val previous = remoteServer
        remoteServer = null
        if (_remoteAccess.value.enabled) disarmControl()
        val auto = preferences.getBoolean("remote_enabled", true)
        try { previous?.close() }
        finally { _remoteAccess.value = RemoteAccessState(autoStart = auto) }
    }

    fun openRemotePairing() {
        check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) { "Open pairing from a worker." }
        requirePairingReady()
        pairingBoundary.open()
    }

    private fun requirePairingReady() {
        check(remoteAccess.value.enabled) { "Turn on remote access first." }
        check(isScreenOn() && !isLocked() && !DevicePrivacy.active) { "Unlock the phone before pairing an agent." }
    }

    fun approve() {
        check(!pairingBoundary.isProtected) { "Close pairing before allowing a control session." }
        check(state.value.serving) { "Start the connection service first." }
        check(!DevicePrivacy.active) { "Finish private entry on this phone first." }
        check(context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) { "Allow Hands notifications so the Stop control stays available." }
        check(android.provider.Settings.canDrawOverlays(context)) { "Allow the floating screen permission before starting control." }
        disarmControl()
        approvedPermissions = MobilePermissions.signature(context)
        lease.approve()
        observation = null
        refresh("Ready for a controller while the service is running.")
    }

    /** Explicit global/local Stop also stops passive sharing. Scoped holder release does not. */
    fun disarm() {
        disarmControl()
        notifications.close()
    }

    /** Stops any active live video stream without revoking the controller lease. */
    fun stopStream() {
        streamController.stop()
        updateStreamUiState(streaming = false, summary = null)
    }

    internal fun updateStreamUiState(streaming: Boolean, summary: String?) {
        _state.value = state.value.copy(streaming = streaming, streamSummary = summary)
    }

    /** A control backend failure does not withdraw the separate notification approval. */
    internal fun stopSession() = disarmControl()

    private fun disarmControl() {
        pairingBoundary.cancel {
            _localAuthorization.value = null
            remotePairing.close()
        }
        revokeControl(clearAuthorization = false)
        notifications.refresh()
    }

    private fun revokeControl(clearAuthorization: Boolean = true) {
        if (clearAuthorization) {
            _localAuthorization.value = null
            remotePairing.close()
        }
        synchronized(holderClassification) {
            lease.revoke()
            directOnlyHolders.clear()
        }
        approvedPermissions = null
        streamController.stop()
        secureEntry.cancelPending()
        SpeechToolbox.stop()
        privilegedSession = 0
        shizuku.cancelAsync()
        runCatching { physicalHold.release() }
        observation = null
        activeClientId = null
        controllerLabel = "No active controller"
        // Releasing the independent display also cancels its pending input/capture.
        screenHost?.closeScreen()
        _state.value = state.value.copy(consent = false, armed = false, displayId = -1, client = controllerLabel,
            message = "Control is off.", streaming = false, streamSummary = null)
    }

    fun screenOpened(id: Int) {
        streamController.bumpDisplayGeneration()
        _state.value = state.value.copy(displayId = id)
    }
    fun screenClosed() {
        val hadDisplay = state.value.displayId > 0
        streamController.bumpDisplayGeneration()
        _state.value = state.value.copy(displayId = -1)
        observation = null
        if (hadDisplay && lease.active()) disarmControl()
    }
    fun message(text: String) { _state.value = state.value.copy(message = text) }
    fun screenControlExpected(): Boolean = synchronized(holderClassification) {
        lease.holders().any { it.id !in directOnlyHolders }
    }
    private fun accessibilityReady() = AccessibilityReadiness.allows(CompanionAccessibilityService.bound,
        CompanionAccessibilityService.explicitlyOff(context), CompanionAccessibilityService.listed(context))
    private fun screenReady(): Boolean {
        val st = state.value
        val engine = shizuku.status.value
        val privileged = engine.bound && engine.permissionGranted && engine.running
        return when (st.backend) {
            "accessibility" -> (st.target == "primary" || st.target == "auto") && accessibilityReady()
            "shizuku" -> privileged
            else -> privileged || ((st.target == "primary" || st.target == "auto") && accessibilityReady())
        }
    }

    /** Local preview uses the same approved session; it never acquires a remote controller lease. */
    fun openPreview(): Int {
        check(state.value.serving && (state.value.target == "agent" || state.value.target == "auto")) { "Start the service and select the agent screen first." }
        check(state.value.backend != "accessibility") { "Choose Automatic control or Shizuku to use the separate agent screen." }
        val epoch = lease.currentEpoch()
        if (privilegedSession == 0L) privilegedSession = shizuku.beginSession()
        check(state.value.serving && lease.currentEpoch() == epoch) { "disarmed" }
        val display = checkNotNull(screenHost).start(720, 1280, 240)
        if (!state.value.serving || lease.currentEpoch() != epoch) { disarmControl(); throw IllegalStateException("disarmed") }
        return display
    }

    @Synchronized fun startServer() {
        if (server != null) return
        runCatching { sweepStagedApks() }
        val next = HandsHttpServer(
            tokens::authenticate,
            { status() },
            ::command,
            streamEvents = { reader, listener -> eventEngine.addClientStreamListener(reader.id, listener) },
            stream = streamController::handleHttpStream,
            uploadInstall = ::handleInstallUpload,
        )
        next.start()
        server = next
        eventEngine.startMonitoring()
        _state.value = state.value.copy(serving = true)
        if (preferences.getBoolean("remote_enabled", true)) {
            runCatching { startRemoteInternal() }
        }
    }
    @Synchronized fun stopServer() {
        _state.value = state.value.copy(serving = false)
        disarmControl()
        notifications.close()
        eventEngine.stopMonitoring()
        disableRemote(clearPreference = false)
        standaloneDeadline = 0L
        standaloneHold.release()
        server?.close(); server = null
        _state.value = state.value.copy(serving = false)
    }

    fun refresh(message: String? = null) {
        remotePairing.refresh()
        notifications.refresh()
        notifications.state.value.clientId?.takeIf { id -> tokens.clients().none { it.id == id } }?.let(notifications::onClientRevoked)
        if ((isLocked() || !isScreenOn() || DevicePrivacy.active) && pairingBoundary.isProtected) {
            pairingBoundary.cancel {
                _localAuthorization.value = null
                remotePairing.close()
            }
        }
        if (_remoteAccess.value.enabled) _remoteAccess.value = _remoteAccess.value.copy(endpoints = remoteEndpoints())
        val wasApproved = state.value.consent
        val approved = lease.approved()
        if (wasApproved && !approved) { disarmControl(); return }
        // Do not invalidate a fresh hold between beginSession(), lease acquisition and
        // its first overlay attach. Expiry above still revokes an in-flight command.
        if (!commands.tryLock()) return
        try {
        if (standaloneDeadline != 0L && (standaloneDeadline <= SystemClock.elapsedRealtime() || !standaloneHold.isHeld)) {
            standaloneDeadline = 0L; standaloneHold.release()
        }
        _state.value = state.value.copy(
            alwaysOn = HandsAlwaysOn.isEnabled(context),
            batteryUnrestricted = HandsAlwaysOn.isBatteryUnrestricted(context),
            consent = approved,
            armed = lease.active(),
            client = controllerLabel,
            message = message ?: state.value.message,
        )
        try {
            // Both targets require an unlocked phone. Keep the visible, bounded hold
            // while an agent reasons, without waking a sleeping or locked device.
            if (state.value.armed && !isLocked() && isScreenOn()) physicalHold.renew((lease.remainingSeconds() * 1000).coerceAtLeast(1))
            else physicalHold.release()
        } catch (_: Exception) {
            disarmControl()
            this.message("Screen hold stopped. Check the floating-screen permission and unlock the phone before retrying.")
        }
        } finally { commands.unlock() }
    }

    private fun packageDenyRules(): List<String> = LaunchGuard.denyRules(state.value.protectedPackages, context.packageName)
    private fun requirePackageAllowed(pkg: String) = LaunchGuard.requireAllowed(pkg, state.value.protectedPackages, context.packageName)

    /** Reads the package name inside an APK; replaceable in tests (Robolectric cannot parse a real APK). */
    internal var archivePackageName: (String) -> String? = { path ->
        runCatching { context.packageManager.getPackageArchiveInfo(path, 0)?.packageName }.getOrNull()
    }

    /** The package name inside an APK Hands can read, or null. */
    private fun apkPackage(path: String): String? = archivePackageName(path)?.takeIf { it.isNotBlank() }

    private val stagedApkDir: java.io.File get() = java.io.File(context.cacheDir, "hands-install")
    /** Replaceable in tests. */
    internal var wallClock: () -> Long = System::currentTimeMillis

    /**
     * Removes staged APK copies older than [maxAgeMs]. The system installer reads a copy only after the person taps
     * Install, which Hands cannot observe, so a copy stays until it is this old (or its install was refused here);
     * a newer install never removes another install's copy.
     */
    internal fun sweepStagedApks(maxAgeMs: Long = STAGED_APK_MAX_AGE_MS) {
        stagedApkDir.listFiles()?.forEach { entry ->
            if (entry.name == "uploads") {
                entry.listFiles()?.forEach { if (wallClock() - it.lastModified() > maxAgeMs) it.deleteRecursively() }
            } else if (wallClock() - entry.lastModified() > maxAgeMs) {
                entry.deleteRecursively()
            }
        }
    }

    /**
     * A private copy of an APK that only Hands can write, so the file cannot be swapped between the package-name check
     * and the install. Each install gets its own file name. Null when the source cannot be read.
     */
    private fun stageApk(path: String): java.io.File? = runCatching {
        val source = java.io.File(path)
        require(source.isFile && source.canRead())
        stagedApkDir.mkdirs()
        sweepStagedApks()
        java.io.File(stagedApkDir, "${java.util.UUID.randomUUID()}.apk").also { source.copyTo(it, overwrite = false) }
    }.getOrNull()

    /**
     * Guards and then runs an install or uninstall. Whether Shizuku is bound is read once, used for both the guard and
     * the choice of path, and read again before dispatch: if it changed in between (Shizuku dropped), the command is
     * refused with `guard_unavailable` rather than sent down the other path with arguments checked for this one.
     */
    internal fun runPackageAction(
        action: String, args: JSONObject, shizukuBound: () -> Boolean, serviceEnforcesGuard: () -> Boolean,
        viaShizuku: (JSONObject) -> JSONObject, viaInstaller: (JSONObject) -> JSONObject,
    ): JSONObject {
        val bound = shizukuBound()
        val checked = guardPackageAction(action, args, bound, serviceEnforcesGuard)
        if (shizukuBound() != bound) {
            // Do not leave the private copy behind for an install that is not going to happen.
            checked.optString("path").takeIf { it != args.optString("path") }?.let { java.io.File(it).delete() }
            throw IllegalStateException("guard_unavailable")
        }
        val silentUninstall = action == "device.apps.uninstall" && args.optBoolean("silent", false)
        val privileged = bound && (action == "device.apps.install" || silentUninstall)
        return if (privileged) viaShizuku(checked) else viaInstaller(checked)
    }

    /**
     * The one rule for opening, installing and uninstalling apps (see [LaunchGuard]): refuses with `protected_package`
     * (or `apk_unreadable`, `guard_unavailable`) and returns the arguments to act on. For an install through the
     * installer screen, the APK is copied to a private file, its package name is checked on the copy, and the copy is
     * what gets installed. When a Shizuku service does the work, the service is asked to prove it enforces the deny list
     * first (an older one would ignore it), the deny list is attached (replacing anything the agent sent), and the
     * service reads the APK itself as the shell user, so a name Hands can read is only a first check here.
     */
    internal fun guardPackageAction(action: String, args: JSONObject, shizukuBound: Boolean, serviceEnforcesGuard: () -> Boolean): JSONObject {
        when (action) {
            "device.open_app" -> requirePackageAllowed(args.optString("package"))
            "device.apps.uninstall" -> {
                requirePackageAllowed(args.optString("package"))
                if (args.optBoolean("silent", false) && shizukuBound) {
                    check(serviceEnforcesGuard()) { "guard_unavailable" }
                    return JSONObject(args.toString()).put("deny_packages", JSONArray(packageDenyRules()))
                }
            }
            "device.apps.install" -> {
                args.optString("package").takeIf { it.isNotBlank() }?.let(::requirePackageAllowed)
                args.optString("fdroid_package").takeIf { it.isNotBlank() }?.let(::requirePackageAllowed)
                val path = args.optString("path")
                val extraPaths = buildList {
                    val arr = args.optJSONArray("paths")
                    if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
                if (shizukuBound) {
                    check(serviceEnforcesGuard()) { "guard_unavailable" }
                    if (path.isNotBlank()) apkPackage(path)?.let(::requirePackageAllowed)
                    extraPaths.forEach { p -> apkPackage(p)?.let(::requirePackageAllowed) }
                    return JSONObject(args.toString()).put("deny_packages", JSONArray(packageDenyRules()))
                }
                if (path.isNotBlank()) {
                    val staged = stageApk(path) ?: throw IllegalStateException("apk_unreadable")
                    try { requirePackageAllowed(apkPackage(staged.absolutePath) ?: throw IllegalStateException("apk_unreadable")) }
                    catch (failure: Exception) { staged.delete(); throw failure }
                    return JSONObject(args.toString()).put("path", staged.absolutePath)
                }
            }
        }
        return args
    }

    /** This Hands build's version name, for `/v1/status`; null when Android cannot say. */
    private val appVersion: String? by lazy {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    fun leaseRemainingSeconds(): Long = lease.remainingSeconds()

    fun appInstallStatus(): JSONObject {
        val bound = shizuku.status.value.bound
        val unknownSources = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        val mode = when {
            bound -> "shizuku_session"
            unknownSources -> "package_installer"
            else -> "needs_setup"
        }
        return JSONObject()
            .put("ready", bound || unknownSources)
            .put("silent_available", bound)
            .put("silent_updates_available", bound || unknownSources)
            .put("mode", mode)
            .put("unknown_sources_granted", unknownSources)
            .put("supported_formats", JSONArray(listOf("apk", "apks", "xapk", "apkm", "split_apks")))
            .put("supported_sources", JSONArray(listOf("path", "paths", "url", "urls", "upload", "fdroid", "github", "play_store")))
            .put("upload_path", "/v1/install/upload")
            .put("max_upload_bytes", HandsAppInstaller.MAX_UPLOAD_BYTES)
    }

    internal fun handleInstallUpload(
        client: ClientTokens.Client,
        headers: Map<String, String>,
        input: java.io.InputStream,
        contentLength: Long,
    ): JSONObject {
        if (tokens.clients().none { it.id == client.id }) return error("unauthorized", "This client has been revoked")
        if (pairingBoundary.isProtected) return error("pairing_active", "Remote access is paused while a client is approved on this phone")
        if (DevicePrivacy.active) return error("privacy_active", "Remote access is paused for private entry")
        val controller = headers["x-hands-controller-id"].orEmpty()
        val leaseId = headers["x-hands-lease-id"].orEmpty()
        if (!controller.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) {
            return error("bad_args", "X-Hands-Controller-Id header is required")
        }
        if (leaseId.isBlank()) {
            return error("disarmed", "X-Hands-Lease-Id header is required")
        }
        return try {
            lease.require("${client.id}:$controller", leaseId)
            val staged = appInstaller.stageUpload(
                rawFilename = headers["x-hands-filename"],
                input = input,
                declaredLength = contentLength,
                expectedSha256 = headers["x-hands-sha256"],
            )
            ok(
                JSONObject()
                    .put("upload_id", staged.id)
                    .put("filename", staged.originalFilename)
                    .put("bytes", staged.bytes)
                    .put("sha256", staged.sha256),
            )
        } catch (t: Exception) {
            failure(t)
        }
    }

    fun status(): JSONObject {
        refresh()
        val st = state.value
        val engine = shizuku.status.value
        val screenReady = screenReady()
        val km = context.getSystemService(KeyguardManager::class.java)
        val locked = km?.isKeyguardLocked == true
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        val screenOn = pm?.isInteractive == true
        val effectiveTarget = when (st.target) {
            "auto" -> if ((locked || !screenOn || !accessibilityReady()) && (st.backend != "accessibility" && engine.bound && engine.permissionGranted)) "agent" else "primary"
            else -> st.target
        }
        return ok(JSONObject().put("service", "hermes-hands").put("protocol_version", PROTOCOL_VERSION)
            .put("min_companion", MIN_COMPANION_VERSION_CODE)
            .also { reply -> appVersion?.let { reply.put("app_version", it) } }
            .put("always_on", st.alwaysOn).put("allow_unattended_rearm", st.allowUnattendedRearm)
            .put("battery_unrestricted", st.batteryUnrestricted)
            .put("armed", st.armed).put("consent_approved", st.consent).put("backend", st.backend)
            .put("target", st.target).put("effective_target", effectiveTarget)
            .put("expires_in_seconds", lease.remainingSeconds()).put("a11y_bound", CompanionAccessibilityService.bound)
            .put("screen_control_available", screenReady)
            .put("protected_packages", JSONArray(st.protectedPackages.sorted()))
            .put("keep_awake", keepAwakeStatus())
            .put("privacy_active", DevicePrivacy.active).put("client", st.client)
            .put("capabilities", JSONArray(CAPABILITIES))
            .put("permissions", MobilePermissions.json(context))
            .put("lanes", if (screenReady) "l0+l1" else "l0")
            .put("agent_screen", JSONObject().put("active", st.displayId > 0).put("display_id", st.displayId))
            .put("stream", streamController.statusJson())
            .put("app_install", appInstallStatus())
            .put("shizuku", JSONObject().put("installed", engine.installed).put("running", engine.running)
                .put("permission_granted", engine.permissionGranted).put("bound", engine.bound).put("message", engine.message)))
    }

    fun command(client: ClientTokens.Client, request: JSONObject): JSONObject {
        val pairingEpoch = pairingBoundary.epoch
        val privacyEpoch = DevicePrivacy.epoch.get()
        if (tokens.clients().none { it.id == client.id }) return error("unauthorized", "This client has been revoked")
        val action = request.optString("action")
        if (request.has("arguments") && request.optJSONObject("arguments") == null) return error("bad_args", "arguments must be an object")
        val args = request.optJSONObject("arguments") ?: JSONObject()
        val controller = request.optString("controller_id")
        if (!controller.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) return error("bad_args", "A controller_id is required")
        val owner = client.id + ":" + controller
        if (action == "device.status" || action == "device.agent_screen.status") return status()
        // A client can always withdraw its own access, even while control is paused for private entry or pairing.
        if (action == REVOKE_SELF) return try {
            revokeClient(client.id)
            ok(JSONObject().put("revoked", true))
        } catch (failure: Exception) { failure(failure) }
        if (action == "device.agent_screen.stop") { disarm(); return status() }
        if (action == "device.disarm") {
            if (request.has("lease_id")) try {
                val id = request.getString("lease_id")
                val last = synchronized(holderClassification) {
                    lease.release(owner, id).also { directOnlyHolders.remove(id) }
                }
                if (last) disarmControl() else {
                    streamController.stopIfOwner(leaseId = id)
                    refresh()
                }
            } catch (_: Exception) { return error("lease_mismatch", "This controller does not own the current lease") }
            else disarm()
            return status()
        }
        val holdStatusOrStop = action == "device.display.keep_awake" &&
            (args.optString("action", "status") == "status" ||
                (args.optString("action") == "set" && args.opt("enabled") == false))
        if (action in (HandsDeviceTools.STOP_ACTIONS + "device.voice.stop")) {
            disarmControl()
            return try { deviceTools.execute(action, args) {
                check(tokens.clients().any { it.id == client.id }) { "unauthorized" }
            } ?: error("unsupported_action", action) } catch (failure: Exception) { failure(failure) }
        }
        if (pairingBoundary.isProtected && !holdStatusOrStop)
            return error("pairing_active", "Remote access is paused while a client is approved on this phone")
        fun readPermit() {
            check(tokens.clients().any { it.id == client.id }) { "unauthorized" }
            check(pairingBoundary.epoch == pairingEpoch && !pairingBoundary.isProtected) { "pairing_active" }
            check(!DevicePrivacy.active && DevicePrivacy.epoch.get() == privacyEpoch) { "privacy_active" }
        }
        if (action == "device.secure_entry" && args.optString("action") in setOf("status", "cancel"))
            return try { ok(secureEntry.command(owner, args) {}) } catch (failure: Exception) { failure(failure) }
        if (DevicePrivacy.active && !holdStatusOrStop) return error("privacy_active", "Remote access is paused for private entry")
        if (action == "device.display.keep_awake") {
            if (holdStatusOrStop) return try { keepAwake(args) } catch (failure: Exception) { failure(failure) }
            if (!commands.tryLock()) return error("controller_busy", "Another action is still finishing")
            try {
                check(pairingBoundary.epoch == pairingEpoch && !pairingBoundary.isProtected) { "pairing_active" }
                val result = keepAwake(args)
                if (pairingBoundary.epoch != pairingEpoch || pairingBoundary.isProtected) {
                    standaloneDeadline = 0L
                    standaloneHold.release()
                    return error("pairing_active", "The screen hold was cancelled for local approval")
                }
                return result
            } catch (failure: Exception) { return failure(failure) }
            finally { commands.unlock() }
        }
        if (DevicePrivacy.active) return error("privacy_active", "Remote access is paused for private entry")
        if (action == "device.permissions") return ok(MobilePermissions.json(context))
        if (action in HandsNotifications.META_ACTIONS && notifications.isPassiveAllowed(client.id, action, args)) return try {
            val version = notifications.state.value.consentVersion
            val result = notifications.command(client.id, action, args, ::readPermit)
            readPermit()
            check(notifications.state.value.consentVersion == version) { "notification_scope_changed" }
            result ?: error("unsupported_action", action)
        } catch (failure: Exception) { failure(failure) }
        if (action in RECORDER_ACTIONS) return error("recorder_disabled", "Hands recorder is disabled in this build.")
        if (action in HandsDeviceTools.META_ACTIONS) return try {
            (deviceTools.execute(action, args, ::readPermit) ?: error("unsupported_action", action)).also { reply ->
                if (action == "device.accessibility.status" && reply.optBoolean("ok")) {
                    reply.getJSONObject("result").put("screen_control_available", screenReady()).put("armed", lease.active())
                }
            }
        } catch (failure: Exception) { failure(failure) }
        if (action in PASSIVE_ACTIONS) return try {
            val result = directCommand(action, args)
            readPermit(); result
        } catch (failure: Exception) { failure(failure) }
        if (action == "device.arm") {
            if (!commands.tryLock()) return error("controller_busy", "Another action is still running")
            var acquired: ControlLease.Lease? = null
            try {
            val selected = state.value
            armSelectionMismatch(args, selected.target, selected.backend)?.let { return it }
            if (approvedPermissions != null && approvedPermissions != MobilePermissions.signature(context)) {
                disarmControl(); error("permissions_changed")
            }
            val starting = !lease.active()
            val shouldHoldPhysical = starting && (selected.target == "primary" || (selected.target == "auto" && isScreenOn() && !isLocked()))
            if (shouldHoldPhysical) runCatching { physicalHold.beginSession() }
            // It is direct-only while binding: the service monitor must not treat a
            // transient missing accessibility connection as loss of an L1 session.
            acquired = synchronized(holderClassification) {
                check(state.value.serving) { "service_unavailable" }
                if (!lease.approved()) {
                    check(selected.allowUnattendedRearm) { "local_consent_required" }
                    approvedPermissions = MobilePermissions.signature(context)
                    lease.approve()
                }
                if (selected.allowUnattendedRearm && lease.active()) {
                    runCatching { lease.acquire(owner, args.optInt("duration_seconds", 3600)) }
                        .getOrElse {
                            lease.revoke()
                            lease.approve()
                            lease.acquire(owner, args.optInt("duration_seconds", 3600))
                        }
                } else {
                    lease.acquire(owner, args.optInt("duration_seconds", 3600))
                }.also { directOnlyHolders.add(it.id) }
            }
            if (shouldHoldPhysical) runCatching { physicalHold.renew((lease.remainingSeconds() * 1000).coerceAtLeast(1)) }
            val engine = shizuku.status.value
            if (AccessibilityArmPolicy.shouldRecover(args.optBoolean("direct_only", false), state.value.target,
                    state.value.backend, engine.bound && engine.running && engine.permissionGranted,
                    CompanionAccessibilityService.bound, CompanionAccessibilityService.explicitlyOff(context),
                    CompanionAccessibilityService.canWriteSecureSettings(context))) {
                val candidate = acquired
                val hadComponent = CompanionAccessibilityService.listed(context) == true
                val toggle = AccessibilitySettingsToggle.forContext(context)
                fun armPermit() {
                    lease.require(owner, candidate.id)
                    check(lease.currentEpoch() == candidate.epoch && tokens.clients().any { it.id == client.id }) { "disarmed" }
                    check(pairingBoundary.epoch == pairingEpoch && !pairingBoundary.isProtected) { "pairing_active" }
                    check(!DevicePrivacy.active && DevicePrivacy.epoch.get() == privacyEpoch) { "privacy_active" }
                    check(!CompanionAccessibilityService.explicitlyOff(context)) { "accessibility_disabled" }
                    if (approvedPermissions != MobilePermissions.signature(context)) { disarmControl(); error("permissions_changed") }
                }
                try {
                    val requested = toggle.setEnabled(true, ::armPermit)
                    armPermit()
                    if (requested) {
                        val deadline = SystemClock.elapsedRealtime() + 5_000
                        // Let a normal asynchronous bind settle first. Android can keep a
                        // crashed service listed forever; re-list only our component if it
                        // remains disconnected, with the same permit checks around each write.
                        val rebindAfter = SystemClock.elapsedRealtime() + 1_500
                        if (hadComponent) {
                            while (!CompanionAccessibilityService.bound && SystemClock.elapsedRealtime() < rebindAfter) {
                                armPermit(); Thread.sleep(50)
                            }
                            armPermit()
                            if (!CompanionAccessibilityService.bound) {
                                toggle.rebindListed(::armPermit)
                                armPermit()
                            }
                        }
                        while (!CompanionAccessibilityService.bound && SystemClock.elapsedRealtime() < deadline) {
                            armPermit(); Thread.sleep(50)
                        }
                        armPermit()
                    }
                } catch (failure: Exception) {
                    if (!hadComponent && !toggle.setEnabled(false)) {
                        CompanionAccessibilityService.setExplicitlyOff(context, true)
                        CompanionAccessibilityService.requestOff(context)
                    }
                    throw failure
                }
            }
            if (starting) {
                if (shizuku.status.value.let { it.running && it.permissionGranted && !it.bound }) {
                    runCatching { shizuku.connect(waitMs = 1000) }
                }
                if (shizuku.status.value.bound) {
                    val nextSession = shizuku.beginSession()
                    lease.require(owner, acquired.id)
                    privilegedSession = nextSession

                    // Auto-start virtual display if targeting agent or in auto mode while locked/screen-off
                    val km = context.getSystemService(KeyguardManager::class.java)
                    val locked = km?.isKeyguardLocked == true
                    val pm = context.getSystemService(android.os.PowerManager::class.java)
                    val screenOn = pm?.isInteractive == true
                    val shouldStartAgentScreen = (selected.target == "agent" || (selected.target == "auto" && (locked || !screenOn))) && state.value.displayId <= 0 && screenHost != null
                    if (shouldStartAgentScreen) {
                        runCatching {
                            val id = screenHost?.start(720, 1280, 240) ?: 0
                            if (id > 0) screenOpened(id)
                        }
                    }
                }
            }
            if (!args.optBoolean("direct_only", false) && screenReady()) directOnlyHolders.remove(acquired.id)
            activeClientId = client.id
            controllerLabel = client.label
            observation = null
            refresh("You can stop control at any time here or from the notification.")
            check(pairingBoundary.epoch == pairingEpoch && !pairingBoundary.isProtected) { "pairing_active" }
            lease.require(owner, acquired.id)
            check(tokens.clients().any { it.id == client.id }) { "unauthorized" }
            return status().also { it.getJSONObject("result").put("lease_id", acquired.id)
                .put("lanes", if (acquired.id in directOnlyHolders) "l0" else it.getJSONObject("result").getString("lanes"))
                .put("idle_timeout_seconds", ((acquired.deadline - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0)) }
            } catch (failure: Exception) {
                acquired?.let { holder -> runCatching {
                    val last = synchronized(holderClassification) {
                        lease.release(owner, holder.id).also { directOnlyHolders.remove(holder.id) }
                    }
                    if (last) disarmControl()
                } }
                return failure(failure)
            } finally { commands.unlock() }
        }
        if (action == "device.arm.renew") return try {
            lease.renew(owner, request.getString("lease_id"), args.optInt("duration_seconds", 3600))
            check(pairingBoundary.epoch == pairingEpoch && !pairingBoundary.isProtected) { "pairing_active" }
            check(tokens.clients().any { it.id == client.id }) { "unauthorized" }
            status()
        } catch (failure: Exception) { failure(failure) }
        if (!commands.tryLock()) return error("controller_busy", "Another action is still running")
        try {
            val permit = lease.require(owner, request.optString("lease_id"))
            fun executionPermit(allowPrivate: Boolean = false) {
                lease.require(owner, request.optString("lease_id"))
                check(lease.currentEpoch() == permit.epoch && tokens.clients().any { it.id == client.id }) { "disarmed" }
                check(pairingBoundary.epoch == pairingEpoch && !pairingBoundary.isProtected) { "pairing_active" }
                if (!allowPrivate) check(!DevicePrivacy.active && DevicePrivacy.epoch.get() == privacyEpoch) { "privacy_active" }
                if (approvedPermissions != MobilePermissions.signature(context)) { disarmControl(); error("permissions_changed") }
            }
            executionPermit()
            val permissionRequest = LOCAL_PERMISSION_REQUESTS[action]?.takeUnless {
                action == "device.accessibility.enable" && CompanionAccessibilityService.canWriteSecureSettings(context)
            } ?: if (action == "device.settings.open")
                LOCAL_PERMISSION_PAGES[args.optString("page").trim().lowercase()] else null
            if (permissionRequest != null) {
                if (action == "device.settings.open" && state.value.target == "agent" && args.opt("allow_primary_handoff") != true)
                    return error("primary_handoff_required", "This permission setup opens Hands on the physical phone. Explicitly allow a primary handoff first.")
                disarmControl()
                context.startActivity(android.content.Intent(context, MainActivity::class.java)
                    .putExtra("hands_page", "access").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                return ok(JSONObject().put("requested", true).put("local_approval_required", true)
                    .put("permission", permissionRequest).put("armed", false))
            }
            if ((action in SCREEN_ACTIONS || action == "device.agent_screen.start" || action == "device.secure_entry") && permit.id in directOnlyHolders)
                return error("a11y_unavailable", "This holder is approved for direct APIs only; screen control is disabled")
            // Token revocation, expiry and DISARM are rechecked before publishing any result.
            check(tokens.clients().any { it.id == client.id }) { "unauthorized" }
            val notificationVersion = notifications.state.value.consentVersion
            val result = when {
                action == "device.agent_screen.start" -> {
                    check(state.value.target in setOf("agent", "auto")) { "target_mismatch" }
                    val width = args.optInt("width", 720); val height = args.optInt("height", 1280); val density = args.optInt("density", 240)
                    require(width in 320..1600 && height in 320..2400 && density in 120..480 && width.toLong() * height <= 2_560_000)
                    if (shizuku.status.value.bound) {
                        runCatching { privilegedSession = shizuku.beginSession() }
                    }
                    val id = checkNotNull(screenHost) { "service_unavailable" }.start(width, height, density)
                    screenOpened(id)
                    ok(JSONObject().put("display_id", id).put("width", width).put("height", height).put("density", density)
                        .put("target", "agent").put("active", true).put("available", true))
                }
                action == "device.agent_screen.stop" -> { disarm(); return status() }
                action == "device.stream.start" -> ok(streamController.prepare(client.id, controller, permit.id, args))
                action == "device.stream.stop" -> { streamController.stop(); ok(streamController.statusJson()) }
                action == "device.gates.set" -> ok(HandsGates.set(context, this, client.id, args))
                action == "device.shell.exec" -> {
                    check(shizuku.status.value.bound) { "shizuku_unavailable" }
                    val cmd = args.optString("command")
                    require(cmd.isNotBlank()) { "bad_args" }
                    shizuku.execute("device.shell.exec", args, 0)
                }
                action == "device.apps.install" -> executeAppInstall(client, args) { executionPermit() }
                action == "device.apps.uninstall" -> runPackageAction(
                    action, args, { shizuku.status.value.bound }, { shizuku.packageGuardCapable() },
                    { checked -> shizuku.execute(action, checked, 0) },
                    { checked -> checkNotNull(deviceTools.execute(action, checked) { executionPermit() }) })
                action == "device.secure_entry" -> ok(secureEntry.command(owner, args) { executionPermit(allowPrivate = true) })
                action in HandsNotifications.ACTIONS -> checkNotNull(notifications.command(client.id, action, args) { executionPermit() })
                action in RECORDER_ACTIONS -> error("recorder_disabled", "Hands recorder is disabled in this build.")
                action in HandsSecureSettingsTools.ACTIONS -> checkNotNull(secureSettingsTools.execute(action, args) { executionPermit() })
                action in HandsDeviceTools.ACTIONS -> checkNotNull(deviceTools.execute(action, args) { executionPermit() })
                action in HandsConnectivityTools.ACTIONS -> ok(checkNotNull(connectivityTools.execute(action, args) { executionPermit() }))
                action in HandsPimTelephonyTools.ACTIONS -> ok(checkNotNull(pimTelephonyTools.execute(action, args, client.id) { executionPermit() }))
                action in HandsPackageIntentTools.ACTIONS -> ok(checkNotNull(packageIntentTools.execute(action, args) { executionPermit() }))
                action in HandsCameraOcrTools.ACTIONS -> ok(checkNotNull(cameraOcrTools.execute(action, args) { executionPermit() }))
                action in HandsEventEngine.ACTIONS -> ok(checkNotNull(eventEngine.execute(action, client.id, args) { executionPermit() }))
                action in SCREEN_ACTIONS -> screenCommand(action, args) { executionPermit() }
                else -> directCommand(action, args)
            }
            if (state.value.target == "agent" && result.optJSONObject("error")?.optString("code") in setOf("invalid_display", "agent_screen_unavailable", "shizuku_unavailable")) {
                disarmControl()
                return result
            }
            lease.require(owner, request.optString("lease_id"))
            check(lease.currentEpoch() == permit.epoch && pairingBoundary.epoch == pairingEpoch &&
                !pairingBoundary.isProtected && tokens.clients().any { it.id == client.id }) { "disarmed" }
            if (action != "device.secure_entry") readPermit()
            if (action in HandsNotifications.ACTIONS) {
                val expectedVersion = if (result.optBoolean("ok"))
                    result.optJSONObject("result")?.optLong("consent_version", notificationVersion) ?: notificationVersion
                    else notificationVersion
                check(notifications.state.value.consentVersion == expectedVersion) { "notification_scope_changed" }
            }
            refresh()
            return result
        } catch (failure: Exception) { return failure(failure) }
        finally { commands.unlock() }
    }

    internal fun pauseForPrivateEntry() {
        streamController.stop()
        observation = null
        privilegedSession = 0L
        shizuku.cancelAsync()
        notifications.refresh()
        message("Private entry active. Remote access is paused until you finish on this phone.")
    }

    internal fun capturePrivateTarget(pkg: String, ref: String, snapshotId: String): PrivateFieldTarget {
        check(!DeviceLanePolicy.isProtected(pkg, state.value.protectedPackages + context.packageName)) { "protected_package" }
        val st = state.value
        val display = if (st.target == "agent") st.displayId.takeIf { it > 0 } ?: error("agent_screen_unavailable") else 0
        val privileged = display != 0 || st.backend == "shizuku" || (st.backend == "hybrid" && !accessibilityReady())
        if (privileged) {
            val handle = shizuku.captureSecureTarget(display, ref, snapshotId, pkg, privilegedSession)
            return object : PrivateFieldTarget {
                override fun fill(value: String) = shizuku.fillSecureTarget(handle, value)
                override fun close() { cleanup.launch { runCatching { shizuku.releaseSecureTarget(handle) } } }
            }
        }
        check(accessibilityReady()) { "a11y_unavailable" }
        val captured = CompanionAccessibilityService.instance?.captureSecureTarget(ref, pkg, snapshotId) ?: error("stale_ref")
        if (!accessibilityReady()) { captured.close(); error("a11y_unavailable") }
        return object : PrivateFieldTarget {
            private var invalidated = false
            override fun fill(value: String): Boolean {
                if (invalidated || !accessibilityReady()) { invalidated = true; return false }
                val filled = captured.fill(value)
                if (!accessibilityReady()) invalidated = true
                // A successful platform fill may not be retried after a later OFF.
                return filled
            }
            override fun close() = captured.close()
        }
    }

    private fun screenCommand(action: String, args: JSONObject, checkAllowed: () -> Unit): JSONObject {
        if (action in HandsUiMacros.ACTIONS) {
            checkAllowed()
            val macroResult = HandsUiMacros.execute(
                action = action,
                args = args,
                checkAllowed = checkAllowed,
                snapshotFn = {
                    val snap = screenCommand("device.snapshot", args, checkAllowed)
                    if (!snap.optBoolean("ok")) {
                        val code = snap.optJSONObject("error")?.optString("code").takeIf { !it.isNullOrBlank() } ?: "observation_unavailable"
                        throw IllegalStateException(code)
                    }
                    snap.getJSONObject("result")
                },
                actionFn = { subAct, subArgs ->
                    val sub = if (subAct == "device.clipboard.set") directCommand(subAct, subArgs)
                    else screenCommand(subAct, subArgs, checkAllowed)
                    if (!sub.optBoolean("ok")) {
                        val code = sub.optJSONObject("error")?.optString("code").takeIf { !it.isNullOrBlank() } ?: "action_failed"
                        throw IllegalStateException(code)
                    }
                    sub.optJSONObject("result") ?: JSONObject()
                },
            )
            return ok(macroResult)
        }
        val st = state.value
        val km = context.getSystemService(KeyguardManager::class.java)
        val locked = km?.isKeyguardLocked == true
        val pm = context.getSystemService(android.os.PowerManager::class.java)
        val screenOn = pm?.isInteractive == true

        // Effective target: action arg overrides, otherwise fallback to runtime setting
        val requestedTarget = args.optString("target").takeIf { it in setOf("primary", "agent", "auto") } ?: st.target
        val agent = when (requestedTarget) {
            "agent" -> true
            "primary" -> false
            "auto" -> (locked || !screenOn || !accessibilityReady()) && (st.backend != "accessibility" && shizuku.status.value.bound)
            else -> st.target == "agent"
        }

        // Auto-start virtual display if targeting agent and not yet running
        var effectiveDisplayId = st.displayId
        if (agent && effectiveDisplayId <= 0 && screenHost != null) {
            if (!shizuku.status.value.bound && shizuku.status.value.running && shizuku.status.value.permissionGranted) {
                runCatching { shizuku.connect(waitMs = 1000) }
            }
            if (shizuku.status.value.bound) {
                runCatching {
                    privilegedSession = shizuku.beginSession()
                    val width = args.optInt("width", 720)
                    val height = args.optInt("height", 1280)
                    val density = args.optInt("density", 240)
                    val id = screenHost?.start(width, height, density) ?: 0
                    if (id > 0) {
                        screenOpened(id)
                        effectiveDisplayId = id
                    }
                }
            }
        }

        val display = if (agent) effectiveDisplayId.takeIf { it > 0 } ?: throw IllegalStateException("agent_screen_unavailable") else 0
        if (display == 0 && (locked || !screenOn) && action != "device.display.move_task") {
            throw IllegalStateException(if (locked) "screen_locked" else "screen_off")
        }
        val privileged = agent || st.backend == "shizuku" || (st.backend == "hybrid" && !accessibilityReady()) || action == "device.display.move_task"
        val targetPkg = args.optString("package")
        val protected = st.protectedPackages + context.packageName
        check(!DeviceLanePolicy.isProtected(targetPkg, protected)) { "protected_package" }
        // Opening an app by name is a launch like any other: never Settings, an installer or a permission screen.
        if (action == "device.open_app") guardPackageAction(action, args, false) { true }
        if (privileged) {
            if (!shizuku.status.value.bound && shizuku.status.value.running && shizuku.status.value.permissionGranted) {
                runCatching { shizuku.connect(waitMs = 1000) }
            }
            check(shizuku.status.value.bound) { "shizuku_unavailable" }
            if (privilegedSession == 0L) privilegedSession = shizuku.beginSession()
            val foreground = shizuku.foregroundPackage(display)
            if (action !in setOf("device.open_app", "device.apps", "device.snapshot", "device.screenshot", "device.display.move_task")) {
                check(!foreground.isNullOrBlank()) { "screen_unavailable" }
            }
            if (!foreground.isNullOrBlank()) {
                check(!DeviceLanePolicy.isProtected(foreground, protected)) { "protected_package" }
            }
            checkAllowed()
            val session = privilegedSession
            check(session > 0L) { "disarmed" }
            return shizuku.execute(action, JSONObject(args.toString()).put("_hands_session", session), display).also { reply ->
                if (reply.optBoolean("ok") && action in setOf("device.open_app", "device.display.move_task")) {
                    streamController.bumpDisplayGeneration()
                }
            }
        }
        check(!agent) { "target_mismatch" }
        fun accessibilityPermit() { checkAllowed(); check(accessibilityReady()) { "a11y_unavailable" } }
        accessibilityPermit()
        val service = checkNotNull(CompanionAccessibilityService.instance) { "a11y_unavailable" }
        val hasRef = args.optString("ref").isNotBlank() || args.optString("from_ref").isNotBlank() || args.optString("to_ref").isNotBlank()
        val current = if (!hasRef && action !in setOf("device.open_app", "device.apps", "device.screenshot")) service.snapshot() else null
        if (current != null) check(!DeviceLanePolicy.isProtected(current.app, protected)) { "protected_package" }
        fun snapshot(fresh: Boolean = false): JSONObject {
            accessibilityPermit()
            val view = if (fresh) service.snapshot() else current ?: service.snapshot()
            accessibilityPermit()
            check(!DeviceLanePolicy.isProtected(view.app, protected)) { "protected_package" }
            observation = view
            val (w, h) = service.displaySize()
            return JSONObject().put("app", view.app).put("size", JSONObject().put("w", w).put("h", h))
                .put("nodes", JSONArray(view.nodes.map { node ->
                    JSONObject()
                        .put("ref", node.ref)
                        .put("role", node.role)
                        .put("text", node.text)
                        .put("content_desc", node.contentDesc)
                        .put("description", node.contentDesc)
                        .put("resource_id", node.resourceId)
                        .put("hint", node.hint)
                        .put("clickable", node.clickable)
                        .put("long_clickable", node.longClickable)
                        .put("checkable", node.checkable)
                        .put("checked", node.checked)
                        .put("selected", node.selected)
                        .put("editable", node.editable)
                        .put("enabled", node.enabled)
                        .put("focused", node.focused)
                        .put("scrollable", node.scrollable)
                        .put("password", node.password)
                        .put("bounds", JSONArray(node.bounds))
                }))
                .put("captured_at_ms", view.capturedAtMs).put("generation", view.generation).put("window_id", view.windowId)
                .put("snapshot_id", view.snapshotId).put("display_id", 0)
        }
        fun node(ref: String): app.hermes.companion.model.SnapshotNode {
            val old = checkNotNull(observation) { "stale_ref" }
            check(!DeviceLanePolicy.isProtected(old.app, protected)) { "protected_package" }
            check(args.optString("snapshot_id") == old.snapshotId && service.validateObservation(old.windowId, old.generation)) { "stale_ref" }
            return checkNotNull(old.nodes.find { it.ref == ref.removePrefix("@") }) { "stale_ref" }
        }
        fun center(ref: String): Pair<Float, Float> = node(ref).bounds.let { b -> (b[0] + b[2]) / 2f to (b[1] + b[3]) / 2f }
        if (action == "device.snapshot") return ok(snapshot())
        if (action == "device.screenshot") {
            accessibilityPermit()
            observation = null
            val shot = checkNotNull(service.screenshotPng(args.optInt("max_edge", 1080).coerceIn(64, 1080))) { "screen_unavailable" }
            accessibilityPermit()
            check(!DeviceLanePolicy.isProtected(shot.app, protected)) { "protected_package" }
            val (w, h) = service.displaySize()
            return ok(JSONObject().put("mime", "image/png").put("png_b64", Base64.encodeToString(shot.bytes, Base64.NO_WRAP))
                .put("w", shot.width).put("h", shot.height).put("app", shot.app).put("display_id", 0)
                .put("window_bounds", JSONArray(shot.bounds)).put("coordinate_space", shot.coordinateSpace)
                .put("screen_size", JSONObject().put("w", w).put("h", h)))
        }
        if (action == "device.apps") {
            accessibilityPermit()
            val apps = service.apps().map { (pkg, label) -> JSONObject().put("package", pkg).put("label", label) }
            accessibilityPermit()
            return ok(JSONObject().put("apps", JSONArray(apps)))
        }
        accessibilityPermit()
        val success = when (action) {
            "device.click" -> {
                val ref = args.optString("ref")
                if (ref.isNotBlank()) {
                    service.click(node(ref))
                } else {
                    val (w, h) = service.displaySize()
                    val x = coordinate(args, "x", w); val y = coordinate(args, "y", h)
                    service.clickAt(x, y)
                }
            }
            "device.long_press" -> {
                val duration = args.optLong("duration_ms", 650L).coerceIn(400L, 5000L)
                val ref = args.optString("ref")
                if (ref.isNotBlank()) {
                    service.longClick(node(ref), duration)
                } else {
                    val (w, h) = service.displaySize()
                    val x = coordinate(args, "x", w); val y = coordinate(args, "y", h)
                    service.longClickAt(x, y, duration)
                }
            }
            "device.double_tap" -> {
                val ref = args.optString("ref")
                if (ref.isNotBlank()) {
                    service.doubleTap(node(ref))
                } else {
                    val (w, h) = service.displaySize()
                    val x = coordinate(args, "x", w); val y = coordinate(args, "y", h)
                    service.doubleTapAt(x, y)
                }
            }
            "device.pinch" -> {
                val (w, h) = service.displaySize()
                val c = when {
                    args.has("ref") -> center(args.getString("ref"))
                    args.has("x") && args.has("y") -> coordinate(args, "x", w) to coordinate(args, "y", h)
                    else -> (w / 2f) to (h / 2f)
                }
                val scale = args.optDouble("scale", 1.5)
                require(scale.isFinite() && scale > 0.0 && scale <= 10.0)
                val duration = args.optLong("duration_ms", 350L).coerceIn(50L, 2000L)
                val minEdge = minOf(w, h).toFloat()
                val startR = if (scale >= 1.0) minEdge * 0.08f else minEdge * 0.32f
                val endR = (startR * scale.toFloat()).coerceIn(16f, minEdge * 0.45f)
                service.pinch(c.first, c.second, startR, endR, duration)
            }
            "device.swipe" -> {
                val (w, h) = service.displaySize()
                val from = if (args.has("from_ref")) center(args.getString("from_ref")) else if (args.has("dx") || args.has("dy")) w / 2f to h / 2f
                    else coordinate(args, "x1", w) to coordinate(args, "y1", h)
                val to = if (args.has("to_ref")) center(args.getString("to_ref")) else if (args.has("dx") || args.has("dy"))
                    (from.first + args.optDouble("dx", 0.0).toFloat()).coerceIn(0f, w - 1f) to (from.second + args.optDouble("dy", 0.0).toFloat()).coerceIn(0f, h - 1f)
                    else coordinate(args, "x2", w) to coordinate(args, "y2", h)
                require(listOf(from.first, from.second, to.first, to.second).all { it.isFinite() })
                service.swipe(SwipeSpec(from.first, from.second, to.first, to.second, args.optLong("duration_ms", 300).also { require(it in 50..2000) }))
            }
            "device.scroll" -> {
                val (w, h) = service.displaySize()
                val center = if (args.has("ref")) center(args.getString("ref")) else w / 2f to h / 2f
                val cx = center.first; val cy = center.second
                val dx = w * .2f; val dy = h * .2f
                val points = when (args.getString("direction")) {
                    "down" -> listOf(cx, cy + dy, cx, cy - dy)
                    "up" -> listOf(cx, cy - dy, cx, cy + dy)
                    "left" -> listOf(cx - dx, cy, cx + dx, cy)
                    "right" -> listOf(cx + dx, cy, cx - dx, cy)
                    else -> throw IllegalArgumentException("invalid_direction")
                }
                service.swipe(SwipeSpec(points[0].coerceIn(0f, w - 1f), points[1].coerceIn(0f, h - 1f), points[2].coerceIn(0f, w - 1f), points[3].coerceIn(0f, h - 1f), 350))
            }
            "device.type" -> {
                val text = args.optString("text", "")
                val submit = args.optBoolean("submit", false)
                val ref = args.optString("ref")
                if (ref.isNotBlank()) {
                    if (!service.click(node(ref))) return error("action_failed", "Android did not focus the referenced input")
                    Thread.sleep(60L)
                }
                val typed = if (text.isNotEmpty()) {
                    require(text.length <= 16000)
                    service.type(text)
                } else true
                if (typed && submit) {
                    Thread.sleep(60L)
                    service.submitFocused()
                } else typed
            }
            "device.press" -> service.press(args.getString("key"))
            "device.open_app" -> service.openApp(targetPkg.also { require(it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) })
            "device.touch" -> return error("shizuku_required", "Stateful multi-display touch control requires the Shizuku backend")
            else -> false
        }
        accessibilityPermit()
        observation = null
        if (!success) return error("action_failed", "Android did not complete the requested action")
        if (action == "device.open_app") streamController.bumpDisplayGeneration()
        return ok().also { reply ->
            runCatching { reply.getJSONObject("result").put("snapshot", snapshot(fresh = true)) }
                .onFailure { reply.getJSONObject("result").put("observation", JSONObject().put("ok", false).put("error", JSONObject().put("code", "observation_unavailable"))) }
        }
    }

    private fun directCommand(action: String, args: JSONObject): JSONObject {
        val value: JSONObject = when (action) {
            "device.device.info" -> JSONObject(DirectToolbox.deviceInfo(context))
            "device.audio.volume.get" -> JSONObject().put("streams", JSONArray(DirectToolbox.audioVolumeGet(context, args.string("stream"))))
            "device.audio.volume.set" -> JSONObject(checkNotNull(DirectToolbox.audioVolumeSet(context, args.getString("stream"), args.int("level"), args.int("step"))) { "invalid_stream" })
            "device.audio.ringer" -> JSONObject().put("mode", args.string("mode")?.let { DirectToolbox.ringerSet(context, it) } ?: DirectToolbox.ringerGet(context))
            "device.media.sessions" -> JSONObject().put("sessions", JSONArray(DirectToolbox.mediaSessions(context)))
            "device.media.now_playing" -> JSONObject(checkNotNull(DirectToolbox.mediaNowPlaying(context, args.getString("session_id"))) { "no_session" })
            "device.media.control" -> JSONObject(DirectToolbox.mediaControl(context, args.getString("session_id"), args.getString("action"), args.long("position_ms")))
            "device.clipboard.set" -> JSONObject().put("written", DirectToolbox.clipboardSet(context, args.getString("text")))
            "device.clipboard.get" -> when (val clip = DirectToolbox.clipboardGet(context)) {
                is DirectToolbox.ClipRead.Text -> JSONObject().put("text", clip.text).put("source", "direct")
                is DirectToolbox.ClipRead.Empty -> JSONObject().put("text", "").put("source", "direct")
                is DirectToolbox.ClipRead.NotText -> return error("clipboard_not_text", "The clipboard does not contain text")
                is DirectToolbox.ClipRead.Blocked -> {
                    val shizukuClip = if (shizuku.status.value.bound) {
                        runCatching { shizuku.execute("device.clipboard.get", args, 0) }
                            .getOrNull()
                            ?.takeIf { it.optBoolean("ok") }
                            ?.optJSONObject("result")
                    } else null
                    shizukuClip ?: ClipboardOverlayProbe.tryRead(context)?.let { overlay ->
                        JSONObject()
                            .put("text", overlay.text)
                            .put("has_text", overlay.hasText)
                            .put("has_clip", overlay.hasClip)
                            .put("source", "overlay_probe")
                    } ?: return error("clipboard_read_blocked", "Android blocked background clipboard read; connect Shizuku or grant Display over other apps")
                }
            }
            "device.notifications.nls" -> JSONObject(DirectToolbox.nlsStatus(context))
            "device.display.brightness.get" -> JSONObject(DisplayToolbox.brightnessGet(context))
            "device.display.brightness.set" -> JSONObject(DisplayToolbox.brightnessSet(context, args.int("level"), if (args.has("auto")) args.getBoolean("auto") else null))
            "device.power.battery", "device.battery" -> JSONObject(SystemToolbox.battery(context))
            "device.power.state" -> JSONObject(SystemToolbox.powerState(context))
            "device.power.thermal", "device.thermal" -> JSONObject(SystemToolbox.thermal(context))
            "device.telemetry" -> HandsTelemetry.collect(context, this, args.optBoolean("include_media", true), args.optBoolean("include_notifications", true))
            "device.gates.get" -> HandsGates.get(context, this)
            "device.apps.install_history" -> {
                val limit = args.optInt("limit", 20).coerceIn(1, HandsInstallHistory.DEFAULT_MAX_ENTRIES)
                val items = installHistory.toJsonArray(limit)
                JSONObject().put("history", items).put("count", items.length())
            }
            "device.stream.status" -> streamController.statusJson()
            "device.power.wake" -> {
                val pm = context.getSystemService(android.os.PowerManager::class.java)
                val wl = pm?.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or android.os.PowerManager.ON_AFTER_RELEASE, "hands:wake")
                runCatching { wl?.acquire(3000) }
                if (shizuku.status.value.bound) {
                    runCatching { shizuku.execute("device.power.wake", args, 0) }
                }
                JSONObject().put("screen_on", true)
            }
            "device.keyguard.dismiss" -> {
                if (shizuku.status.value.bound) {
                    val res = shizuku.execute("device.keyguard.dismiss", args, 0)
                    if (res.optBoolean("ok")) {
                        res.optJSONObject("result") ?: JSONObject().put("dismissed", true)
                    } else {
                        return res
                    }
                } else {
                    val km = context.getSystemService(KeyguardManager::class.java)
                    val locked = km?.isKeyguardLocked == true
                    JSONObject().put("dismissed", !locked).put("locked", locked)
                }
            }
            "device.shizuku.connect" -> {
                val status = shizuku.status.value
                if (!status.installed) return error("shizuku_not_installed", "Shizuku is not installed on this device")
                if (!status.running) return error("shizuku_not_running", "Shizuku server is not running. Start it using Wireless Debugging or adb")
                if (!status.permissionGranted) return error("shizuku_permission_denied", "Hands is not authorized in Shizuku. Grant permission in Shizuku app")
                shizuku.connect(waitMs = 1500)
                val updated = shizuku.status.value
                JSONObject()
                    .put("connected", updated.bound)
                    .put("bound", updated.bound)
                    .put("running", updated.running)
                    .put("permission_granted", updated.permissionGranted)
                    .put("message", updated.message)
            }
            "device.wait" -> { val ms = args.optLong("ms", 250); require(ms in 0..5000); Thread.sleep(ms); JSONObject().put("ms", ms) }
            else -> return error("unsupported_action", "This Hands version does not expose $action; no fallback was performed")
        }
        return ok(value)
    }

    private fun executeAppInstall(
        client: ClientTokens.Client,
        args: JSONObject,
        requirePermit: () -> Unit,
    ): JSONObject {
        val sourceHint = args.optString("source").trim().lowercase()
        val fdroidPkg = args.optString("fdroid_package").trim().ifEmpty {
            if (sourceHint == "fdroid") args.optString("package").trim() else ""
        }
        val githubRepo = args.optString("github_repo").trim()
        val uploadIds = collectStringList(args, "upload_id", "upload_ids")
        val rawPaths = collectStringList(args, "path", "paths")
        val rawUrls = collectStringList(args, "url", "urls")
        val pkgArg = args.optString("package").trim()
        val effectiveSource = when {
            uploadIds.isNotEmpty() -> "upload"
            fdroidPkg.isNotEmpty() -> "fdroid"
            githubRepo.isNotEmpty() -> "github"
            rawUrls.isNotEmpty() -> "url"
            rawPaths.isNotEmpty() -> "path"
            pkgArg.isNotEmpty() -> "play_store"
            else -> sourceHint.ifEmpty { "unknown" }
        }

        var failedResponse: JSONObject? = null
        val response: JSONObject? = try {
            dispatchAppInstall(
                args = args,
                fdroidPkg = fdroidPkg,
                githubRepo = githubRepo,
                uploadIds = uploadIds,
                rawPaths = rawPaths,
                rawUrls = rawUrls,
                pkgArg = pkgArg,
                effectiveSource = effectiveSource,
                requirePermit = requirePermit,
            )
        } catch (t: Exception) {
            val err = failure(t)
            val errObj = err.optJSONObject("error")
            installHistory.record(
                InstallHistoryEntry(
                    timestampMs = wallClock(),
                    packageName = pkgArg.ifBlank { fdroidPkg.ifBlank { githubRepo } },
                    source = effectiveSource,
                    mode = if (shizuku.status.value.bound) "shizuku_session" else "package_installer",
                    clientLabel = client.label,
                    success = false,
                    silent = false,
                    errorCode = errObj?.optString("code"),
                    errorMessage = errObj?.optString("message"),
                ),
            )
            failedResponse = err
            null
        }
        if (failedResponse != null || response == null) return failedResponse ?: error("action_failed", "Install failed")

        val okFlag = response.optBoolean("ok", false)
        val resObj = response.optJSONObject("result")
        val errObj = response.optJSONObject("error")
        val pkg = resObj?.optString("package").orEmpty().ifBlank { pkgArg.ifBlank { fdroidPkg } }
        val appLabel = if (okFlag && pkg.isNotBlank()) resolveInstalledAppLabel(pkg) else ""
        if (okFlag && resObj != null && appLabel.isNotBlank() && !resObj.has("app_label")) {
            resObj.put("app_label", appLabel)
        }
        installHistory.record(
            InstallHistoryEntry(
                timestampMs = wallClock(),
                packageName = pkg,
                appLabel = appLabel,
                versionName = resObj?.optString("version_name").orEmpty(),
                versionCode = resObj?.optLong("version_code", 0L) ?: 0L,
                source = resObj?.optString("source").orEmpty().ifBlank { effectiveSource },
                mode = resObj?.optString("mode").orEmpty().ifBlank {
                    if (shizuku.status.value.bound) "shizuku_session" else "package_installer"
                },
                clientLabel = client.label,
                success = okFlag && (resObj?.optBoolean("installed", false) == true || resObj?.optBoolean("opened_store", false) == true),
                silent = resObj?.optBoolean("silent", false) == true,
                splitCount = resObj?.optInt("split_count", 0) ?: 0,
                errorCode = if (okFlag) null else errObj?.optString("code"),
                errorMessage = if (okFlag) null else errObj?.optString("message"),
            ),
        )
        return response
    }

    private fun dispatchAppInstall(
        args: JSONObject,
        fdroidPkg: String,
        githubRepo: String,
        uploadIds: List<String>,
        rawPaths: List<String>,
        rawUrls: List<String>,
        pkgArg: String,
        effectiveSource: String,
        requirePermit: () -> Unit,
    ): JSONObject {
        if (uploadIds.isNotEmpty()) {
            val uploads = appInstaller.resolveUploads(uploadIds)
            try {
                if (shizuku.status.value.bound) {
                    check(shizuku.installSessionCapable()) { "guard_unavailable" }
                    val checked = JSONObject(args.toString())
                        .put("deny_packages", JSONArray(packageDenyRules()))
                        .put("source", "upload")
                    return shizuku.installPackages(uploads, checked)
                }
                return ok(appInstaller.installViaSession(uploads.map { it.first }, args, "upload"))
            } finally {
                appInstaller.deleteUploads(uploads.map { it.first })
            }
        }
        if (fdroidPkg.isNotEmpty() || githubRepo.isNotEmpty()) {
            if (fdroidPkg.isNotEmpty()) requirePackageAllowed(fdroidPkg)
            val resolved = if (fdroidPkg.isNotEmpty()) {
                sourceResolver.resolveFdroid(
                    packageName = fdroidPkg,
                    repoUrl = args.optString("repo_url").takeIf { it.isNotBlank() },
                    versionCode = if (args.has("version_code")) args.optLong("version_code") else null,
                )
            } else {
                sourceResolver.resolveGithubRelease(
                    repo = githubRepo,
                    releaseTag = args.optString("release_tag").takeIf { it.isNotBlank() },
                    assetPattern = args.optString("asset_pattern").takeIf { it.isNotBlank() },
                )
            }
            val enriched = JSONObject(args.toString())
                .put("url", resolved.url)
                .put("source", resolved.source)
            if (!enriched.has("sha256") && !resolved.expectedSha256.isNullOrBlank()) {
                enriched.put("sha256", resolved.expectedSha256)
            }
            if (shizuku.status.value.bound) {
                check(shizuku.packageGuardCapable()) { "guard_unavailable" }
                enriched.put("deny_packages", JSONArray(packageDenyRules()))
                return shizuku.execute("device.apps.install", enriched, 0).also { reply ->
                    if (reply.optBoolean("ok")) {
                        reply.optJSONObject("result")?.put("resolved_url", resolved.url)
                    }
                }
            }
            val (sessionDir, staged) = appInstaller.preparePrivateFiles(
                localPaths = emptyList(),
                urls = listOf(resolved.url),
                uploadFiles = emptyList(),
                expectedSha256 = enriched.optString("sha256").takeIf { it.isNotBlank() },
            )
            return try {
                ok(
                    appInstaller.installViaSession(staged.map { it.first }, enriched, resolved.source)
                        .put("resolved_url", resolved.url),
                )
            } finally {
                sessionDir.deleteRecursively()
            }
        }
        if (rawPaths.isNotEmpty() || rawUrls.isNotEmpty()) {
            if (shizuku.status.value.bound) {
                return runPackageAction(
                    "device.apps.install",
                    args,
                    { shizuku.status.value.bound },
                    { shizuku.packageGuardCapable() },
                    { checked -> shizuku.execute("device.apps.install", checked, 0) },
                    { checked -> checkNotNull(deviceTools.execute("device.apps.install", checked, requirePermit)) },
                )
            }
            val (sessionDir, staged) = appInstaller.preparePrivateFiles(
                localPaths = rawPaths,
                urls = rawUrls,
                uploadFiles = emptyList(),
                expectedSha256 = args.optString("sha256").takeIf { it.isNotBlank() },
            )
            return try {
                ok(appInstaller.installViaSession(staged.map { it.first }, args, effectiveSource))
            } finally {
                sessionDir.deleteRecursively()
            }
        }
        if (pkgArg.isNotEmpty()) {
            requirePackageAllowed(pkgArg)
            if (shizuku.status.value.bound) {
                check(shizuku.packageGuardCapable()) { "guard_unavailable" }
                val checked = JSONObject(args.toString())
                    .put("deny_packages", JSONArray(packageDenyRules()))
                val st = state.value
                val disp = when (st.target) {
                    "agent" -> st.displayId.takeIf { it > 0 } ?: 0
                    "auto" -> if (st.displayId > 0 && (isLocked() || !isScreenOn() || !accessibilityReady())) st.displayId else 0
                    else -> 0
                }
                return shizuku.execute("device.apps.install", checked, disp)
            }
            return checkNotNull(deviceTools.execute("device.apps.install", args, requirePermit))
        }
        throw InstallFailure(
            "invalid_arguments",
            "Supply path, paths, url, urls, upload_id, upload_ids, fdroid_package, github_repo, or package",
        )
    }

    private fun resolveInstalledAppLabel(pkg: String): String = runCatching {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(pkg, 0)
        pm.getApplicationLabel(appInfo).toString().take(120)
    }.getOrDefault("")

    private fun collectStringList(args: JSONObject, singleKey: String, arrayKey: String): List<String> {
        val out = mutableListOf<String>()
        args.optString(singleKey).takeIf { it.isNotBlank() }?.let { out += it.trim() }
        val arr = args.optJSONArray(arrayKey)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optString(i).takeIf { it.isNotBlank() }?.let { out += it.trim() }
            }
        }
        return out
    }

    private fun failure(t: Exception): JSONObject {
        if (t is InstallFailure) return error(t.code, t.message)
        val rawMsg = t.message
        if (rawMsg?.startsWith("permission_missing:") == true) {
            val perm = rawMsg.removePrefix("permission_missing:")
            return error("permission_missing", "Grant $perm in Hands -> Access to use this feature")
        }
        val code = if (t is DeviceObservationException) t.code else when (t) {
            is SecurityException -> "permission_denied"
            is IllegalArgumentException -> if (t.message == "local_consent_required") "local_consent_required" else "bad_args"
            else -> rawMsg?.takeIf { it.matches(Regex("[a-z_]{3,50}")) } ?: "action_failed"
        }
        val message = when (code) {
            "local_consent_required" -> "Use the screen and backend selected in Hands."
            "disarmed" -> "Start the Hands service and arm a new controller lease."
            "controller_busy" -> "Another controller owns the current session"
            "agent_screen_unavailable" -> "Start the separate agent screen; actions will not fall back to the main screen"
            "screen_locked" -> "Unlock the phone before continuing"
            else -> "The operation was refused ($code). Check Hands on the phone."
        }
        return error(code, message)
    }

    internal fun isPairingProtected(): Boolean = pairingBoundary.isProtected

    internal fun verifyStreamPermit(client: ClientTokens.Client, controllerId: String, leaseId: String): Boolean {
        if (leaseId.isBlank() || tokens.clients().none { it.id == client.id } || pairingBoundary.isProtected || DevicePrivacy.active) return false
        val owner = "${client.id}:$controllerId"
        return runCatching {
            val permit = lease.require(owner, leaseId)
            permit.id !in directOnlyHolders
        }.getOrDefault(false)
    }

    internal fun effectiveStreamDisplayId(): Int {
        val st = state.value
        return when (st.target) {
            "agent" -> st.displayId.takeIf { it > 0 } ?: -1
            "primary" -> 0
            "auto" -> if (st.displayId > 0 && (isLocked() || !isScreenOn() || !accessibilityReady())) st.displayId else 0
            else -> 0
        }
    }

    internal fun isStreamDisplayLockedOrOff(): Boolean =
        effectiveStreamDisplayId() == 0 && (isLocked() || !isScreenOn())

    internal fun currentStreamForegroundPackage(): String? {
        val disp = effectiveStreamDisplayId()
        if (disp < 0) return null
        if (shizuku.status.value.bound) {
            return runCatching { shizuku.foregroundPackage(disp) }.getOrNull()
        }
        return if (disp == 0) runCatching { CompanionAccessibilityService.instance?.rootInActiveWindow?.let { root ->
            try { root.packageName?.toString() } finally { root.recycle() }
        } }.getOrNull() else null
    }

    private fun coordinate(args: JSONObject, key: String, bound: Int): Float = args.getDouble(key).also { require(it.isFinite() && it >= 0 && it < bound) }.toFloat()
    private fun isLocked() = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun isScreenOn() = context.getSystemService(android.os.PowerManager::class.java).isInteractive
    private fun keepAwakeStatus(): JSONObject = JSONObject().put("enabled", physicalHold.isHeld || standaloneHold.isHeld)
        .put("armed_hold", physicalHold.isHeld).put("standalone", standaloneHold.isHeld)
        .put("remaining_seconds", ((standaloneDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0) / 1000))
        .put("screen_on", isScreenOn()).put("screen_locked", isLocked())
    private fun keepAwake(args: JSONObject): JSONObject {
        require(args.optString("action", "status") in setOf("status", "set"))
        if (args.optString("action", "status") == "set") {
            require(args.has("enabled"))
            if (args.getBoolean("enabled")) {
                check(!isLocked() && isScreenOn()) { "screen_locked" }
                val seconds = args.optInt("duration_seconds", 3600).also { require(it in 30..7200) }
                standaloneHold.beginSession()
                standaloneDeadline = SystemClock.elapsedRealtime() + seconds * 1000L
                standaloneHold.renew(seconds * 1000L)
            } else { standaloneDeadline = 0; standaloneHold.release() }
        }
        return ok(keepAwakeStatus())
    }
    private fun JSONObject.string(key: String): String? = if (has(key)) getString(key) else null
    private fun JSONObject.int(key: String): Int? = if (has(key)) getInt(key) else null
    private fun JSONObject.long(key: String): Long? = if (has(key)) getLong(key) else null

    companion object {
        private val LOCAL_PERMISSION_REQUESTS = mapOf("device.files.enable" to "files",
            "device.notifications.nls.enable" to "notifications", "device.notifications.enable" to "notifications",
            "device.accessibility.enable" to "accessibility")
        internal val LOCAL_PERMISSION_PAGES = mapOf("accessibility" to "accessibility", "notification_listener" to "notifications",
            "dnd_access" to "dnd", "usage_access" to "usage", "write_settings" to "brightness",
            "app_details" to "app_settings", "battery_optimization" to "app_settings")
        private val SCREEN_ACTIONS = setOf(
            "device.snapshot",
            "device.screenshot",
            "device.click",
            "device.touch",
            "device.long_press",
            "device.double_tap",
            "device.pinch",
            "device.swipe",
            "device.scroll",
            "device.type",
            "device.press",
            "device.open_app",
            "device.apps",
            "device.display.move_task",
        ) + HandsUiMacros.ACTIONS
        private val PASSIVE_ACTIONS = setOf("device.display.brightness.get", "device.device.info", "device.audio.volume.get",
            "device.media.sessions", "device.media.now_playing", "device.notifications.nls", "device.power.battery", "device.battery",
            "device.power.state", "device.power.thermal", "device.thermal",
            "device.telemetry", "device.gates.get", "device.stream.status", "device.power.wake", "device.keyguard.dismiss", "device.shizuku.connect", "device.apps.install_history")
        private val RECORDER_ACTIONS = setOf(
            "device.recorder.status",
            "device.recorder.transcripts.list",
            "device.recorder.transcripts.search",
            "device.recorder.transcripts.ack",
            "device.recorder.control",
            "device.recorder.call_sync",
            "device.recorder.audio.pull",
        )
        private const val STAGED_APK_MAX_AGE_MS = 60L * 60 * 1000
        /** Wire protocol of `/v1/status` and `/v1/commands`. Bump only for a change an older Companion cannot read. */
        const val PROTOCOL_VERSION = 1
        /** Oldest Companion build (its version code) this Hands works with. Companion shows "Update Companion" below it. */
        const val MIN_COMPANION_VERSION_CODE = 1
        /** Not advertised to agents: it ends the calling client's own credential (Companion uses it on Disconnect). */
        const val REVOKE_SELF = "device.client.revoke_self"
        val CAPABILITIES = SCREEN_ACTIONS +
            HandsDeviceTools.ACTIONS +
            HandsNotifications.ACTIONS +
            RECORDER_ACTIONS +
            HandsSecureSettingsTools.ACTIONS +
            HandsConnectivityTools.ACTIONS +
            HandsPimTelephonyTools.ACTIONS +
            HandsPackageIntentTools.ACTIONS +
            HandsCameraOcrTools.ACTIONS +
            HandsEventEngine.ACTIONS +
            setOf("device.secure_entry", "device.permissions", "device.status", "device.arm", "device.arm.renew", "device.disarm",
            "device.agent_screen.start", "device.agent_screen.status", "device.agent_screen.stop", "device.device.info",
            "device.stream.status", "device.stream.start", "device.stream.stop",
            "device.audio.volume.get", "device.audio.volume.set", "device.audio.ringer", "device.media.sessions",
            "device.media.now_playing", "device.media.control", "device.clipboard.get", "device.clipboard.set",
            "device.notifications.nls", "device.display.brightness.get", "device.display.brightness.set",
            "device.power.battery", "device.battery", "device.power.state", "device.power.thermal", "device.thermal", "device.wait", "device.display.keep_awake",
            "device.telemetry", "device.gates.get", "device.gates.set", "device.shell.exec", "device.power.wake", "device.keyguard.dismiss", "device.shizuku.connect", "device.apps.install_history")
    }
}
