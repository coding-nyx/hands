package app.hermes.hands

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.ActionButton
import app.hermes.companion.design.ActionKind
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionSpace
import app.hermes.companion.design.CompanionType
import app.hermes.companion.design.PageToolbar
import app.hermes.hands.ui.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Explicit, local approval. No credentials in deep links, logs or launch extras. */
class ConnectActivity : ComponentActivity() {
    private var approvalId: String? = null
    private val runtime get() = (application as HandsApplication).runtime

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val caller = callingPackage ?: run { setResult(Activity.RESULT_CANCELED); finish(); return }
        val label = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(caller, 0)).toString() }.getOrDefault(caller)
        val trust = CallerTrust.evaluate(caller, label, CallerTrust.sameSigner(packageManager, packageName, caller))
        approvalId = savedInstanceState?.getString("local_approval_id")
        val incomingProtection = intent.getStringArrayListExtra("hands_protected_packages").orEmpty().toSet()
        setContent { HandsTheme {
            var failure by remember { mutableStateOf<String?>(null) }
            var preparing by remember { mutableStateOf(approvalId == null) }
            val currentApproval by runtime.localAuthorization.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) {
                if (approvalId == null) {
                    var prepared: String? = null
                    try {
                        approvalId = withContext(Dispatchers.IO) {
                            runtime.beginLocalAuthorization().also { prepared = it }
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        prepared?.let(runtime::endLocalAuthorization)
                        throw cancelled
                    } catch (error: Exception) {
                        prepared?.let(runtime::endLocalAuthorization)
                        failure = error.message ?: "Could not prepare local approval."
                    } finally { preparing = false }
                }
            }
            LaunchedEffect(currentApproval, preparing) {
                if (!preparing && approvalId != null && runtime.localAuthorization.value != approvalId && !isFinishing) {
                    setResult(Activity.RESULT_CANCELED)
                    finish()
                }
            }
            Column(Modifier.fillMaxSize().background(CompanionColor.Void).safeDrawingPadding()) {
                PageToolbar("Connect to Hands", "")
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = CompanionSpace.Page, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (preparing) Text("Stopping control before you decide…", style = CompanionType.Body)
                        else {
                            Text("Allow $label to connect?", style = CompanionType.TitleSmall)
                            Text("It gets its own key that you can remove at any time, and can ask for control only while Hands is running.", style = CompanionType.Body)
                            Text(caller, style = CompanionType.Meta)
                            CallerTrustLine(trust)
                            if (incomingProtection.isNotEmpty()) Text("It also adds ${incomingProtection.size} protected ${if (incomingProtection.size == 1) "app" else "apps"}. Your existing protected apps stay.", style = CompanionType.Body)
                        }
                    }
                    failure?.let { Text(it, style = CompanionType.Body.copy(color = CompanionColor.Danger)) }
                    if (!preparing) ActionButton("Allow", {
                        var issuedClientId: String? = null
                        runCatching {
                            val id = checkNotNull(approvalId) { "approval_cancelled" }
                            val (client, token) = runtime.issueLocalClient(label, id, incomingProtection, callerPackage = caller)
                            issuedClientId = client.id
                            ContextCompat.startForegroundService(this@ConnectActivity, Intent(this@ConnectActivity, HandsHostService::class.java))
                            setResult(Activity.RESULT_OK, Intent().putExtra("hands_token", token).putExtra("hands_endpoint", "http://127.0.0.1:8765"))
                            runtime.endLocalAuthorization(id)
                            finish()
                        }.onFailure {
                            issuedClientId?.let { id -> runCatching { runtime.tokens.revoke(id) } }
                            failure = it.message ?: "Could not create this connection."
                        }
                    }, kind = ActionKind.PRIMARY, enabled = approvalId != null && currentApproval == approvalId)
                    ActionButton("Cancel", { setResult(Activity.RESULT_CANCELED); finish() }, kind = ActionKind.TERTIARY)
                }
            }
        } }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        approvalId?.let { outState.putString("local_approval_id", it) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) approvalId?.let(runtime::endLocalAuthorization)
        super.onDestroy()
    }
}

/** One line under the app's package on the approval screen. Plain words; only the real, same-signed Companion is ever "Verified". */
@Composable
internal fun CallerTrustLine(trust: CallerTrust.Verdict) {
    when (trust) {
        CallerTrust.Verdict.VERIFIED_COMPANION -> Text("Verified: this is the Hermes Companion app.", style = CompanionType.Body)
        CallerTrust.Verdict.UNVERIFIED_LOOKALIKE -> Text(
            "Not verified. This app uses the Hermes name but could not be confirmed as the Hermes Companion app. Allow it only if you trust it.",
            style = CompanionType.Body.copy(color = CompanionColor.Danger))
        CallerTrust.Verdict.OTHER -> Unit
    }
}
