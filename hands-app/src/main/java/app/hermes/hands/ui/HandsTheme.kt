package app.hermes.hands.ui

import androidx.compose.runtime.Composable
import app.hermes.companion.design.CompanionTheme

/** Hands uses Companion's Studio theme so both apps read as one product; it follows the system appearance. */
@Composable
fun HandsTheme(content: @Composable () -> Unit) = CompanionTheme(content = content)
