/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.push.impl.notifications.conversations

import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import coil3.ImageLoader
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import io.element.android.features.lockscreen.api.LockScreenService
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.core.coroutine.withPreviousValue
import io.element.android.libraries.core.extensions.runCatchingExceptions
import io.element.android.libraries.designsystem.components.avatar.AvatarData
import io.element.android.libraries.designsystem.components.avatar.AvatarSize
import io.element.android.libraries.di.annotations.AppCoroutineScope
import io.element.android.libraries.di.annotations.ApplicationContext
import io.element.android.libraries.matrix.api.MatrixClientProvider
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.room.CurrentUserMembership
import io.element.android.libraries.matrixmedia.api.AVATAR_THUMBNAIL_SIZE_IN_PIXEL
import io.element.android.libraries.matrixmedia.api.ImageLoaderHolder
import io.element.android.libraries.push.api.notifications.NotificationBitmapLoader
import io.element.android.libraries.push.api.notifications.conversations.NotificationConversationService
import io.element.android.libraries.push.api.notifications.conversations.NotificationConversationShortcutRoom
import io.element.android.libraries.push.impl.intent.IntentProvider
import io.element.android.libraries.push.impl.notifications.shortcut.createShortcutId
import io.element.android.libraries.push.impl.notifications.shortcut.filterBySession
import io.element.android.libraries.sessionstorage.api.observer.SessionListener
import io.element.android.libraries.sessionstorage.api.observer.SessionObserver
import io.element.android.libraries.ui.strings.CommonStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Category shared with the `<share-target>` in `app/src/main/res/xml/shortcuts.xml`. The system only offers a shortcut
 * in the Direct Share row of the share sheet when the two match, so the literal has to be kept in step with that file.
 */
private const val SHARE_TARGET_CATEGORY = "io.element.android.category.SHARE_TARGET"

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class DefaultNotificationConversationService(
    @ApplicationContext private val context: Context,
    private val intentProvider: IntentProvider,
    private val bitmapLoader: NotificationBitmapLoader,
    private val matrixClientProvider: MatrixClientProvider,
    private val imageLoaderHolder: ImageLoaderHolder,
    private val lockScreenService: LockScreenService,
    sessionObserver: SessionObserver,
    @AppCoroutineScope private val coroutineScope: CoroutineScope,
    private val dispatchers: CoroutineDispatchers,
) : NotificationConversationService {
    private val pinnedRefreshMutex = Mutex()
    private val isRequestPinShortcutSupported = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    init {
        sessionObserver.addListener(object : SessionListener {
            override suspend fun onSessionDeleted(userId: String, wasLastSession: Boolean) {
                onSessionLogOut(SessionId(userId))
            }
        })

        lockScreenService.isPinSetup()
            .withPreviousValue()
            .onEach { (hadPinCode, hasPinCode) ->
                if (hadPinCode != true && hasPinCode) {
                    withContext(dispatchers.io) {
                        pinnedRefreshMutex.withLock {
                            clearShortcuts()
                            restoreGenericPinnedIcons()
                        }
                    }
                }
            }
            .launchIn(coroutineScope)
    }

    override suspend fun onSendMessage(
        sessionId: SessionId,
        roomId: RoomId,
        roomName: String?,
        roomIsDirect: Boolean,
        roomAvatarUrl: String?,
    ) {
        if (lockScreenService.isPinSetup().first()) {
            // We don't create shortcuts when a pin code is set for privacy reasons
            return
        }

        val categories = setOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) ShortcutInfo.SHORTCUT_CATEGORY_CONVERSATION else null,
            SHARE_TARGET_CATEGORY,
        )

        val client = matrixClientProvider.getOrRestore(sessionId).getOrNull() ?: return
        val imageLoader = imageLoaderHolder.get(client)

        val shortcutInfo = createShortcutInfo(
            sessionId = sessionId,
            roomId = roomId,
            roomName = roomName,
            roomIsDirect = roomIsDirect,
            roomAvatarUrl = roomAvatarUrl,
            imageLoader = imageLoader,
            categories = categories,
        ) ?: return

        runCatchingExceptions {
            publishPublicShortcutChange(sessionId) { ShortcutManagerCompat.pushDynamicShortcut(context, shortcutInfo) }
        }
            .onFailure {
                Timber.e(it, "Failed to create shortcut for room $roomId in session $sessionId")
            }
    }

    override suspend fun onRecentRoomsChanged(
        sessionId: SessionId,
        rooms: List<NotificationConversationShortcutRoom>,
    ) {
        if (lockScreenService.isPinSetup().first()) {
            // We don't create shortcuts when a pin code is set for privacy reasons
            return
        }

        val maxShortcutCount = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context).coerceAtLeast(0)
        if (maxShortcutCount == 0) {
            publishPublicShortcutChange(sessionId) { clearShortcuts() }
            return
        }

        val categories = setOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) ShortcutInfo.SHORTCUT_CATEGORY_CONVERSATION else null
        )
        val client = matrixClientProvider.getOrRestore(sessionId).getOrNull() ?: return
        val imageLoader = imageLoaderHolder.get(client)
        val shortcutInfos = rooms
            .distinctBy { it.roomId }
            .take(maxShortcutCount)
            .mapIndexedNotNull { rank, room ->
                createShortcutInfo(
                    sessionId = sessionId,
                    roomId = room.roomId,
                    roomName = room.roomName,
                    roomIsDirect = room.roomIsDirect,
                    roomAvatarUrl = room.roomAvatarUrl,
                    imageLoader = imageLoader,
                    categories = categories,
                    rank = rank,
                )
            }

        // A temporary media outage must not replace good launcher icons with the app icon.
        if (rooms.isNotEmpty() && shortcutInfos.isEmpty()) return
        runCatchingExceptions {
            publishPublicShortcutChange(sessionId) { ShortcutManagerCompat.setDynamicShortcuts(context, shortcutInfos) }
        }.onFailure {
            Timber.e(it, "Failed to update recent room shortcuts for session $sessionId")
        }
    }

    private suspend fun publishPublicShortcutChange(sessionId: SessionId, publish: () -> Unit) {
        withContext(dispatchers.io) {
            pinnedRefreshMutex.withLock {
                if (mayPublishRoomIcons(sessionId)) publish()
            }
        }
    }

    private suspend fun mayPublishRoomIcons(sessionId: SessionId): Boolean =
        !lockScreenService.isPinSetup().first() && matrixClientProvider.getOrNull(sessionId) != null

    override suspend fun onLeftRoom(sessionId: SessionId, roomId: RoomId) {
        removeRoomShortcuts(
            listOf(createShortcutId(sessionId, roomId)),
            CommonStrings.common_android_shortcuts_remove_reason_left_room,
        )
    }

    override suspend fun onAvailableRoomsChanged(sessionId: SessionId, roomIds: Set<RoomId>) {
        val shortcutIdsToRemove = withContext(dispatchers.io) {
            runCatchingExceptions {
                val joinedIds = roomIds.mapTo(mutableSetOf()) { createShortcutId(sessionId, it) }
                getSessionShortcuts(sessionId).map { it.id }.filterNot { it in joinedIds }
            }.onFailure { Timber.e(it, "Failed to get shortcuts for session $sessionId") }.getOrNull().orEmpty()
        }
        removeRoomShortcuts(shortcutIdsToRemove, CommonStrings.common_android_shortcuts_remove_reason_left_room)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            refreshPinnedRoomIcons(sessionId, roomIds)
        }
    }

    private fun getSessionShortcuts(sessionId: SessionId) = ShortcutManagerCompat.getShortcuts(
        context,
        ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_PINNED,
    ).filterBySession(sessionId)

    private suspend fun removeRoomShortcuts(ids: List<String>, reason: Int) {
        if (ids.isEmpty()) return
        withContext(dispatchers.io) {
            pinnedRefreshMutex.withLock {
                restoreGenericPinnedIcons(ids)
                runCatchingExceptions {
                    ShortcutManagerCompat.removeDynamicShortcuts(context, ids)
                    if (isRequestPinShortcutSupported) {
                        ShortcutManagerCompat.disableShortcuts(context, ids, context.getString(reason))
                    }
                }.onFailure { Timber.e(it, "Failed to remove conversation shortcuts") }
            }
        }
    }

    // Disabled pins can remain visible in a launcher. Never leave a newly published face on them.
    private suspend fun restoreGenericPinnedIcons(ids: List<String>? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val appIcon = context.applicationInfo.icon
        if (appIcon == 0) return
        runCatchingExceptions {
            val manager = context.getSystemService(ShortcutManager::class.java) ?: return@runCatchingExceptions
            val updates = manager.pinnedShortcuts.filter { shortcut ->
                !shortcut.isImmutable && shortcut.id.startsWith("@") && "-!" in shortcut.id && (ids == null || shortcut.id in ids)
            }.map { shortcut ->
                ShortcutInfo.Builder(context, shortcut.id).setIcon(Icon.createWithResource(context, appIcon)).build()
            }
            updatePinnedIcons(manager, updates) { true }
        }.onFailure { Timber.w(it, "Unable to hide pinned conversation avatars") }
    }

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    private suspend fun updatePinnedIcons(
        manager: ShortcutManager,
        updates: List<ShortcutInfo>,
        canUpdate: suspend () -> Boolean,
    ) {
        if (updates.isEmpty() || !canUpdate()) return
        if (!manager.updateShortcuts(updates)) {
            delay(400.milliseconds)
            if (canUpdate() && !manager.updateShortcuts(updates)) {
                Timber.w("Android rate-limited an update of pinned conversation icons")
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    private suspend fun refreshPinnedRoomIcons(sessionId: SessionId, roomIds: Set<RoomId>) {
        withContext(dispatchers.io) {
            pinnedRefreshMutex.withLock {
                if (lockScreenService.isPinSetup().first()) {
                    // A previous scrub may have been throttled while the app was in the background.
                    restoreGenericPinnedIcons()
                    return@withLock
                }
                if (roomIds.isEmpty()) return@withLock
                runCatchingExceptions {
                    val manager = context.getSystemService(ShortcutManager::class.java) ?: return@runCatchingExceptions
                    val roomsByShortcutId = roomIds.associateBy { createShortcutId(sessionId, it) }
                    val pinnedRooms = manager.pinnedShortcuts.mapNotNull { shortcut ->
                        if (!shortcut.isEnabled || shortcut.isImmutable) return@mapNotNull null
                        roomsByShortcutId[shortcut.id]?.let { shortcut to it }
                    }
                    if (pinnedRooms.isEmpty()) return@runCatchingExceptions
                    val client = matrixClientProvider.getOrRestore(sessionId).getOrNull() ?: return@runCatchingExceptions
                    val imageLoader = imageLoaderHolder.get(client)
                    val iconSize = manager.iconMaxWidth.toLong().coerceAtLeast(AVATAR_THUMBNAIL_SIZE_IN_PIXEL)
                    val concurrency = Semaphore(3)
                    val updates = pinnedRooms.map { (shortcut, roomId) ->
                        async {
                            concurrency.withPermit {
                                runCatchingExceptions {
                                    withTimeoutOrNull(5.seconds) {
                                        val info = client.getRoomInfo(roomId).getOrNull() ?: return@withTimeoutOrNull null
                                        if (info.isSpace || info.currentUserMembership != CurrentUserMembership.JOINED) return@withTimeoutOrNull null
                                        val otherMemberAvatar = if (info.isDm) {
                                            client.getRoom(roomId)?.use { it.getDirectRoomMember()?.avatarUrl }
                                                ?: info.heroes.firstOrNull { it.userId != sessionId && it.avatarUrl != null }?.avatarUrl
                                        } else {
                                            null
                                        }
                                        val avatarData = AvatarData(
                                            id = roomId.value,
                                            name = info.name ?: shortcut.shortLabel?.toString() ?: roomId.value,
                                            url = otherMemberAvatar ?: info.avatarUrl,
                                            size = AvatarSize.RoomDetailsHeader,
                                        )
                                        val bitmap = bitmapLoader.getRoomBitmap(avatarData, imageLoader, iconSize)
                                            ?: return@withTimeoutOrNull null // Keep the existing icon if a download fails.
                                        // Update only the icon. Pinned IDs, deep links, labels and positions stay intact.
                                        ShortcutInfo.Builder(context, shortcut.id)
                                            .setIcon(Icon.createWithBitmap(bitmap))
                                            .build()
                                    }
                                }.onFailure { Timber.w(it, "Unable to load a pinned conversation avatar") }.getOrNull()
                            }
                        }
                    }.awaitAll().filterNotNull()
                    updatePinnedIcons(manager, updates) { mayPublishRoomIcons(sessionId) }
                }.onFailure { Timber.w(it, "Unable to refresh pinned conversation icons") }
            }
        }
    }

    private fun clearShortcuts() {
        runCatchingExceptions {
            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        }.onFailure {
            Timber.e(it, "Failed to clear all shortcuts")
        }
    }

    private suspend fun onSessionLogOut(sessionId: SessionId) {
        val ids = withContext(dispatchers.io) {
            runCatchingExceptions { getSessionShortcuts(sessionId).map { it.id } }
                .onFailure { Timber.e(it, "Failed to get shortcuts for session $sessionId after logout") }
                .getOrNull().orEmpty()
        }
        removeRoomShortcuts(ids, CommonStrings.common_android_shortcuts_remove_reason_session_logged_out)
    }

    private suspend fun createShortcutInfo(
        sessionId: SessionId,
        roomId: RoomId,
        roomName: String?,
        roomIsDirect: Boolean,
        roomAvatarUrl: String?,
        imageLoader: ImageLoader,
        categories: Set<String>,
        rank: Int? = null,
    ): ShortcutInfoCompat? {
        val defaultShortcutIconSize = ShortcutManagerCompat.getIconMaxWidth(context)
            .coerceAtLeast(AVATAR_THUMBNAIL_SIZE_IN_PIXEL.toInt())
        val name = roomName?.takeIf { it.isNotBlank() } ?: roomId.value
        val icon = bitmapLoader.getRoomBitmap(
            avatarData = AvatarData(
                id = roomId.value,
                name = name,
                url = roomAvatarUrl,
                size = AvatarSize.RoomDetailsHeader,
            ),
            imageLoader = imageLoader,
            targetSize = defaultShortcutIconSize.toLong()
        )?.let(IconCompat::createWithBitmap) ?: return null

        val conversationPerson = Person.Builder()
            .setName(name)
            .setIcon(icon)
            .setKey(roomId.value)
            .build()

        return ShortcutInfoCompat.Builder(context, createShortcutId(sessionId, roomId))
            .setShortLabel(name)
            .setIcon(icon)
            .setPerson(conversationPerson)
            .setIntent(intentProvider.getViewRoomIntent(sessionId, roomId, threadId = null, eventId = null))
            .setCategories(categories)
            .setLongLived(true)
            .let { builder ->
                when (roomIsDirect) {
                    true -> builder.addCapabilityBinding("actions.intent.SEND_MESSAGE")
                    false -> builder.addCapabilityBinding("actions.intent.SEND_MESSAGE", "message.recipient.@type", listOf("Audience"))
                }
            }
            .let { builder ->
                if (rank == null) {
                    builder
                } else {
                    builder.setRank(rank)
                }
            }
            .build()
    }
}
