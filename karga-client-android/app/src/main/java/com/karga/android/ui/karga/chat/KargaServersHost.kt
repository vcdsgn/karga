package com.karga.android.ui.karga.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.karga.android.R
import com.karga.android.net.PairedDevice
import com.karga.android.net.PairedServer
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.KargaButton
import com.karga.android.ui.karga.KargaButtonKind
import com.karga.android.ui.karga.kit.KargaScrim
import com.karga.android.ui.karga.kit.KargaSheetFrame
import com.karga.android.ui.karga.kit.KargaSheetHeader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** What Flow 27 needs from the app: the paired servers, what each says about itself, and the actions on them. */
interface KargaServersPort {
    val servers: Flow<List<PairedServer>>
    suspend fun devices(server: PairedServer): List<PairedDevice>
    /**
     * The server's own Hermes profile, as it names it in its health route (K68); null when it cannot be reached or
     * does not say. The pairing contract carries none, so [PairedServer.profile] is what the phone saved then.
     */
    suspend fun ownProfile(server: PairedServer): String?
    suspend fun switchTo(server: PairedServer)
    /** True when the server confirmed this phone is no longer paired there. */
    suspend fun unpair(server: PairedServer): Boolean
    /** Opens pairing for another server; the current one stays until the new pairing finishes. */
    fun pairAnother()

    /** Previews and tests: one server, nothing to do. */
    object None : KargaServersPort {
        override val servers: Flow<List<PairedServer>> = flowOf(emptyList())
        override suspend fun devices(server: PairedServer): List<PairedDevice> = emptyList()
        override suspend fun ownProfile(server: PairedServer): String? = null
        override suspend fun switchTo(server: PairedServer) = Unit
        override suspend fun unpair(server: PairedServer): Boolean = false
        override fun pairAnother() = Unit
    }
}

/**
 * What the servers have said about their own Hermes profile (K68). The pairing contract carries none, so the phone
 * saved `default` for each one. While the servers screens are open each server is asked once, here and nowhere
 * else: [PairedServer.profile] stays what the phone sends, and a server from before K68, which does not say, leaves
 * the saved name as it is.
 */
@Stable
class LearnedProfiles(private val ask: suspend (PairedServer) -> String?) {
    private val answers = mutableStateMapOf<String, Answer>()
    private val asked = mutableSetOf<String>()

    /** Asks [server] once; [answer] stays null until it has answered. */
    fun ask(server: PairedServer, scope: CoroutineScope) {
        if (!asked.add(server.address)) return
        scope.launch {
            try {
                answers[server.address] = ask(server)?.let(Answer::Named) ?: Answer.Silent
            } finally {
                // An ask that was cancelled (the screen closed) may be asked again; an answered one need not be.
                if (server.address !in answers) asked.remove(server.address)
            }
        }
    }

    /** Null until the server has answered. */
    fun answer(server: PairedServer): Answer? = answers[server.address]

    /** The name a row shows: what the server said, else what the phone saved. */
    fun profile(server: PairedServer): String = (answers[server.address] as? Answer.Named)?.profile ?: server.profile

    /** The detail's Hermes fact (K56: the place is kept until the server has answered). */
    fun fact(server: PairedServer): String = when (val a = answers[server.address]) {
        null -> com.karga.android.ui.karga.kit.KARGA_LOADING_VALUE
        is Answer.Named -> KargaSwitchCopy.profile(a.profile)
        Answer.Silent -> KargaSwitchCopy.profile(server.profile)
    }

    sealed interface Answer {
        data class Named(val profile: String) : Answer
        data object Silent : Answer
    }
}

/** Copy for switching and the device lines (Figma F27.02, F27.04) that the frames show with fixtures. */
internal object KargaSwitchCopy {
    const val TITLE = "Switch server"
    const val CURRENT = "current"
    const val NOT_CONNECTED = "Not connected"
    const val THIS_PHONE_ACTIVE = "This phone · active now"
    /** A phone that has not connected since the server started keeping dates. */
    const val NOT_SEEN = "No activity recorded yet"
    const val ADDRESS = "Address"
    const val HERMES = "Hermes"
    const val DICTATION = "Dictation"
    const val PAIRED = "Paired"
    const val NOTIFICATIONS = "Notifications"
    const val CHECKING = "Checking…"
    const val UNREACHABLE = "Not reachable"
    fun profile(profile: String): String = "profile $profile"
    fun unpaired(server: String): String = "Unpaired from $server"
    fun unpairFailed(server: String): String = "Couldn't reach $server. Nothing changed; try again."
    fun switched(server: String): String = "Switched to $server"

    /** "Last seen 3 weeks ago" (F27.02), from unix seconds. */
    fun lastSeen(seconds: Long, nowMs: Long): String = "Last seen ${ago(nowMs / 1000 - seconds)}"

    fun ago(deltaSeconds: Long): String {
        val d = deltaSeconds.coerceAtLeast(0)
        return when {
            d < 60 -> "just now"
            d < 3_600 -> plural(d / 60, "minute")
            d < 86_400 -> plural(d / 3_600, "hour")
            d < 7 * 86_400 -> plural(d / 86_400, "day")
            d < 30 * 86_400 -> plural(d / (7 * 86_400), "week")
            d < 365 * 86_400 -> plural(d / (30 * 86_400), "month")
            else -> plural(d / (365 * 86_400), "year")
        }
    }

    private fun plural(n: Long, unit: String) = if (n == 1L) "1 $unit ago" else "$n ${unit}s ago"

    /** "12 May" (F27.02's Paired row). */
    fun day(seconds: Long): String = SimpleDateFormat("d MMM", Locale.ENGLISH).format(Date(seconds * 1000))

    fun deviceLine(device: PairedDevice, nowMs: Long): String = when {
        device.thisPhone -> THIS_PHONE_ACTIVE
        device.lastSeen != null -> lastSeen(device.lastSeen, nowMs)
        else -> NOT_SEEN
    }
}

/**
 * The switch sheet (Figma F27.04): the paired servers with the current one ringed, and Pair another server.
 * Picking another server switches at once and closes the sheet.
 */
@Composable
fun KargaSwitchServerSheet(
    servers: List<PairedServer>,
    current: PairedServer?,
    profileOf: (PairedServer) -> String,
    onSelect: (PairedServer) -> Unit,
    onPair: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    KargaSheetFrame(modifier) {
        KargaSheetHeader(title = KargaSwitchCopy.TITLE, subtitle = null, onClose = onClose)
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 4.dp, end = 16.dp)) {
            servers.forEach { server ->
                val selected = current?.same(server) == true
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 64.dp)
                        .clickable(role = Role.RadioButton, onClick = { onSelect(server) }),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Image(painterResource(R.drawable.karga_icon_server), null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(KargaTokenColors.iconPrimary))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        BasicText(server.host, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
                        BasicText(
                            "${profileOf(server)} · ${if (selected) KargaSwitchCopy.CURRENT else KargaSwitchCopy.NOT_CONNECTED}",
                            style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary),
                        )
                    }
                    KargaRing(selected)
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp)) {
            KargaButton(label = KargaServerCopy.PAIR_ANOTHER, kind = KargaButtonKind.Primary, onClick = onPair)
        }
    }
}

/** Which Flow 27 surface is open over the chat. */
sealed interface KargaServersSurface {
    data object Closed : KargaServersSurface
    data object Switch : KargaServersSurface
    data object List : KargaServersSurface
    data class Detail(val server: PairedServer) : KargaServersSurface
}

/**
 * Flow 27 over the chat: the switch sheet (F27.04), Servers (F27.01), a server's detail (F27.02) and its unpair
 * confirmation (F27.03). [dictation] and [notifications] describe the current server only; another server's are
 * not known until the phone switches to it.
 */
@Composable
fun KargaServersHost(
    port: KargaServersPort,
    surface: KargaServersSurface,
    onSurface: (KargaServersSurface) -> Unit,
    currentHost: String,
    dictation: String,
    notifications: String?,
    onToast: (String) -> Unit,
) {
    val servers by port.servers.collectAsState(initial = emptyList())
    val current = servers.firstOrNull { it.host == currentHost } ?: servers.firstOrNull()
    val scope = rememberCoroutineScope()
    val learned = remember(port) { LearnedProfiles { port.ownProfile(it) } }
    when (surface) {
        KargaServersSurface.Closed -> Unit
        KargaServersSurface.Switch -> {
            BackHandler { onSurface(KargaServersSurface.Closed) }
            LaunchedEffect(servers) { servers.forEach { learned.ask(it, this) } }
            KargaScrim(onDismiss = { onSurface(KargaServersSurface.Closed) })
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars), contentAlignment = Alignment.BottomCenter) {
                KargaSwitchServerSheet(
                    servers = servers,
                    current = current,
                    profileOf = learned::profile,
                    onSelect = { picked ->
                        onSurface(KargaServersSurface.Closed)
                        if (current?.same(picked) != true) {
                            scope.launch {
                                port.switchTo(picked)
                                onToast(KargaSwitchCopy.switched(picked.host))
                            }
                        }
                    },
                    onPair = {
                        onSurface(KargaServersSurface.Closed)
                        port.pairAnother()
                    },
                    onClose = { onSurface(KargaServersSurface.Closed) },
                )
            }
        }
        KargaServersSurface.List -> com.karga.android.ui.karga.kit.KargaPageEnter(KargaServersSurface.List) {
            BackHandler { onSurface(KargaServersSurface.Closed) }
            LaunchedEffect(servers) { servers.forEach { learned.ask(it, this) } }
            val ordered = listOfNotNull(current) + servers.filterNot { current?.same(it) == true }
            KargaServersScreen(
                servers = ordered.map { s ->
                    val isCurrent = current?.same(s) == true
                    KargaServerRow(
                        name = s.host,
                        // the screen adds "· current" itself
                        status = learned.profile(s).let { name -> if (isCurrent) name else "$name · ${KargaSwitchCopy.NOT_CONNECTED}" },
                        current = isCurrent,
                    )
                },
                onBack = { onSurface(KargaServersSurface.Closed) },
                onOpen = { row -> ordered.firstOrNull { it.host == row.name }?.let { onSurface(KargaServersSurface.Detail(it)) } },
                onPair = {
                    onSurface(KargaServersSurface.Closed)
                    port.pairAnother()
                },
                modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            )
        }
        is KargaServersSurface.Detail -> com.karga.android.ui.karga.kit.KargaPageEnter(surface) {
            val server = surface.server
            val isCurrent = current?.same(server) == true
            var devices by remember(server) { mutableStateOf<List<PairedDevice>?>(null) }
            var failed by remember(server) { mutableStateOf(false) }
            var confirm by remember(server) { mutableStateOf(false) }
            LaunchedEffect(server) {
                runCatching { port.devices(server) }
                    .onSuccess { devices = it }
                    .onFailure { failed = true }
            }
            LaunchedEffect(server) { learned.ask(server, this) }
            BackHandler { onSurface(KargaServersSurface.List) }
            val now = System.currentTimeMillis()
            val me = devices?.firstOrNull { it.thisPhone }
            val facts = buildList {
                add(KargaSwitchCopy.ADDRESS to server.address)
                add(KargaSwitchCopy.HERMES to learned.fact(server))
                if (isCurrent) add(KargaSwitchCopy.DICTATION to dictation)
                // the server's name for this phone wins: it may have been renamed after pairing
                add(
                    KargaSwitchCopy.PAIRED to if (devices == null && !failed) com.karga.android.ui.karga.kit.KARGA_LOADING_VALUE
                    else listOfNotNull(me?.pairedAt?.let(KargaSwitchCopy::day), me?.name ?: server.deviceName).joinToString(" · "),
                )
                if (isCurrent && notifications != null) add(KargaSwitchCopy.NOTIFICATIONS to notifications)
            }
            KargaServerDetail(
                name = server.host,
                state = when {
                    failed -> KargaSwitchCopy.UNREACHABLE
                    devices == null -> KargaSwitchCopy.CHECKING
                    else -> KargaRouteCopy.PAIRED
                },
                facts = facts,
                devices = devices.orEmpty().map { KargaDeviceRow(it.name, KargaSwitchCopy.deviceLine(it, now)) },
                devicesLoading = devices == null && !failed,
                onBack = { onSurface(KargaServersSurface.List) },
                onUnpair = { confirm = true },
                modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
                onSwitch = if (isCurrent) null else ({
                    onSurface(KargaServersSurface.Closed)
                    scope.launch {
                        port.switchTo(server)
                        onToast(KargaSwitchCopy.switched(server.host))
                    }
                }),
            )
            if (confirm) {
                BackHandler { confirm = false }
                KargaUnpairDialog(
                    server = server.host,
                    onConfirm = {
                        confirm = false
                        scope.launch {
                            val done = runCatching { port.unpair(server) }.getOrDefault(false)
                            if (done) {
                                onSurface(KargaServersSurface.Closed)
                                onToast(KargaSwitchCopy.unpaired(server.host))
                            } else {
                                onToast(KargaSwitchCopy.unpairFailed(server.host))
                            }
                        }
                    },
                    onCancel = { confirm = false },
                )
            }
        }
    }
}
