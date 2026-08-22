/*
 * Copyright (c) 2026 Element Creations Ltd.
 *
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.wearapp

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WearNotificationBridgeConfigTest {
    @Test
    fun `createWearNotificationBridgingConfig disables phone notification mirroring`() {
        val config = createWearNotificationBridgingConfig(RuntimeEnvironment.getApplication())

        assertThat(config.isBridgingEnabled).isFalse()
        assertThat(config.excludedTags).isEmpty()
    }
}
