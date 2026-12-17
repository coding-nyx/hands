package app.hermes.companion.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun BootScreen(modifier: Modifier = Modifier) {
    val signal = LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL
    Box(modifier.fillMaxSize().background(CompanionColor.Void).padding(CompanionSpace.Page)) {
        if (signal) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                RobotMark(size = 56.dp, awake = false)
                Spacer(Modifier.height(12.dp))
                Text("HERMES DECK", style = CompanionType.Display)
                Spacer(Modifier.height(12.dp))
                SignalSignature(label = "HERMES DECK / ESTABLISHING LINK")
            }
        } else {
            Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CompanionSpace.Md)) {
                DeckMark(size = 40.dp)
                Text("Hermes Deck", style = CompanionType.BootWordmark)
            }
            Column(Modifier.align(Alignment.BottomStart).navigationBarsPadding().padding(bottom = CompanionSpace.Xl),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = CompanionColor.Signal, trackColor = CompanionColor.Line)
                Text("Connecting to your deck…", style = CompanionType.Meta)
            }
        }
    }
}
