/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.wearapp.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import io.element.android.appconfig.WearCompanionDeepLink
import io.element.android.watchbridge.contract.WatchLongPressConversationAction
import io.element.android.watchbridge.contract.WatchMessageNotification
import io.element.android.watchbridge.contract.WatchSendSource
import io.element.android.wearapp.R
import io.element.android.wearapp.WearApp
import io.element.android.wearapp.audio.WearTextToSpeech
import io.element.android.wearapp.ui.common.watchCommandErrorMessage
import io.element.android.wearapp.ui.favorites.FavoritesScreen
import io.element.android.wearapp.ui.favorites.SavedScalingListPosition
import io.element.android.wearapp.ui.room.ImageViewerScreen
import io.element.android.wearapp.ui.room.MessageDetailScreen
import io.element.android.wearapp.ui.room.ReactionDetailsScreen
import io.element.android.wearapp.ui.room.RoomScreen
import io.element.android.wearapp.ui.theme.WearAppTheme
import io.element.android.wearapp.ui.thread.ThreadScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/** Top-level watch activity. Pure Compose for Wear; Swipe-to-dismiss navigation. */
class WearMainActivity : ComponentActivity() {
    private var pendingDictationResult: ((String?) -> Unit)? = null
    private val dictationLaunchGate = DictationLaunchGate()
    private var notificationPermissionState by mutableStateOf(WearNotificationPermissionState.Granted)
    private var pendingDeepLink by mutableStateOf<WearCompanionDeepLink?>(null)
    private var pendingTileDirectReplyRoomId by mutableStateOf<String?>(null)
    private var pendingTileReadLatest by mutableStateOf<PendingTileReadLatest?>(null)
    private var pendingRoomScrollRequest by mutableStateOf<PendingRoomScrollRequest?>(null)
    private var pendingThreadScrollRequest by mutableStateOf<PendingThreadScrollRequest?>(null)
    private var transientErrorMessage by mutableStateOf<String?>(null)
    private var inAppMessageNotification by mutableStateOf<WatchMessageNotification?>(null)
    private var favoritesRequestedRoomCount by mutableIntStateOf(30)
    private var favoritesRestoredPage by mutableIntStateOf(-1)
    private val favoritesListPositions = mutableStateMapOf<String, SavedScalingListPosition>()
    private val roomListPositions = mutableStateMapOf<String, SavedScalingListPosition>()
    private val threadListPositions = mutableStateMapOf<String, SavedScalingListPosition>()
    private var hasRequestedNotificationPermissionThisSession = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshNotificationPermissionState()
    }

    private val dictationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val text = if (result.resultCode == Activity.RESULT_OK) {
            result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
        } else {
            null
        }
        dictationLaunchGate.finish()
        pendingDictationResult?.invoke(text)
        pendingDictationResult = null
    }

    fun launchDictation(onResult: (String?) -> Unit) {
        if (!dictationLaunchGate.tryStart()) return
        pendingDictationResult = onResult
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
        }
        runCatching { dictationLauncher.launch(intent) }
            .onFailure {
                dictationLaunchGate.finish()
                pendingDictationResult = null
                onResult(null)
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshNotificationPermissionState()
        pendingDeepLink = consumePendingDeepLink(intent)
        pendingTileDirectReplyRoomId = consumePendingTileDirectReplyRoomId(intent)
        pendingTileReadLatest = consumePendingTileReadLatest(intent)
        val bridge = (application as WearApp).bridgeClient
        bridge.refreshCachedStateFromDisk()
        bridge.refreshCachedStateFromDataLayer()
        setContent {
            val nav = rememberSwipeDismissableNavController()
            val scope = rememberCoroutineScope()
            val tileActionTtsProvider = rememberWearTextToSpeechProvider()
            val openRoomAtBottom: (String, Boolean) -> Unit = { roomId, resetBackStack ->
                pendingRoomScrollRequest = PendingRoomScrollRequest(
                    roomId = roomId,
                    forceScrollToBottom = true,
                )
                nav.navigate(roomRoute(roomId)) {
                    if (resetBackStack) {
                        popUpTo("favorites") {
                            inclusive = false
                            saveState = false
                        }
                        restoreState = false
                    }
                    launchSingleTop = true
                }
            }
            val openLatestMessageOrRoom: (String) -> Unit = { roomId ->
                val latestEventId = bridge.getCachedTimeline(roomId).lastOrNull()?.eventId
                if (latestEventId == null) {
                    openRoomAtBottom(roomId, false)
                } else {
                    nav.navigate(messageRoute(roomId = roomId, eventId = latestEventId)) {
                        launchSingleTop = true
                    }
                }
            }
            LaunchedEffect(notificationPermissionState) {
                requestNotificationPermissionIfNeeded()
            }
            LaunchedEffect(bridge) {
                bridge.messageNotifications.collect { notification ->
                    val route = nav.currentBackStackEntry?.destination?.route
                    if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                        isConversationOrThreadRoute(route) &&
                        shouldShowInAppNotification(notification)
                    ) {
                        inAppMessageNotification = notification
                    }
                }
            }
            LaunchedEffect(inAppMessageNotification?.eventId) {
                if (inAppMessageNotification != null) {
                    delay(IN_APP_NOTIFICATION_DURATION_MS)
                    inAppMessageNotification = null
                }
            }
            LaunchedEffect(pendingDeepLink) {
                val deepLink = pendingDeepLink ?: return@LaunchedEffect
                pendingDeepLink = null
                deepLink.let {
                    when {
                        it.threadRootEventId != null -> {
                            prepareDeepLinkBackStackScroll(it)
                            navigateFromRoot(nav = nav, deepLink = it)
                        }
                        it.eventId == null -> {
                            openRoomAtBottom(it.roomId, true)
                        }
                        else -> {
                            prepareDeepLinkBackStackScroll(it)
                            navigateFromRoot(nav = nav, deepLink = it)
                        }
                    }
                }
            }
            LaunchedEffect(pendingTileDirectReplyRoomId) {
                pendingTileDirectReplyRoomId?.let { pendingRoomId ->
                    pendingTileDirectReplyRoomId = null
                    val roomId = pendingRoomId
                    openRoomAtBottom(roomId, true)
                    launchDictation { dictated ->
                        if (!dictated.isNullOrBlank()) {
                            scope.launch {
                                runCatching {
                                    bridge.sendTextWithLocalEcho(
                                        roomId = roomId,
                                        text = dictated,
                                        source = WatchSendSource.DICTATION,
                                    )
                                }.onFailure {
                                    transientErrorMessage = this@WearMainActivity.watchCommandErrorMessage(
                                        it,
                                        R.string.watch_error_send_failed,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            LaunchedEffect(pendingTileReadLatest) {
                val pending = pendingTileReadLatest ?: return@LaunchedEffect
                pendingTileReadLatest = null
                pending.let {
                    if (pending.previewText.isNullOrBlank()) {
                        openRoomAtBottom(pending.roomId, true)
                    } else {
                        tileActionTtsProvider().speak(pending.previewText)
                    }
                }
            }
            LaunchedEffect(transientErrorMessage) {
                if (transientErrorMessage != null) {
                    delay(4_000L)
                    transientErrorMessage = null
                }
            }
            WearAppTheme {
                AppScaffold {
                    Box {
                        SwipeDismissableNavHost(navController = nav, startDestination = "favorites") {
                            composable("favorites") {
                                val settings by bridge.companionSettings.collectAsState()
                                val scope = rememberCoroutineScope()
                                val ttsProvider = rememberWearTextToSpeechProvider()
                                FavoritesScreen(
                                    bridge = bridge,
                                    onRoomSelected = { roomId -> openRoomAtBottom(roomId, false) },
                                    onLongPressRoom = { room ->
                                        when (settings.longPressConversationAction) {
                                            WatchLongPressConversationAction.READ_LATEST -> {
                                                room.lastPreviewText?.let { ttsProvider().speak(it) }
                                            }
                                            WatchLongPressConversationAction.QUICK_REPLY_EMOJI -> {
                                                openLatestMessageOrRoom(room.roomId)
                                            }
                                            WatchLongPressConversationAction.QUICK_REPLY_TEXT -> {
                                                launchDictation { dictated ->
                                                    if (!dictated.isNullOrBlank()) {
                                                        scope.launch {
                                                            runCatching {
                                                                bridge.sendTextWithLocalEcho(
                                                                    roomId = room.roomId,
                                                                    text = dictated,
                                                                    source = WatchSendSource.DICTATION,
                                                                )
                                                            }.onFailure {
                                                                transientErrorMessage = this@WearMainActivity.watchCommandErrorMessage(
                                                                    it,
                                                                    R.string.watch_error_send_failed,
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            WatchLongPressConversationAction.QUICK_REPLY_VOICE -> {
                                                startActivity(
                                                    buildVoiceRecorderIntent(
                                                        context = this@WearMainActivity,
                                                        roomId = room.roomId,
                                                        roomDisplayName = room.displayName,
                                                    ),
                                                )
                                            }
                                            WatchLongPressConversationAction.OPEN_LATEST -> {
                                                openLatestMessageOrRoom(room.roomId)
                                            }
                                        }
                                    },
                                    onError = { transientErrorMessage = it },
                                    requestedRoomCount = favoritesRequestedRoomCount,
                                    restoredPage = favoritesRestoredPage.takeIf { it >= 0 },
                                    savedFavoriteListPosition = favoritesListPositions[FAVORITES_PAGE_KEY],
                                    savedRecentListPosition = favoritesListPositions[RECENTS_PAGE_KEY],
                                    onRequestedRoomCountChange = { favoritesRequestedRoomCount = it.coerceAtLeast(favoritesRequestedRoomCount) },
                                    onPageChanged = { favoritesRestoredPage = it },
                                    onFavoriteListPositionChange = { favoritesListPositions[FAVORITES_PAGE_KEY] = it },
                                    onRecentListPositionChange = { favoritesListPositions[RECENTS_PAGE_KEY] = it },
                                )
                            }
                            composable("room?roomId={roomId}") { entry ->
                                val roomId = entry.arguments?.getString("roomId")?.let(Uri::decode) ?: return@composable
                                val roomScrollRequest = pendingRoomScrollRequest?.takeIf { it.roomId == roomId }
                                RoomScreen(
                                    bridge = bridge,
                                    roomId = roomId,
                                    activity = this@WearMainActivity,
                                    onOpenThread = { rootId ->
                                        nav.navigate(threadRoute(roomId = roomId, rootId = rootId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onMessageSelected = { eventId ->
                                        nav.navigate(messageRoute(roomId = roomId, eventId = eventId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onReactionsSelected = { eventId ->
                                        nav.navigate(reactionDetailsRoute(roomId = roomId, eventId = eventId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    scrollRequestId = roomScrollRequest?.requestId,
                                    scrollToEventId = roomScrollRequest?.targetEventId,
                                    forceScrollToBottom = roomScrollRequest?.forceScrollToBottom == true,
                                    onScrollRequestHandled = { requestId ->
                                        if (pendingRoomScrollRequest?.requestId == requestId) {
                                            pendingRoomScrollRequest = null
                                        }
                                    },
                                    savedListPosition = roomListPositions[roomId],
                                    onListPositionChange = { roomListPositions[roomId] = it },
                                    onPageChange = { page ->
                                        // Optional: track page state per room if needed
                                    },
                                    onError = { transientErrorMessage = it },
                                )
                            }
                            composable("message?roomId={roomId}&eventId={eventId}&threadRootId={threadRootId}") { entry ->
                                val roomId = entry.arguments?.getString("roomId")?.let(Uri::decode) ?: return@composable
                                val eventId = entry.arguments?.getString("eventId")?.let(Uri::decode) ?: return@composable
                                val threadRootEventId = entry.arguments?.getString("threadRootId")
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let(Uri::decode)
                                MessageDetailScreen(
                                    bridge = bridge,
                                    roomId = roomId,
                                    eventId = eventId,
                                    threadRootEventId = threadRootEventId,
                                    activity = this@WearMainActivity,
                                    onOpenThread = { rootId ->
                                        nav.navigate(threadRoute(roomId = roomId, rootId = rootId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenImage = { imageEventId ->
                                        nav.navigate(imageRoute(roomId = roomId, eventId = imageEventId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onShowReactionDetails = {
                                        nav.navigate(reactionDetailsRoute(roomId = roomId, eventId = eventId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onReplySent = { sourceEventId, sourceWasLastMessage ->
                                        if (threadRootEventId == null) {
                                            pendingRoomScrollRequest = PendingRoomScrollRequest(
                                                roomId = roomId,
                                                targetEventId = sourceEventId.takeUnless { sourceWasLastMessage },
                                                forceScrollToBottom = sourceWasLastMessage,
                                            )
                                        } else {
                                            pendingThreadScrollRequest = PendingThreadScrollRequest(
                                                roomId = roomId,
                                                threadRootEventId = threadRootEventId,
                                                forceScrollToBottom = true,
                                            )
                                        }
                                        nav.popBackStack()
                                    },
                                    onError = { transientErrorMessage = it },
                                )
                            }
                            composable("image?roomId={roomId}&eventId={eventId}") { entry ->
                                val roomId = entry.arguments?.getString("roomId")?.let(Uri::decode) ?: return@composable
                                val eventId = entry.arguments?.getString("eventId")?.let(Uri::decode) ?: return@composable
                                ImageViewerScreen(
                                    bridge = bridge,
                                    roomId = roomId,
                                    eventId = eventId,
                                )
                            }
                            composable("reactions?roomId={roomId}&eventId={eventId}&threadRootId={threadRootId}") { entry ->
                                val roomId = entry.arguments?.getString("roomId")?.let(Uri::decode) ?: return@composable
                                val eventId = entry.arguments?.getString("eventId")?.let(Uri::decode) ?: return@composable
                                val threadRootEventId = entry.arguments?.getString("threadRootId")
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let(Uri::decode)
                                ReactionDetailsScreen(
                                    bridge = bridge,
                                    roomId = roomId,
                                    eventId = eventId,
                                    threadRootEventId = threadRootEventId,
                                )
                            }
                            composable("thread?roomId={roomId}&rootId={rootId}") { entry ->
                                val roomId = entry.arguments?.getString("roomId")?.let(Uri::decode) ?: return@composable
                                val rootId = entry.arguments?.getString("rootId")?.let(Uri::decode) ?: return@composable
                                val threadScrollRequest = pendingThreadScrollRequest
                                    ?.takeIf { it.roomId == roomId && it.threadRootEventId == rootId }
                                ThreadScreen(
                                    bridge = bridge,
                                    roomId = roomId,
                                    threadRootEventId = rootId,
                                    activity = this@WearMainActivity,
                                    onMessageSelected = { eventId ->
                                        nav.navigate(messageRoute(roomId = roomId, eventId = eventId, threadRootEventId = rootId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onReactionsSelected = { eventId ->
                                        nav.navigate(reactionDetailsRoute(roomId = roomId, eventId = eventId, threadRootEventId = rootId)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    scrollRequestId = threadScrollRequest?.requestId,
                                    forceScrollToBottom = threadScrollRequest?.forceScrollToBottom == true,
                                    onScrollRequestHandled = { requestId ->
                                        if (pendingThreadScrollRequest?.requestId == requestId) {
                                            pendingThreadScrollRequest = null
                                        }
                                    },
                                    savedListPosition = threadListPositions["$roomId/$rootId"],
                                    onListPositionChange = { threadListPositions["$roomId/$rootId"] = it },
                                    onError = { transientErrorMessage = it },
                                )
                            }
                        }
                    }

                    if (notificationPermissionState != WearNotificationPermissionState.Granted) {
                        NotificationPermissionPrompt(
                            state = notificationPermissionState,
                            onRequestPermission = { requestNotificationPermissionIfNeeded(force = true) },
                            onOpenSettings = ::openNotificationSettings,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }

                    inAppMessageNotification?.let { notification ->
                        InAppMessageNotificationBanner(
                            notification = notification,
                            onClick = {
                                inAppMessageNotification = null
                                val deepLink = notification.toDeepLink()
                                prepareDeepLinkBackStackScroll(deepLink)
                                navigateFromRoot(nav = nav, deepLink = deepLink)
                            },
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    }

                    transientErrorMessage?.let { message ->
                        Text(
                            text = message,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(horizontal = 16.dp, vertical = 10.dp)
                                .background(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationPermissionState()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        WearTextToSpeech.pauseAll()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // When already running and a notification opens us, store deep link for next recomposition.
        pendingDeepLink = consumePendingDeepLink(intent)
        pendingTileDirectReplyRoomId = consumePendingTileDirectReplyRoomId(intent)
        pendingTileReadLatest = consumePendingTileReadLatest(intent)
    }

    private fun refreshNotificationPermissionState() {
        val permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val notificationsEnabled = NotificationManagerCompat.from(this).areNotificationsEnabled()
        notificationPermissionState = resolveWearNotificationPermissionState(
            sdkInt = Build.VERSION.SDK_INT,
            permissionGranted = permissionGranted,
            notificationsEnabled = notificationsEnabled,
        )
    }

    private fun requestNotificationPermissionIfNeeded(force: Boolean = false) {
        if (notificationPermissionState != WearNotificationPermissionState.NeedsRuntimePermission) return
        if (!force && hasRequestedNotificationPermissionThisSession) return
        hasRequestedNotificationPermissionThisSession = true
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        val notificationSettingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))

        try {
            startActivity(notificationSettingsIntent)
        } catch (_: ActivityNotFoundException) {
            startActivity(appDetailsIntent)
        }
    }

    private fun prepareDeepLinkBackStackScroll(deepLink: WearCompanionDeepLink) {
        roomListPositions.remove(deepLink.roomId)
        pendingRoomScrollRequest = PendingRoomScrollRequest(
            roomId = deepLink.roomId,
            forceScrollToBottom = true,
        )
        deepLink.threadRootEventId?.let { threadRootEventId ->
            threadListPositions.remove("${deepLink.roomId}/$threadRootEventId")
            pendingThreadScrollRequest = PendingThreadScrollRequest(
                roomId = deepLink.roomId,
                threadRootEventId = threadRootEventId,
                forceScrollToBottom = true,
            )
        }
    }

    private data class PendingRoomScrollRequest(
        val roomId: String,
        val requestId: Long = System.currentTimeMillis(),
        val targetEventId: String? = null,
        val forceScrollToBottom: Boolean = false,
    )

    private data class PendingThreadScrollRequest(
        val roomId: String,
        val threadRootEventId: String,
        val requestId: Long = System.currentTimeMillis(),
        val forceScrollToBottom: Boolean = false,
    )
}

private const val FAVORITES_PAGE_KEY = "favorites"
private const val RECENTS_PAGE_KEY = "recents"

private fun reactionDetailsRoute(roomId: String, eventId: String, threadRootEventId: String? = null): String =
    "reactions?roomId=${Uri.encode(roomId)}&eventId=${Uri.encode(eventId)}&threadRootId=${Uri.encode(threadRootEventId.orEmpty())}"

@Composable
private fun WearMainActivity.rememberWearTextToSpeechProvider(): () -> WearTextToSpeech {
    var textToSpeech by remember { mutableStateOf<WearTextToSpeech?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            textToSpeech?.shutdown()
        }
    }
    return remember {
        {
            textToSpeech ?: WearTextToSpeech(this).also { textToSpeech = it }
        }
    }
}

internal enum class WearNotificationPermissionState {
    Granted,
    NeedsRuntimePermission,
    DisabledInSettings,
}

internal fun resolveWearNotificationPermissionState(
    sdkInt: Int,
    permissionGranted: Boolean,
    notificationsEnabled: Boolean,
): WearNotificationPermissionState {
    return when {
        sdkInt >= Build.VERSION_CODES.TIRAMISU && !permissionGranted -> WearNotificationPermissionState.NeedsRuntimePermission
        !notificationsEnabled -> WearNotificationPermissionState.DisabledInSettings
        else -> WearNotificationPermissionState.Granted
    }
}

private const val IN_APP_NOTIFICATION_DURATION_MS = 5_000L
private const val MAX_IN_APP_NOTIFICATION_AGE_MS = 2 * 60 * 1_000L

internal fun isConversationOrThreadRoute(route: String?): Boolean =
    route?.startsWith("room?") == true || route?.startsWith("thread?") == true

internal fun shouldShowInAppNotification(
    notification: WatchMessageNotification,
    nowMs: Long = System.currentTimeMillis(),
): Boolean = notification.timestampMs in (nowMs - MAX_IN_APP_NOTIFICATION_AGE_MS)..(nowMs + 10_000L)

internal fun WatchMessageNotification.toDeepLink(): WearCompanionDeepLink = WearCompanionDeepLink(
    roomId = roomId,
    eventId = eventId,
    threadRootEventId = threadRootEventId,
)

@Composable
private fun InAppMessageNotificationBanner(
    notification: WatchMessageNotification,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val title = notification.senderDisplayName
        ?.takeIf { it.isNotBlank() }
        ?: notification.roomDisplayName.takeIf { it.isNotBlank() }
        ?: notification.roomId
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 11.sp,
                lineHeight = 13.sp,
            ),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
        notification.bodyText?.takeIf { it.isNotBlank() }?.let { body ->
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun NotificationPermissionPrompt(
    state: WearNotificationPermissionState,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val messageResId: Int
    val actionResId: Int
    val action: () -> Unit

    when (state) {
        WearNotificationPermissionState.Granted -> return
        WearNotificationPermissionState.NeedsRuntimePermission -> {
            messageResId = R.string.screen_wear_notifications_permission_message
            actionResId = R.string.screen_wear_notifications_action_allow
            action = onRequestPermission
        }
        WearNotificationPermissionState.DisabledInSettings -> {
            messageResId = R.string.screen_wear_notifications_settings_message
            actionResId = R.string.screen_wear_notifications_action_settings
            action = onOpenSettings
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(16.dp),
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(messageResId),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            modifier = Modifier.fillMaxWidth(),
            onClick = action,
        ) {
            Text(
                text = stringResource(actionResId),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun roomRoute(roomId: String): String = "room?roomId=${Uri.encode(roomId)}"

private fun messageRoute(
    roomId: String,
    eventId: String,
    threadRootEventId: String? = null,
): String = "message?roomId=${Uri.encode(roomId)}&eventId=${Uri.encode(eventId)}&threadRootId=${Uri.encode(threadRootEventId.orEmpty())}"

private fun imageRoute(roomId: String, eventId: String): String =
    "image?roomId=${Uri.encode(roomId)}&eventId=${Uri.encode(eventId)}"

private fun threadRoute(roomId: String, rootId: String): String =
    "thread?roomId=${Uri.encode(roomId)}&rootId=${Uri.encode(rootId)}"

private fun navigateFromRoot(
    nav: androidx.navigation.NavHostController,
    deepLink: WearCompanionDeepLink,
) {
    wearDeepLinkBackStackRoutes(deepLink).forEachIndexed { index, route ->
        nav.navigate(route) {
            if (index == 0) {
                popUpTo("favorites") {
                    inclusive = false
                    saveState = false
                }
            }
            launchSingleTop = false
            restoreState = false
        }
    }
}

internal class DictationLaunchGate {
    private var inFlight = false

    fun tryStart(): Boolean {
        if (inFlight) return false
        inFlight = true
        return true
    }

    fun finish() {
        inFlight = false
    }
}

internal fun wearDeepLinkBackStackRoutes(deepLink: WearCompanionDeepLink): List<String> {
    return buildList {
        add(roomRoute(deepLink.roomId))
        deepLink.threadRootEventId?.let { rootId ->
            add(threadRoute(roomId = deepLink.roomId, rootId = rootId))
        }
        deepLink.eventId?.let { eventId ->
            add(
                messageRoute(
                    roomId = deepLink.roomId,
                    eventId = eventId,
                    threadRootEventId = deepLink.threadRootEventId,
                ),
            )
        }
    }
}
