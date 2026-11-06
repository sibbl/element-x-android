# Rebase onto v26.11.0

Date: 2026-11-06. Requested target: v26.11.0, published as a prerelease on this date.

- Previous base: v26.10.1, d1b523c45dce9149bdb30e381f8e8590b8093297.
- Exact target: 5d1af53a6c8dd6234cbb51e44282d5902b6d4ff3.
- All 45 Wear patches retained: 42 unchanged and 3 adapted for the conflicts below.
- The companion modules and protocol are unchanged; the phone remains the system of record.

## Conflict resolutions

- RoomGroupMessageCreator.kt retains the upstream shared-account room checker and existing Wear conversation shortcut refresh.
- DefaultBaseRoomGroupMessageCreatorTest.kt retains both checker injection and the existing enterprise-channel fixture.
- NotificationCreator.kt uses upstream's final shortcut configuration location. Threads keep the room shortcut when account information need not be displayed; shared-account labels still take precedence and clear the shortcut, including reused notifications.

A focused regression test verifies this thread/account interaction. Its first execution exposed a missing noisy-channel response in the new test fixture; the fixture was corrected without changing production behavior. Existing upstream room/account tests and Wear notification tests are retained.

## Validation and delivery

Full build logs, test results, exact static-diagnostic comparisons, APK signing/upgrade verification and recovery details are retained under build/codex-release/v26.11.0-20261106/. The final build report records completed validation and any outstanding findings rather than suppressing them.

Release builds retain the repository Android debug certificate. No device smoke test or installation is part of this update. This local request does not authorize pushing or publishing.
