package com.karga.android.debug

import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType

/**
 * DEBUG ONLY: every Karga state from the approved frames, with fixed sample data, so each one can be
 * looked at on the phone without a server. Tap a state to view it full size; Back returns to the list.
 * Not in release builds.
 */
class KargaStatesActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // dark system bars, as the app uses on every Karga surface
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        // The palette follows this activity's configuration, as MainActivity chooses it (K40). Left alone it would
        // be whatever the main activity last selected in this process, or Dark in a fresh one.
        val light = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_NO
        KargaTokenColors.select(light = light)
        setContent {
            KargaStatesHost()
        }
    }
}

@Composable
private fun KargaStatesHost() {
    var open by remember { mutableStateOf<DebugState?>(null) }
    val current = open
    BackHandler(enabled = current != null) { open = null }
    if (current == null) {
        LazyColumn(
            Modifier.fillMaxSize().background(KargaTokenColors.canvas).padding(horizontal = 16.dp, vertical = 24.dp),
        ) {
            var lastGroup = ""
            karga_states().forEach { state ->
                if (state.group != lastGroup) {
                    lastGroup = state.group
                    item(key = "header-${state.group}") {
                        BasicText(
                            state.group.uppercase(),
                            modifier = Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 6.dp),
                            style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary),
                        )
                    }
                }
                item(key = state.name) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .clickable(role = Role.Button) { open = state },
                    ) {
                        BasicText(state.name, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
                    }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
            current.render()
        }
    }
}
