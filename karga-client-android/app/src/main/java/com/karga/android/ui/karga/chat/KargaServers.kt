package com.karga.android.ui.karga.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaDialog
import com.karga.android.ui.karga.kit.KargaTopBar

/** One paired server in the list (Figma F27.01): its name, its state line, and whether it is the one in use. */
data class KargaServerRow(val name: String, val status: String, val current: Boolean)

/** One paired device on a server (Figma F27.02 "Devices on studio"): its name and its last activity. */
data class KargaDeviceRow(val name: String, val activity: String)

/** Copy for servers (Figma F27.01–F27.04). Quoted strings are verbatim from the frames. */
internal object KargaServerCopy {
    const val SERVERS = "Servers"
    const val PAIRED_WITH = "This phone is paired with"
    const val PAIR_ANOTHER = "Pair another server"
    /** The frame's "studio" was a fixture: the server's own name. */
    fun devices(server: String): String = "Devices on $server"
    const val UNPAIR_THIS = "Unpair this phone"
    /** Switching lives here since the drawer card opens Settings (V, 2026-11-25). */
    fun switchTo(server: String): String = "Switch to $server"
    const val UNPAIR_TITLE = "Unpair from studio?"
    /** F27.03, with the frame's fixture "studio" replaced by the server's name. */
    fun unpairBody(server: String): String = "This phone's key is revoked on $server. Chats stay on the server. Notifications from this server stop."
    const val CANCEL = "Cancel"
    const val UNPAIR = "Unpair"
    fun status(current: Boolean, state: String): String = if (current) "$state · current" else state
}

/** The servers this phone is paired with (Figma F27.01): the current one first, and Pair another server. */
@Composable
fun KargaServersScreen(
    servers: List<KargaServerRow>,
    onBack: () -> Unit,
    onOpen: (KargaServerRow) -> Unit,
    onPair: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = KargaServerCopy.SERVERS, onBack = onBack)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 16.dp, end = 4.dp, bottom = 6.dp)) {
                BasicText(KargaServerCopy.PAIRED_WITH, style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary))
            }
            servers.forEach { server ->
                KargaServerCard(
                    name = server.name,
                    status = KargaServerCopy.status(server.current, server.status),
                    modifier = Modifier.clickable(role = Role.Button, onClick = { onOpen(server) }),
                )
            }
        }
        Box(Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp)) {
            KargaButton(label = KargaServerCopy.PAIR_ANOTHER, kind = KargaButtonKind.Primary, onClick = onPair, leadingIcon = R.drawable.karga_chat_plus)
        }
    }
}

/** One server's detail (Figma F27.02): the state badge and its facts, the devices paired to it, and Unpair this phone. */
@Composable
fun KargaServerDetail(
    name: String,
    state: String,
    facts: List<Pair<String, String>>,
    devices: List<KargaDeviceRow>,
    onBack: () -> Unit,
    onUnpair: () -> Unit,
    modifier: Modifier = Modifier,
    /** Set for a server that is not the current one: makes it current. */
    onSwitch: (() -> Unit)? = null,
    /** The server's phones are still being read: placeholder rows hold the list's place. */
    devicesLoading: Boolean = false,
) {
    Column(modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = name, onBack = onBack)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            KargaFactsCard(badge = state, rows = facts)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BasicText(KargaServerCopy.devices(name), style = KargaTokenType.captionStrong.copy(color = KargaTokenColors.textSecondary), modifier = Modifier.padding(start = 4.dp))
                KargaSettingsGroup(label = null) {
                    if (devicesLoading) {
                        com.karga.android.ui.karga.kit.KargaSkeletonList(count = 2, rowHeight = 60.dp, modifier = Modifier.padding(horizontal = 12.dp))
                    } else {
                        devices.forEach { device -> KargaDeviceLine(device) }
                    }
                }
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(start = 20.dp, top = 8.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (onSwitch != null) KargaButton(label = KargaServerCopy.switchTo(name), kind = KargaButtonKind.Primary, onClick = onSwitch)
            KargaButton(label = KargaServerCopy.UNPAIR_THIS, kind = KargaButtonKind.Secondary, onClick = onUnpair)
        }
    }
}

/** One paired device (DG6 §31): the name and its activity, with no glyph where none is drawn. */
@Composable
private fun KargaDeviceLine(device: KargaDeviceRow) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        BasicText(device.name, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
        BasicText(device.activity, style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
    }
}

/** Unpair from studio? (Figma F27.03): the revoke line, with Cancel and a danger Unpair. */
@Composable
fun KargaUnpairDialog(server: String, onConfirm: () -> Unit, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    KargaDialog(
        title = "Unpair from $server?",
        body = KargaServerCopy.unpairBody(server),
        confirmLabel = KargaServerCopy.UNPAIR,
        onConfirm = onConfirm,
        cancelLabel = KargaServerCopy.CANCEL,
        onCancel = onCancel,
        modifier = modifier,
        confirmDanger = true,
    )
}
