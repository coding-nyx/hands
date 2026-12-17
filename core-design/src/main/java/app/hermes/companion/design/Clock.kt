package app.hermes.companion.design

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext

/** The phone's 12/24-hour clock setting, read at the UI edge so domain time formatting stays pure. */
@Composable
fun rememberIs24Hour(): Boolean {
    val context = LocalContext.current
    // Locale and configuration changes recreate the composition's context, so key on the configuration.
    val configuration = LocalConfiguration.current
    return remember(context, configuration) { DateFormat.is24HourFormat(context) }
}
