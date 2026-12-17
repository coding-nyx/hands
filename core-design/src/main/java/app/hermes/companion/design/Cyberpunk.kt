package app.hermes.companion.design

import android.animation.ValueAnimator
import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Decorative movement is opt-in. Android's global remove-animation setting always wins. */
object CompanionAppearance {
    private const val FILE = "companion_appearance"
    private const val MOTION = "decorative_motion"
    fun preferences(context: Context): SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    fun motionEnabled(context: Context) = preferences(context).getBoolean(MOTION, false)
    fun systemMotionEnabled(context: Context) = ValueAnimator.areAnimatorsEnabled() &&
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    fun setMotionEnabled(context: Context, enabled: Boolean) = preferences(context).edit().putBoolean(MOTION, enabled).apply()
}

val LocalCompanionMotion = staticCompositionLocalOf { false }

@Composable
internal fun rememberCompanionMotion(decorativeAllowed: Boolean): Boolean {
    val context = LocalContext.current
    var enabled by remember(decorativeAllowed) { mutableStateOf(decorativeAllowed && CompanionAppearance.motionEnabled(context) && CompanionAppearance.systemMotionEnabled(context)) }
    DisposableEffect(context, decorativeAllowed) {
        fun refresh() { enabled = decorativeAllowed && CompanionAppearance.motionEnabled(context) && CompanionAppearance.systemMotionEnabled(context) }
        val preferences = CompanionAppearance.preferences(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refresh()
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose {
            preferences.unregisterOnSharedPreferenceChangeListener(listener)
            context.contentResolver.unregisterContentObserver(observer)
        }
    }
    return enabled
}

/**
 * Whether the system allows animation at all (Android's remove-animations setting), observed live.
 * For functional motion such as a microphone level, which must not wait for the decorative opt-in.
 */
@Composable
fun rememberSystemMotion(): Boolean {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(CompanionAppearance.systemMotionEnabled(context)) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { enabled = CompanionAppearance.systemMotionEnabled(context) }
        }
        context.contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        onDispose { context.contentResolver.unregisterContentObserver(observer) }
    }
    return enabled
}

/** A chromatic terminal signature, never applied to reading text or editable content.
 * Its optional one-shot displacement settles in 160 ms, without flashes or repeated loops. */
@Composable
fun SignalSignature(modifier: Modifier = Modifier, label: String = "HERMES / COMPANION") {
    if (LocalCompanionTokens.current.brandSignature != BrandSignature.SIGNAL) {
        Text(label, modifier = modifier, style = CompanionType.Meta)
        return
    }
    val movement = LocalCompanionMotion.current
    val phase = remember { Animatable(0f) }
    LaunchedEffect(movement) {
        phase.snapTo(if (movement) 1f else 0f)
        if (movement) phase.animateTo(0f, tween(160))
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val signal = CompanionColor.Signal
        val violet = LocalCompanionTokens.current.colors.signatureAccent
        Canvas(Modifier.size(20.dp, 16.dp).clearAndSetSemantics { }) {
            val offset = phase.value * 2.dp.toPx()
            drawLine(violet, Offset(0f, size.height * .25f), Offset(size.width * .7f + offset, size.height * .25f), 2.dp.toPx())
            drawLine(signal, Offset(size.width * .3f - offset, size.height * .55f), Offset(size.width, size.height * .55f), 2.dp.toPx())
            drawLine(signal.copy(alpha = .45f), Offset(0f, size.height * .85f), Offset(size.width * .5f, size.height * .85f), 1.dp.toPx())
        }
        Text(label, style = CompanionType.MonoSmall.copy(color = CompanionColor.TextDim, fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Explicit connection/context control with a full touch target and an accessible value. */
@Composable
fun ContextControl(label: String, value: String, onClick: () -> Unit, modifier: Modifier = Modifier,
    enabled: Boolean = true, accent: Color = CompanionColor.TextDim) {
    val shape = LocalCompanionTokens.current.shapes.shape(LocalCompanionTokens.current.shapes.small)
    Column(modifier.heightIn(min = CompanionSpace.Touch).clip(shape)
        .background(CompanionColor.VoidElevated).border(1.dp, CompanionColor.LineStrong, shape)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .semantics(mergeDescendants = true) { contentDescription = "$label: $value. Change $label" }
        .padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = CompanionType.Meta)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
            Text(value, style = CompanionType.Label, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("▾", style = CompanionType.Label, color = accent, modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

/** Status always has a textual value; the colored edge is supplemental. */
@Composable
fun ProtocolStatus(label: String, value: String, modifier: Modifier = Modifier, tone: Color = CompanionColor.Signal) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
        Box(Modifier.size(3.dp, 26.dp).background(tone).clearAndSetSemantics { })
        Column(Modifier.weight(1f)) {
            Text(label, style = CompanionType.Caption)
            Text(value, style = CompanionType.Label, color = tone)
        }
    }
}

/** Shared status presentation. Classic's protocol indicator remains behind its signature token. */
@Composable
fun StatusSummary(label: String, value: String, modifier: Modifier = Modifier, tone: Color = CompanionColor.TextDim) {
    if (LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL) {
        ProtocolStatus(label, value, modifier, tone)
    } else {
        Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
            val icon = when (tone) {
                CompanionColor.Danger -> "error"
                CompanionColor.Warn -> "warning"
                CompanionColor.Success -> "check_circle"
                else -> null
            }
            if (icon != null) MaterialSymbol(icon, color = tone, filled = tone == CompanionColor.Danger)
            Column(Modifier.weight(1f)) {
                Text(label, style = CompanionType.Meta)
                Text(value, style = CompanionType.Body, color = tone)
            }
        }
    }
}
