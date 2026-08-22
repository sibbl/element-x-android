/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.wearapp.ui.thread

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.element.android.watchbridge.contract.WatchSendSource
import io.element.android.watchbridge.contract.WatchSync
import io.element.android.watchbridge.contract.WatchThreadItem
import io.element.android.watchbridge.contract.WatchTimelineItem
import io.element.android.watchbridge.contract.WatchTimelineItemKind
import io.element.android.wearapp.R
import io.element.android.wearapp.audio.WearTextToSpeech
import io.element.android.wearapp.bridge.WearBridgeClient
import io.element.android.wearapp.ui.WearMainActivity
import io.element.android.wearapp.ui.common.watchCommandErrorMessage
import io.element.android.wearapp.ui.favorites.SavedScalingListPosition
import io.element.android.wearapp.ui.room.RoomView
import io.element.android.wearapp.ui.room.aRoomViewState
import io.element.android.wearapp.ui.room.displayText
import io.element.android.wearapp.ui.room.hasTextForTts
import io.element.android.wearapp.ui.voice.VoiceRecorderActivity
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch

@Composable
fun ThreadScreen(
    bridge: WearBridgeClient,
    roomId: String,
    threadRootEventId: String,
    activity: WearMainActivity,
    onMessageSelected: (String) -> Unit = {},
    onReactionsSelected: (String) -> Unit = {},
    scrollRequestId: Long? = null,
    forceScrollToBottom: Boolean = false,
    onScrollRequestHandled: (Long) -> Unit = {},
    savedListPosition: SavedScalingListPosition? = null,
    onListPositionChange: (SavedScalingListPosition) -> Unit = {},
    onError: (String) -> Unit = {},
) {
    val cachedItems = remember(roomId, threadRootEventId) {
        bridge.getCachedThread(roomId, threadRootEventId)
    }
    var items by remember(roomId, threadRootEventId) { mutableStateOf(cachedItems) }
    var hasReceivedDelta by remember(roomId, threadRootEventId) {
        mutableStateOf(
            bridge.hasCachedThreadSnapshot(roomId, threadRootEventId) || cachedItems.isNotEmpty(),
        )
    }
    var initialBottomScrollRequestId by remember(roomId, threadRootEventId, savedListPosition) {
        mutableStateOf(System.currentTimeMillis().takeIf { savedListPosition == null })
    }
    val scope = rememberCoroutineScope()
    val tts = remember { WearTextToSpeech(activity) }
    DisposableEffect(tts) {
        onDispose {
            tts.shutdown()
        }
    }

    val favorites by bridge.favorites.collectAsState()
    val roomDisplayName = favorites.firstOrNull { it.roomId == roomId }?.displayName ?: ""

    DisposableEffect(bridge, roomId, threadRootEventId) {
        onDispose {
            bridge.unsubscribeThread(roomId, threadRootEventId)
        }
    }

    LaunchedEffect(roomId, threadRootEventId) {
        runCatching {
            bridge.ensureThreadSubscription(
                roomId = roomId,
                threadRootEventId = threadRootEventId,
            )
        }.onFailure {
            onError(activity.watchCommandErrorMessage(it, R.string.watch_error_open_thread_failed))
        }
        bridge.syncEvents.filterIsInstance<WatchSync.ThreadDelta>()
            .filter { delta -> delta.roomId == roomId && delta.threadRootEventId == threadRootEventId }
            .collect {
                hasReceivedDelta = true
                items = bridge.getCachedThread(roomId, threadRootEventId)
            }
    }

    val timelineItems = items.map { it.toTimelineItem() }
    val header = buildString {
        append(stringResource(R.string.thread))
        if (roomDisplayName.isNotBlank()) append(" · ").append(roomDisplayName)
    }

    RoomView(
        state = aRoomViewState(
            timelineKey = "$roomId/$threadRootEventId",
            displayName = header,
            items = timelineItems,
            composerContextLabel = null,
            isLoading = !hasReceivedDelta,
            emptyText = stringResource(R.string.screen_thread_empty_messages),
            scrollRequestId = scrollRequestId ?: initialBottomScrollRequestId,
            forceScrollToBottom = forceScrollToBottom || initialBottomScrollRequestId != null,
        ),
        onMessageSelected = onMessageSelected,
        onReactionsSelected = onReactionsSelected,
        // No nested-thread navigation inside a thread.
        onOpenThread = null,
        onScrollRequestHandled = { requestId ->
            if (initialBottomScrollRequestId == requestId) {
                initialBottomScrollRequestId = null
            } else {
                onScrollRequestHandled(requestId)
            }
        },
        savedListPosition = savedListPosition,
        onListPositionChange = onListPositionChange,
        mediaPreviewFlowProvider = bridge::mediaPreviewFlow,
        onRequestMediaPreview = bridge::requestMediaPreview,
        onLongPressMessage = { item ->
            if (item.hasTextForTts()) {
                tts.speak(item.displayText())
            }
        },
        onReact = {
            timelineItems.lastOrNull()?.let { lastItem ->
                onMessageSelected(lastItem.eventId)
            }
        },
        onReply = {
            activity.launchDictation { dictated ->
                if (!dictated.isNullOrBlank()) {
                    scope.launch {
                        runCatching {
                            bridge.sendTextWithLocalEcho(
                                roomId = roomId,
                                threadRootEventId = threadRootEventId,
                                text = dictated,
                                source = WatchSendSource.DICTATION,
                            )
                        }.onFailure {
                            onError(activity.watchCommandErrorMessage(it, R.string.watch_error_send_failed))
                        }
                    }
                }
            }
        },
        onVoice = {
            activity.startActivity(
                Intent(activity, VoiceRecorderActivity::class.java)
                    .putExtra("roomId", roomId)
                    .putExtra("roomDisplayName", roomDisplayName)
                    .putExtra("threadRootEventId", threadRootEventId),
            )
        },
    )
}

internal fun WatchThreadItem.toTimelineItem(): WatchTimelineItem = WatchTimelineItem(
    eventId = eventId,
    roomId = roomId,
    senderId = senderId,
    senderDisplayName = senderDisplayName,
    timestampMs = timestampMs,
    kind = kind,
    bodyText = bodyText,
    formattedText = formattedText,
    isOwn = isOwn,
    isEdited = false,
    hasThread = false,
    threadRootEventId = threadRootEventId,
    threadReplyCount = 0,
    reactions = reactions,
    voiceMessageMeta = voiceMessageMeta,
    mediaPreview = mediaPreview,
    readableByTts = kind in setOf(WatchTimelineItemKind.TEXT, WatchTimelineItemKind.EMOTE, WatchTimelineItemKind.NOTICE),
    threadLastReplyText = null,
)
