/*
 * Copyright (c) 2025 Element Creations Ltd.
 * Copyright 2025 New Vector Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.libraries.push.impl.notifications.conversations

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import io.element.android.features.lockscreen.test.FakeLockScreenService
import io.element.android.libraries.core.coroutine.CoroutineDispatchers
import io.element.android.libraries.designsystem.components.avatar.AvatarData
import io.element.android.libraries.matrix.api.core.RoomId
import io.element.android.libraries.matrix.api.core.SessionId
import io.element.android.libraries.matrix.api.core.UserId
import io.element.android.libraries.matrix.api.user.MatrixUser
import io.element.android.libraries.matrix.test.A_ROOM_ID
import io.element.android.libraries.matrix.test.A_ROOM_ID_2
import io.element.android.libraries.matrix.test.A_SESSION_ID
import io.element.android.libraries.matrix.test.A_SESSION_ID_2
import io.element.android.libraries.matrix.test.FakeMatrixClient
import io.element.android.libraries.matrix.test.FakeMatrixClientProvider
import io.element.android.libraries.matrix.test.room.aRoomInfo
import io.element.android.libraries.matrixmedia.api.AVATAR_THUMBNAIL_SIZE_IN_PIXEL
import io.element.android.libraries.matrixmedia.test.FakeImageLoaderHolder
import io.element.android.libraries.push.api.notifications.conversations.NotificationConversationShortcutRoom
import io.element.android.libraries.push.impl.notifications.factories.FakeIntentProvider
import io.element.android.libraries.push.impl.notifications.shortcut.createShortcutId
import io.element.android.libraries.push.test.notifications.push.FakeNotificationBitmapLoader
import io.element.android.libraries.sessionstorage.test.observer.FakeSessionObserver
import io.element.android.tests.testutils.robolectric.RobolectricTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class DefaultNotificationConversationServiceTest : RobolectricTest() {
    @Test
    fun `onSendMessage adds a shortcut`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val service = createService(context)

        service.onSendMessage(
            sessionId = A_SESSION_ID,
            roomId = A_ROOM_ID,
            roomName = "Room title",
            roomIsDirect = false,
            roomAvatarUrl = null,
        )

        val shortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertThat(shortcuts).isNotEmpty()
    }

    @Test
    fun `the shortcut is offered to the share sheet as a conversation`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val service = createService(context)

        service.onSendMessage(
            sessionId = A_SESSION_ID,
            roomId = A_ROOM_ID,
            roomName = "Room title",
            roomIsDirect = false,
            roomAvatarUrl = null,
        )

        val shortcut = ShortcutManagerCompat.getDynamicShortcuts(context).single()
        assertThat(shortcut.categories).containsAtLeast(
            ShortcutInfo.SHORTCUT_CATEGORY_CONVERSATION,
            // Matches the <share-target> category in app/src/main/res/xml/shortcuts.xml
            "io.element.android.category.SHARE_TARGET",
        )
    }

    @Test
    fun `onRecentRoomsChanged publishes maximum ranked shortcuts with avatars`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        val avatarRequests = mutableListOf<AvatarData>()
        val bitmapLoader = FakeNotificationBitmapLoader(
            getRoomBitmapResult = { avatarData, _, _ ->
                avatarRequests += avatarData
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
        )
        val service = createService(context, bitmapLoader = bitmapLoader)
        val maxShortcutCount = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        assertThat(maxShortcutCount).isGreaterThan(0)
        val rooms = (0 until maxShortcutCount + 2).map { index ->
            NotificationConversationShortcutRoom(
                roomId = RoomId("!recent$index:matrix.org"),
                roomName = "Recent $index",
                roomIsDirect = index % 2 == 0,
                roomAvatarUrl = "mxc://matrix.org/recent$index",
            )
        }

        service.onRecentRoomsChanged(A_SESSION_ID, rooms)

        val shortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertThat(shortcuts).hasSize(maxShortcutCount)
        assertThat(shortcuts.sortedBy { it.rank }.map { it.id }).containsExactlyElementsIn(
            rooms
                .take(maxShortcutCount)
                .map { createShortcutId(A_SESSION_ID, it.roomId) }
        ).inOrder()
        assertThat(shortcuts.sortedBy { it.rank }.map { it.rank }).containsExactlyElementsIn(0 until maxShortcutCount).inOrder()
        assertThat(avatarRequests.map { it.url }).containsExactlyElementsIn(
            rooms
                .take(maxShortcutCount)
                .map { it.roomAvatarUrl }
        ).inOrder()
    }

    @Test
    fun `onRecentRoomsChanged requests launcher icons with usable avatar size`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        val requestedSizes = mutableListOf<Long>()
        val bitmapLoader = FakeNotificationBitmapLoader(
            getRoomBitmapResult = { _, _, targetSize ->
                requestedSizes += targetSize
                Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
        )
        val service = createService(context, bitmapLoader = bitmapLoader)

        service.onRecentRoomsChanged(
            sessionId = A_SESSION_ID,
            rooms = listOf(
                NotificationConversationShortcutRoom(
                    roomId = A_ROOM_ID,
                    roomName = "Room title",
                    roomIsDirect = true,
                    roomAvatarUrl = "mxc://matrix.org/room",
                )
            ),
        )

        assertThat(requestedSizes).hasSize(1)
        assertThat(requestedSizes.single()).isAtLeast(AVATAR_THUMBNAIL_SIZE_IN_PIXEL)
    }

    @Test
    fun `onRecentRoomsChanged does not publish shortcuts when pin code is enabled`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        val lockScreenService = FakeLockScreenService()
        lockScreenService.setIsPinSetup(true)
        val service = createService(context, lockScreenService = lockScreenService)

        service.onRecentRoomsChanged(
            sessionId = A_SESSION_ID,
            rooms = listOf(
                NotificationConversationShortcutRoom(
                    roomId = A_ROOM_ID,
                    roomName = "Room title",
                    roomIsDirect = true,
                    roomAvatarUrl = "mxc://matrix.org/room",
                )
            ),
        )

        assertThat(ShortcutManagerCompat.getDynamicShortcuts(context)).isEmpty()
    }

    @Test
    fun `onLeftRoom removes a shortcut`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val service = createService(context)

        val shortcutId = createShortcutId(A_SESSION_ID, A_ROOM_ID)
        val shortcutInfo = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()

        // First we add the shortcut
        ShortcutManagerCompat.pushDynamicShortcut(context, shortcutInfo)

        assertThat(ShortcutManagerCompat.getDynamicShortcuts(context).firstOrNull()?.id).isEqualTo(shortcutId)

        service.onLeftRoom(
            sessionId = A_SESSION_ID,
            roomId = A_ROOM_ID,
        )

        // Then we check it's removed
        val shortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertThat(shortcuts).isEmpty()
    }

    @Test
    fun `onAvailableRoomsChanged keeps only the available rooms as shortcuts`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val service = createService(context)

        // We add a couple of shortcuts
        val shortcutInfoA = ShortcutInfoCompat.Builder(context, "$A_SESSION_ID-$A_ROOM_ID")
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()
        val shortcutInfoB = ShortcutInfoCompat.Builder(context, "$A_SESSION_ID-$A_ROOM_ID_2")
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()
        ShortcutManagerCompat.setDynamicShortcuts(context, listOf(shortcutInfoA, shortcutInfoB))

        assertThat(ShortcutManagerCompat.getDynamicShortcuts(context)).hasSize(2)

        service.onAvailableRoomsChanged(
            sessionId = A_SESSION_ID,
            roomIds = setOf(A_ROOM_ID),
        )

        // Then we check only the shortcuts for the matching rooms remain
        val shortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertThat(shortcuts).hasSize(1)
        assertThat(shortcuts.first().id).isEqualTo("$A_SESSION_ID-$A_ROOM_ID")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `on pin code enabled, all shortcuts are cleared`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val lockScreenService = FakeLockScreenService()
        createService(context, lockScreenService = lockScreenService)

        // Make sure the pin is disabled
        lockScreenService.setIsPinSetup(false)
        // Give the test some time to save the pin setup value
        runCurrent()

        // We add a couple of shortcuts from different sessions
        val shortcutInfoA = ShortcutInfoCompat.Builder(context, "$A_SESSION_ID-$A_ROOM_ID")
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()
        val shortcutInfoB = ShortcutInfoCompat.Builder(context, "$A_SESSION_ID_2-$A_ROOM_ID_2")
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()
        ShortcutManagerCompat.setDynamicShortcuts(context, listOf(shortcutInfoA, shortcutInfoB))
        assertThat(ShortcutManagerCompat.getDynamicShortcuts(context)).hasSize(2)

        // Enable the pin code
        lockScreenService.setIsPinSetup(true)
        // Give the test some time to save the new pin setup value
        runCurrent()

        // Then we check there are no shortcuts left from any session
        val shortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertThat(shortcuts).isEmpty()
    }

    @Test
    fun `on session logged out, all shortcuts for the session are cleared`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val sessionObserver = FakeSessionObserver()
        createService(context, sessionObserver = sessionObserver)

        // Set the initial session state
        sessionObserver.onSessionCreated(A_SESSION_ID.value)
        sessionObserver.onSessionCreated(A_SESSION_ID_2.value)

        // We add a couple of shortcuts from different sessions
        val shortcutInfoA = ShortcutInfoCompat.Builder(context, "$A_SESSION_ID-$A_ROOM_ID")
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()
        val shortcutInfoB = ShortcutInfoCompat.Builder(context, "$A_SESSION_ID_2-$A_ROOM_ID_2")
            .setShortLabel("Room title")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .build()
        ShortcutManagerCompat.setDynamicShortcuts(context, listOf(shortcutInfoA, shortcutInfoB))
        assertThat(ShortcutManagerCompat.getDynamicShortcuts(context)).hasSize(2)

        // A session is logged out
        sessionObserver.onSessionDeleted(A_SESSION_ID.value)

        // Then we check the shortcuts for the logged out session are removed, but the rest remain
        val shortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
        assertThat(shortcuts).hasSize(1)
        assertThat(shortcuts.first().id).startsWith(A_SESSION_ID_2.value)
    }

    @Test
    fun `room list refresh repairs pinned-only group and DM icons without adding dynamic shortcuts`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val manager = context.getSystemService(ShortcutManager::class.java)
        val group = pinRoom(manager, context, A_SESSION_ID, A_ROOM_ID)
        val dm = pinRoom(manager, context, A_SESSION_ID, A_ROOM_ID_2)
        val otherAccount = pinRoom(manager, context, A_SESSION_ID_2, A_ROOM_ID)
        val similarAccount = pinRoom(manager, context, SessionId("${A_SESSION_ID.value}-other"), A_ROOM_ID)
        val leftRoom = pinRoom(manager, context, A_SESSION_ID, RoomId("!left:matrix.org"))
        val requests = mutableListOf<String?>()
        val client = FakeMatrixClient().apply {
            getRoomInfoLambda = {
                if (it == A_ROOM_ID_2) {
                    Result.success(
                        aRoomInfo(
                            id = it,
                            avatarUrl = "mxc://matrix.org/room-fallback",
                            isDm = true,
                            heroes = listOf(MatrixUser(UserId("@friend:matrix.org"), avatarUrl = "mxc://matrix.org/person")),
                        )
                    )
                } else {
                    Result.success(aRoomInfo(id = it, avatarUrl = "mxc://matrix.org/group"))
                }
            }
        }
        val bitmapLoader = FakeNotificationBitmapLoader(getRoomBitmapResult = { avatar, _, _ ->
            requests += avatar.url
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        })
        val service = createService(context, bitmapLoader = bitmapLoader, matrixClientProvider = FakeMatrixClientProvider { Result.success(client) })

        service.onAvailableRoomsChanged(A_SESSION_ID, setOf(A_ROOM_ID, A_ROOM_ID_2))

        assertThat(requests).containsExactly("mxc://matrix.org/group", "mxc://matrix.org/person")
        assertThat(manager.pinnedShortcuts.map { it.id }).containsExactly(group, dm, otherAccount, similarAccount, leftRoom)
        assertThat(manager.pinnedShortcuts.single { it.id == similarAccount }.isEnabled).isTrue()
        assertThat(manager.dynamicShortcuts).isEmpty()
        listOf(group, dm).forEach { id ->
            val shortcut = manager.pinnedShortcuts.single { it.id == id }
            assertThat(ReflectionHelpers.callInstanceMethod<Icon?>(shortcut, "getIcon")).isNotNull()
        }
    }

    @Test
    fun `PIN privacy prevents all avatar work for existing launcher pins`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val manager = context.getSystemService(ShortcutManager::class.java)
        pinRoom(manager, context, A_SESSION_ID, A_ROOM_ID)
        val lockScreenService = FakeLockScreenService().apply { setIsPinSetup(true) }
        val provider = FakeMatrixClientProvider { error("PIN-enabled sessions must not load launcher avatars") }

        createService(context, lockScreenService = lockScreenService, matrixClientProvider = provider)
            .onAvailableRoomsChanged(A_SESSION_ID, setOf(A_ROOM_ID))

        assertThat(manager.pinnedShortcuts).hasSize(1)
    }

    @Test
    fun `a failed avatar load keeps the existing icon and does not block another room`() = runTest {
        val context = InstrumentationRegistry.getInstrumentation().context
        val manager = context.getSystemService(ShortcutManager::class.java)
        val previous = Icon.createWithBitmap(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888))
        val failed = pinRoom(manager, context, A_SESSION_ID, A_ROOM_ID, previous)
        val repaired = pinRoom(manager, context, A_SESSION_ID, A_ROOM_ID_2)
        val client = FakeMatrixClient().apply {
            getRoomInfoLambda = { Result.success(aRoomInfo(id = it, avatarUrl = "mxc://matrix.org/room")) }
        }
        val bitmapLoader = FakeNotificationBitmapLoader(getRoomBitmapResult = { avatar, _, _ ->
            if (avatar.id == A_ROOM_ID.value) null else Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        })
        createService(context, bitmapLoader = bitmapLoader, matrixClientProvider = FakeMatrixClientProvider { Result.success(client) })
            .onAvailableRoomsChanged(A_SESSION_ID, setOf(A_ROOM_ID, A_ROOM_ID_2))

        val kept = manager.pinnedShortcuts.single { it.id == failed }
        val updated = manager.pinnedShortcuts.single { it.id == repaired }
        assertThat(ReflectionHelpers.callInstanceMethod<Icon?>(kept, "getIcon")).isSameInstanceAs(previous)
        assertThat(ReflectionHelpers.callInstanceMethod<Icon?>(updated, "getIcon")).isNotNull()
    }

    private fun pinRoom(
        manager: ShortcutManager,
        context: Context,
        sessionId: SessionId,
        roomId: RoomId,
        icon: Icon? = null,
    ): String {
        val id = createShortcutId(sessionId, roomId)
        val shortcut = ShortcutInfo.Builder(context, id)
            .setShortLabel("Existing shortcut")
            .setIntent(Intent(Intent.ACTION_VIEW))
            .apply { icon?.let(::setIcon) }
            .build()
        assertThat(manager.requestPinShortcut(shortcut, null)).isTrue()
        return id
    }

    private fun TestScope.createService(
        context: Context = InstrumentationRegistry.getInstrumentation().context,
        sessionObserver: FakeSessionObserver = FakeSessionObserver(),
        lockScreenService: FakeLockScreenService = FakeLockScreenService(),
        bitmapLoader: FakeNotificationBitmapLoader = FakeNotificationBitmapLoader(
            getRoomBitmapResult = { _, _, _ -> Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888) }
        ),
        matrixClientProvider: FakeMatrixClientProvider = FakeMatrixClientProvider(),
    ) = DefaultNotificationConversationService(
        context = context,
        intentProvider = FakeIntentProvider(),
        bitmapLoader = bitmapLoader,
        matrixClientProvider = matrixClientProvider,
        imageLoaderHolder = FakeImageLoaderHolder(),
        sessionObserver = sessionObserver,
        lockScreenService = lockScreenService,
        coroutineScope = backgroundScope,
        dispatchers = StandardTestDispatcher(testScheduler).let { CoroutineDispatchers(it, it, it) },
    )
}
