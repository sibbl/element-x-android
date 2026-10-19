# Rebase onto v26.10.0

Date: 2026-10-19.

- Previous base: `v26.09.4`.
- New official base: `v26.10.0` (`21a94116766f429b45cec24dd0b17c1300e49dd1`, released 2026-10-16).
- Upstream commits brought in: 376; all 44 fork commits replayed.
- Recovery branch: `backup/wear-companion-fork-pre-v26.10.0-20261019`.

## Conflict log

- `features/login/impl/build.gradle.kts`: retain fork test dependencies.
- `app/build.gradle.kts`: retain explicit companion media, strings, serialization, emoji, and Compose-test dependencies.
- `features/preferences/impl/.../root/PreferencesRootNode.kt`: retain upstream sign-out navigation and the companion settings action.
- `libraries/push/impl/.../notifications/DefaultNotificationDrawerManager.kt`: retain upstream annotation layout.
- `libraries/push/impl/.../notifications/conversations/DefaultNotificationConversationService.kt` and its test: retain companion shortcut behavior with upstream's moved matrixmedia API imports.
- `features/preferences/impl/.../root/PreferencesRootPresenterTest.kt`: retain the Robolectric base required by companion activity checks, dropping obsolete lambda imports.

## Compatibility fixes

- Declare Preferences' direct appconfig dependency for the existing Wear settings availability gate and intent helper.
- Update AppGraph's companion ImageLoaderHolder exposure to the new matrixmedia API package.

These are minimal changes at existing integration points; separate modules cannot repair their dependency declarations or imports.

## Validation

- Formatting completed without source changes.
- `test :wearapp:assembleDebug :app:assembleDebug --continue`: passed, including both phone flavors.
- Detekt cannot run with the current JVM 25 target/runtime: its supported target list ends at 22.
- Lint retains existing Wear notification/resource findings (28 errors) and the push notification channelId API-level finding (1 error).
- Phone app lint also retains 6 companion resource/typography errors.
- No device smoke test was performed for this rebase.

## Wear release notes

Companion behavior is retained while adopting the official October release. No new Wear feature is introduced by this rebase.
