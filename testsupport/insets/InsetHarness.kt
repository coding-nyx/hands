package app.hermes.testsupport.insets

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import app.hermes.companion.design.CompanionTheme
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.File

/**
 * System-bar and keyboard sizes a real phone reports, in dp. Compose reads these through the same
 * WindowInsets APIs the production code uses, so a control placed under a bar fails here.
 */
data class InsetProfile(val name: String, val statusDp: Int, val navDp: Int, val cutoutDp: Int = 0, val imeDp: Int = 0) {
    val keyboard get() = imeDp > 0
}

object InsetProfiles {
    /** Gesture navigation, punch-hole status bar (the S22 in practice). */
    val Gesture = InsetProfile("gesture", statusDp = 32, navDp = 24)
    /** Three-button navigation with a short status bar. */
    val ThreeButton = InsetProfile("3button", statusDp = 24, navDp = 48)
    /** A tall notch that extends below a short status bar, so only display-cutout handling clears it. */
    val Notch = InsetProfile("notch", statusDp = 24, navDp = 24, cutoutDp = 44)
    /** Gesture navigation with the keyboard open. */
    val Keyboard = InsetProfile("keyboard", statusDp = 32, navDp = 24, imeDp = 300)
    /** Galaxy S22: 1080x2340 at 420 dpi, punch-hole camera (about 28 dp), gesture navigation. Run with qualifiers [S22Qualifiers]. */
    val S22 = InsetProfile("s22", statusDp = 28, navDp = 24, cutoutDp = 28)
    val S22Keyboard = InsetProfile("s22-keyboard", statusDp = 28, navDp = 24, cutoutDp = 28, imeDp = 300)
    val Everyday = listOf(Gesture, ThreeButton, Notch, S22)
}

const val S22Qualifiers = "w411dp-h891dp-420dpi"
const val S22NightQualifiers = "w411dp-h891dp-night-420dpi"

typealias ComposeRule = AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>

data class InsetViolation(val screen: String, val profile: String, val kind: String, val node: String, val detail: String, val bounds: Rect? = null) {
    override fun toString() = "[$screen @ ${profile}] $kind: $node ($detail)"
}

/** Call before `setContent` so the window lays out edge-to-edge like the real activities do. */
fun prepareEdgeToEdge(rule: ComposeRule) {
    rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }
}

private fun windowRoots() = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.width > 0 && it.height > 0 }

/** Injects [p] into every window of the activity (the main window and any sheet or dialog windows). */
fun applyInsets(rule: ComposeRule, p: InsetProfile) {
    val density = rule.activity.resources.displayMetrics.density
    fun px(dp: Int) = (dp * density).toInt()
    val builder = WindowInsetsCompat.Builder()
        .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, px(p.statusDp), 0, 0))
        .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, px(p.navDp)))
    if (p.cutoutDp > 0) builder.setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(0, px(p.cutoutDp), 0, 0))
    if (p.imeDp > 0) builder.setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px(p.imeDp)))
        .setVisible(WindowInsetsCompat.Type.ime(), true)
    val insets = builder.build()
    // Compose registers its inset listener on first composition and a screen switch can drop it briefly, so deliver twice:
    // once to (re)attach the listeners, once to hand over the values.
    repeat(2) {
        // Frames run only when advanced below: a tail-following chat list scrolls from a frame callback and must not do so
        // while the dispatch is still measuring.
        rule.mainClock.autoAdvance = false
        rule.runOnIdle { windowRoots().forEach { ViewCompat.dispatchApplyWindowInsets(it, insets) } }
        // A sheet re-anchors with an animation when the keyboard changes its room; let it finish before anything is measured.
        rule.mainClock.advanceTimeBy(if (p.keyboard) 2000 else 300)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
    }
}

private class Box(val node: SemanticsNode, val rect: Rect, val textField: Boolean)

private fun describe(n: SemanticsNode): String {
    val c = n.config
    val text = c.getOrNull(SemanticsProperties.Text)?.joinToString("/") { it.text }
    val desc = c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("/")
    val tag = c.getOrNull(SemanticsProperties.TestTag)
    return listOfNotNull(tag?.let { "#$it" }, text?.take(32)?.let { "\"$it\"" }, desc?.take(32)?.let { "<$it>" }).joinToString(" ").ifBlank { "node ${n.id}" }
}

/** True when an ancestor scrolls vertically and the content is not at the matching end. */
private fun scrolledAway(n: SemanticsNode, top: Boolean): Boolean {
    var p: SemanticsNode? = n.parent
    while (p != null) {
        val range = p.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        if (range != null) {
            val v = range.value(); val max = range.maxValue()
            if (max > 0f) return if (top) v > 0.5f else v < max - 0.5f
        }
        p = p.parent
    }
    return false
}

/**
 * The part of [n] a finger can actually reach: its bounds cut to every vertical scroller it sits in. A row scrolled half under a
 * header is only tappable where it shows, so it neither collides with the header's neighbours nor counts as under a bar there.
 * A node taller than its viewport keeps the viewport's size, never less.
 */
private fun visibleRect(n: SemanticsNode): Rect {
    var r = n.boundsInRoot
    var p: SemanticsNode? = n.parent
    while (p != null) {
        if (p.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null) {
            val clip = p.boundsInRoot
            r = Rect(r.left, maxOf(r.top, clip.top), r.right, minOf(r.bottom, clip.bottom))
            if (r.height <= 0f) return Rect.Zero
        }
        p = p.parent
    }
    return r
}

private fun inMainWindow(n: SemanticsNode, mainWidth: Int, mainHeight: Int): Boolean {
    val view = (n.root as? ViewRootForTest)?.view?.rootView ?: return true
    // A dialog window can differ from the activity's by the system bars, so accept anything close to full size; menus and popups are smaller.
    return view.width >= 0.9f * mainWidth && view.height >= 0.9f * mainHeight
}

/** Every interactive node that breaks a safe-area or overlap rule for [p]. */
fun findViolations(rule: ComposeRule, screen: String, p: InsetProfile, overlaps: Boolean = true, requireReachable: Boolean = true): List<InsetViolation> {
    val density = rule.activity.resources.displayMetrics.density
    val decor = rule.activity.window.decorView
    val w = decor.width.toFloat(); val h = decor.height.toFloat()
    fun px(dp: Int) = dp * density
    val topUnsafe = maxOf(px(p.statusDp), px(p.cutoutDp))
    val bottomUnsafe = if (p.keyboard) maxOf(px(p.navDp), px(p.imeDp)) else px(p.navDp)
    val safeTop = topUnsafe; val safeBottom = h - bottomUnsafe
    val interactive = hasClickAction() or hasSetTextAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)
    val fullScreen = rule.onAllNodes(interactive).fetchSemanticsNodes().filter { inMainWindow(it, decor.width, decor.height) }
    // A modal sheet or dialog covers the page behind it: check only the topmost modal window, never both windows at once.
    fun rootView(n: SemanticsNode) = (n.root as? ViewRootForTest)?.view?.rootView
    val modal = fullScreen.filter { rootView(it) != null && rootView(it) !== decor }
    // With several modal windows open (a dialog over a sheet) only the frontmost one takes taps: global window views are in z-order.
    val order = android.view.inspector.WindowInspector.getGlobalWindowViews()
    val topWindow = modal.mapNotNull { rootView(it) }.distinct().maxByOrNull { order.indexOf(it) }
    val scope = if (modal.isNotEmpty()) modal.filter { rootView(it) === topWindow } else fullScreen
    // Backdrops and scrims span the whole window on purpose; they are not controls to keep clear of the bars.
    val boxes = scope.map { Box(it, visibleRect(it), it.config.contains(SemanticsActions.SetText)) }
        .filter { it.rect.width > 1f && it.rect.height > 1f }
        .filter { it.rect.width * it.rect.height < 0.85f * w * h }
        // A shorter backdrop (the keyboard shrinks the window) is still a scrim: full width, starting at the top, tall.
        .filter { !(it.rect.top <= 0.5f && it.rect.width >= 0.98f * w && it.rect.height > 0.4f * h) }
    val out = mutableListOf<InsetViolation>()
    // Guard against a vacuous pass: a sheet that is still hidden, or content pushed off the window, has no control a finger can reach.
    val reachable = boxes.count { b -> val r = b.rect; r.top >= -0.5f && r.bottom <= h + 0.5f && r.left >= -0.5f && r.right <= w + 0.5f }
    if (overlaps && requireReachable && reachable == 0) out += InsetViolation(screen, p.name, "nothing reachable on screen", "(window)", "${boxes.size} controls, all outside the window or none at all")
    boxes.forEach { b ->
        val r = b.rect
        val clipped = r.top < -0.5f || r.bottom > h + 0.5f || r.left < -0.5f || r.right > w + 0.5f
        if (clipped) return@forEach
        val name = describe(b.node)
        if (r.top < safeTop - 0.5f && !scrolledAway(b.node, top = true))
            out += InsetViolation(screen, p.name, "under the status bar or cutout", name, "top=${"%.0f".format(r.top / density)}dp, safe from ${"%.0f".format(safeTop / density)}dp", r)
        if (r.bottom > safeBottom + 0.5f && !scrolledAway(b.node, top = false))
            out += InsetViolation(screen, p.name, if (p.keyboard) "under the keyboard or navigation bar" else "under the navigation bar", name,
                "bottom=${"%.0f".format(r.bottom / density)}dp, safe to ${"%.0f".format(safeBottom / density)}dp; window ${"%.0f".format(h / density)}dp; ${ancestry(b.node, density)}", r)
        if (r.left < -0.5f || r.right > w + 0.5f) out += InsetViolation(screen, p.name, "outside the screen sides", name, "", r)
    }
    // Overlapping hit targets: partial overlap only (a clickable row that contains a button is fine).
    if (overlaps) for (i in boxes.indices) for (j in i + 1 until boxes.size) {
        val a = boxes[i].rect; val c = boxes[j].rect
        val inter = a.intersect(c)
        if (inter.width <= 1f || inter.height <= 1f) continue
        val contained = (a.left <= c.left + 0.5f && a.top <= c.top + 0.5f && a.right >= c.right - 0.5f && a.bottom >= c.bottom - 0.5f) ||
            (c.left <= a.left + 0.5f && c.top <= a.top + 0.5f && c.right >= a.right - 0.5f && c.bottom >= a.bottom - 0.5f)
        if (!contained && inter.width * inter.height > 16f)
            out += InsetViolation(screen, p.name, "overlapping tap targets", "${describe(boxes[i].node)} x ${describe(boxes[j].node)}",
                "${"%.0f".format(inter.width / density)}x${"%.0f".format(inter.height / density)}dp; ${dp(a, density)} vs ${dp(c, density)}; raw ${dp(boxes[i].node.boundsInRoot, density)} vs ${dp(boxes[j].node.boundsInRoot, density)}", inter)
    }
    return out
}

/** Debug aid: the bounds of the node's enclosing scrollers, outermost last. */
private fun ancestry(n: SemanticsNode, d: Float): String {
    val out = mutableListOf<String>()
    var p: SemanticsNode? = n.parent
    while (p != null) {
        if (p.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null) out += "scroller ${dp(p.boundsInRoot, d)}"
        p = p.parent
    }
    return out.joinToString("; ").ifEmpty { "no scroller" }
}

private fun dp(r: Rect, d: Float) = "[${"%.0f".format(r.left / d)},${"%.0f".format(r.top / d)} - ${"%.0f".format(r.right / d)},${"%.0f".format(r.bottom / d)}]"

/** Draws every window plus the unsafe bands (red top/bottom, blue keyboard) and outlines each violation. */
fun captureWithInsets(rule: ComposeRule, name: String, p: InsetProfile, violations: List<InsetViolation>, dir: String = "build/reports/insets") {
    val density = rule.activity.resources.displayMetrics.density
    rule.waitForIdle()
    val decor = rule.activity.window.decorView
    val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
    rule.runOnIdle {
        val canvas = Canvas(bmp)
        val roots = windowRoots().filter { it.isShown }
        if (roots.isEmpty()) decor.draw(canvas) else roots.forEach { it.draw(canvas) }
        val band = Paint().apply { color = Color.argb(70, 255, 0, 0) }
        val ime = Paint().apply { color = Color.argb(70, 0, 80, 255) }
        fun px(dp: Int) = dp * density
        canvas.drawRect(0f, 0f, bmp.width.toFloat(), maxOf(px(p.statusDp), px(p.cutoutDp)), band)
        canvas.drawRect(0f, bmp.height - px(p.navDp), bmp.width.toFloat(), bmp.height.toFloat(), band)
        if (p.keyboard) canvas.drawRect(0f, bmp.height - px(p.imeDp), bmp.width.toFloat(), bmp.height.toFloat(), ime)
        val outline = Paint().apply { color = Color.MAGENTA; style = Paint.Style.STROKE; strokeWidth = 4f }
        violations.forEach { v -> v.bounds?.let { canvas.drawRect(RectF(it.left, it.top, it.right, it.bottom), outline) } }
    }
    File(dir, "$name.png").apply { parentFile?.mkdirs() }.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bmp.recycle()
}

/** Writes all violations to a report file and returns them, so a test can assert on the whole set at once. */
fun writeReport(fileName: String, violations: List<InsetViolation>) {
    File("build/reports/insets", fileName).apply { parentFile?.mkdirs() }
        .writeText(if (violations.isEmpty()) "no violations\n" else violations.joinToString("\n") + "\n")
}

/**
 * One sweep over several screens: [check] applies each profile to what is on screen now, collects violations and saves a picture
 * (always for the first profile and the keyboard ones, and whenever something is wrong). [finish] writes the report and fails
 * when anything was found.
 */
class InsetRun(private val rule: ComposeRule, private val prefix: String, private val tag: String) {
    val found = mutableListOf<InsetViolation>()
    private val shots = mutableSetOf<String>()

    /**
     * Scrolls every vertical scroller on screen by [dy] px and lets the layout settle. Reaching the end uses a huge [dy].
     */
    private fun scrollAll(dy: Float) {
        val scrollers = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)).fetchSemanticsNodes()
        scrollers.forEach { n ->
            if (n.config.contains(SemanticsActions.ScrollBy)) rule.runOnIdle { n.config[SemanticsActions.ScrollBy].action?.invoke(0f, dy) }
        }
        settle()
    }

    private fun settle() {
        // Lazy lists animate item placement after a long jump; measure only once they have settled.
        rule.mainClock.advanceTimeBy(1500)
        rule.waitForIdle()
    }

    /**
     * Checks what is on screen under each profile. Then, as the last step and under the last non-keyboard profile, scrolls every
     * scroller to its end and checks again: the final row of a list or sheet must clear the navigation bar, not only the first
     * screenful. It never scrolls back: a sheet's nested scroll turns the way back into a drag that dismisses it, so a screen
     * that is swept to its end is not swept again (the next scenario mounts something fresh).
     */
    fun check(screen: String, profiles: List<InsetProfile> = InsetProfiles.Everyday, always: Boolean = false, scrollEnd: Boolean = System.getenv("INSET_NO_SCROLL") != "1", requireReachable: Boolean = true) {
        rule.mainClock.advanceTimeBy(600)
        profiles.forEach { p ->
            applyInsets(rule, p)
            val v = findViolations(rule, screen, p, requireReachable = requireReachable)
            found += v
            if (v.isNotEmpty() || always || p.keyboard || p == profiles.first() || p == InsetProfiles.S22) {
                if (shots.add("$screen-${p.name}")) captureWithInsets(rule, "$prefix-$screen-$tag-${p.name}", p, v)
            }
        }
        if (scrollEnd) {
            val last = profiles.lastOrNull { !it.keyboard } ?: profiles.last()
            applyInsets(rule, last)
            scrollAll(1e6f)
            val end = findViolations(rule, "$screen (scrolled to end)", last, overlaps = false)
            found += end
            if (end.isNotEmpty() || last == InsetProfiles.S22) captureWithInsets(rule, "$prefix-$screen-end-$tag-${last.name}", last, end)
        }
        applyInsets(rule, InsetProfiles.Gesture) // leave the keyboard closed for the next screen
    }

    fun finish() {
        writeReport("$prefix-$tag.txt", found)
        org.junit.Assert.assertTrue("Inset violations (${found.size}), see build/reports/insets/$prefix-$tag.txt:\n" + found.joinToString("\n"), found.isEmpty())
    }
}

/** Mounts [content] edge to edge in the Companion theme (light or dark from the config qualifiers) at text scale [font]. */
fun ComposeRule.mountEdgeToEdge(font: Float = 1f, content: @Composable () -> Unit) {
    org.robolectric.RuntimeEnvironment.setFontScale(font)
    activity.actionBar?.hide()
    prepareEdgeToEdge(this)
    val density = activity.resources.displayMetrics.density
    setContent {
        CompanionTheme {
            CompositionLocalProvider(LocalDensity provides Density(density, font)) {
                Box(Modifier.fillMaxSize()) { content() }
            }
        }
    }
    mainClock.advanceTimeBy(500)
}
