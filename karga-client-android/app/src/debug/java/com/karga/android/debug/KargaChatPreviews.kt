package com.karga.android.debug

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.karga.android.net.DeliveryMode
import com.karga.android.net.NotificationsHttp
import com.karga.android.notify.NoticeOpen
import com.karga.android.ui.chat.PaintTiming
import com.karga.android.ui.karga.chat.KargaBotsPort
import com.karga.android.ui.karga.chat.KargaChatRoute
import com.karga.android.ui.karga.chat.KargaDictationPort
import com.karga.android.ui.karga.chat.KargaLiveChat
import com.karga.android.ui.karga.chat.KargaServersPort
import com.karga.android.ui.karga.demo.DemoChat
import com.karga.android.ui.onboarding.OnboardingFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * [KargaChatRoute] with a do-nothing default for every callback, for the tests that compose the route for one of its
 * parts (BL-27). It passes everything on. The route itself has no such default, so the one composition the app makes
 * names every callback. Only in the debug source set; the walk of every control composes the real route.
 */
@Composable
internal fun KargaChatRoutePreview(
    karga: KargaLiveChat,
    dictationOn: Boolean,
    serverHost: String,
    serverProfile: String = com.karga.android.net.ConnectionConfig.DEFAULT_GATEWAY_PROFILE,
    media: com.karga.android.domain.MediaDelivery? = null,
    mediaScope: kotlinx.coroutines.CoroutineScope = kotlinx.coroutines.MainScope(),
    dictationPort: KargaDictationPort = KargaDictationPort.None,
    serversPort: KargaServersPort = KargaServersPort.None,
    onCheckDictation: suspend () -> Boolean = { false },
    serverNotifications: StateFlow<com.karga.android.net.ServerNotifications?>? = null,
    delivery: StateFlow<DeliveryMode>? = null,
    testNotifications: StateFlow<Long>? = null,
    onSendTestNotification: suspend () -> NotificationsHttp.TestResult = { NotificationsHttp.TestResult.Refused(0, "") },
    onRegisterThisPhoneAgain: () -> Unit = {},
    modifier: Modifier = Modifier,
    demo: DemoChat? = null,
    onQuitDemo: () -> Unit = {},
    onPair: (OnboardingFlow.Stage) -> Unit = {},
    bots: KargaBotsPort = KargaBotsPort.None,
    noticeOpen: StateFlow<NoticeOpen?>? = null,
    onNoticeOpened: (NoticeOpen) -> Unit = {},
    paint: PaintTiming? = null,
) {
    KargaChatRoute(
        karga = karga,
        dictationOn = dictationOn,
        serverHost = serverHost,
        serverProfile = serverProfile,
        media = media,
        mediaScope = mediaScope,
        dictationPort = dictationPort,
        serversPort = serversPort,
        onCheckDictation = onCheckDictation,
        serverNotifications = serverNotifications,
        delivery = delivery,
        testNotifications = testNotifications,
        onSendTestNotification = onSendTestNotification,
        onRegisterThisPhoneAgain = onRegisterThisPhoneAgain,
        modifier = modifier,
        demo = demo,
        onQuitDemo = onQuitDemo,
        onPair = onPair,
        bots = bots,
        noticeOpen = noticeOpen,
        onNoticeOpened = onNoticeOpened,
        paint = paint,
    )
}

/** [KargaDrawer] and [KargaChatSearch] with do-nothing callbacks, for the frame tests and the debug catalog (BL-27). */
@Composable
internal fun KargaDrawerPreview(
    sections: List<com.karga.android.ui.karga.chat.KargaChatSection>,
    loading: Boolean = false,
    openId: String?,
    tasksCount: Int = 0,
    host: String,
    onSearch: () -> Unit = {},
    onNewChat: () -> Unit = {},
    onTasks: (() -> Unit)? = null,
    onAutomations: () -> Unit = {},
    onCapabilities: () -> Unit = {},
    onChat: (String) -> Unit = {},
    onSettings: () -> Unit = {},
    onChatActions: (String) -> Unit = {},
    onQuitDemo: (() -> Unit)? = null,
    hostStatus: String? = com.karga.android.ui.karga.chat.KargaChatsCopy.ONLINE,
    modifier: Modifier = Modifier,
    bots: com.karga.android.ui.karga.chat.KargaBotsUi? = null,
    onSwitchBot: (String) -> Unit = {},
    onBotMenu: (String) -> Unit = {},
    hostDot: androidx.compose.ui.graphics.Color? = null,
    listLine: String? = null,
    onRetryList: () -> Unit = {},
) {
    com.karga.android.ui.karga.chat.KargaDrawer(
        sections = sections, loading = loading, openId = openId, tasksCount = tasksCount, host = host,
        onSearch = onSearch, onNewChat = onNewChat, onTasks = onTasks, onAutomations = onAutomations,
        onCapabilities = onCapabilities, onChat = onChat, onSettings = onSettings, onChatActions = onChatActions,
        onQuitDemo = onQuitDemo, hostStatus = hostStatus, modifier = modifier, bots = bots,
        onSwitchBot = onSwitchBot, onBotMenu = onBotMenu, hostDot = hostDot, listLine = listLine, onRetryList = onRetryList,
    )
}

@Composable
internal fun KargaChatSearchPreview(
    query: String,
    results: List<com.karga.android.ui.karga.chat.KargaChatSearchResult>,
    openId: String? = null,
    onOpen: (String) -> Unit = {},
    onActions: (String) -> Unit = {},
    onQueryChange: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    listLine: String? = null,
    onRetryList: () -> Unit = {},
) {
    com.karga.android.ui.karga.chat.KargaChatSearch(
        query = query, results = results, openId = openId, onOpen = onOpen, onActions = onActions,
        onQueryChange = onQueryChange, modifier = modifier, onBack = onBack, listLine = listLine, onRetryList = onRetryList,
    )
}
