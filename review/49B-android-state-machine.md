# Review 49B — Android state machine and independent server checkers

## Row and interaction model

Each enrollment has an in-memory completed status and check time, one checker, and at most one durable unlock outcome. Launch starts the live status at **Unchecked**. A row snapshot supplies the name, status, status icon, last-check time, manual progress and unlock history. Groups follow the current status. Both ages use wall time. Polling, debounce, progress and action eligibility use elapsed time.

A fresh ordinary Awaiting result with a visible **Awaiting unlock** label starts a 250 ms presentation interval. The row measures the label's clipped window bounds and waits for a frame. Repeated Awaiting results retain the same eligibility token. A different status, retired checker or disposed presentation invalidates it. The arrow, accessibility action and click handler switch together. Changing the action replaces the clickable node, so a press already in progress cannot acquire unlock intent on release. Admission rechecks the enrollment, foreground ownership and captured token. A refresh always requests a read.

The name and history can wrap. The check timestamp moves below the status when space is tight. A network or identity override hides the inline check age. Details retains the timestamp of the last completed check. The leading icon aligns near the name and remains visible during manual progress. The progress indicator sits beside the name.

## Polling and settlement

| Event | Transition |
| --- | --- |
| Enrollment or foreground/network readiness | Start a silent checker immediately. Matching configuration callbacks coalesce. |
| Automatic read completes | Publish the result and completion time. Sleep until 30 seconds after the read started. An overdue checker can start once after settlement. |
| Individual refresh | Replace that checker's read or sleep. Accept at most one individual refresh in the two seconds after its last accepted manual request. |
| Global refresh | Apply a separate two-second gesture debounce, then replace every active checker as a manual request. Each row gets its own progress deadline from the gesture. |
| Manual progress reaches five seconds | Hide the indicator. A valid eventual reply still publishes. |
| Eligible unlock | Revoke the target checker and give foreground interaction to the sensitive owner. Other checkers keep their schedules. The foreground controls own cancellation. |
| Sensitive operation settles | Release foreground ownership and start a fresh silent check when ready. The retained status stays visible while unlock eligibility waits for the reply. Local credential management uses the same foreground guard. |
| Genuine pause, screen-off or network retirement | Revoke ordinary owners before retiring their endpoints. Resume reads the active network and link properties even with a retained observer. A prompt-owned transient pause preserves continuity. |
| Enrollment edit or removal | Retire the affected checker. Reconcile the resulting server list by enrollment key. |

Each checker coroutine owns its read and its next deadline. Replacement revokes that job's right to publish status, clear progress or schedule another read. An in-memory map associates each enrollment key with its reader job while that job is acquiring a shared permit or reading. A replacement joins any retired reader for the key before acquiring one of the four shared FIFO permits. The reader removes the entry in its own `finally`. This holds across a rename, direct-address edit or checker deletion. One slow enrollment therefore occupies at most one permit. The separately guarded unlock transaction uses its own endpoint and fresh authenticated Status, consumes one exact target/request pair, and awaits its native submission result.

## Persistence and interruption

SQLite schema 3 adds nullable `outcome` and `outcome_at` columns to the enrollment row in the existing no-backup database. Outcome time is Unix epoch milliseconds. Each write matches the enrollment ID and pinned public ID. Renaming and direct-address edits retain history. A confirmed pin change clears both columns in the same update. Deletion removes the row, and insertion starts with empty history.

| Source | Durable result |
| --- | --- |
| Native `OBSERVED_UNLOCKED` | Successful |
| Native `NEW_REQUEST` | Still locked |
| Native `UNKNOWN` or `DELIVERY_UNCONFIRMED` | Unconfirmed, retaining the native distinction in Details |
| Native `NO_PENDING`, `STALE`, `BUSY` | No pending unlock, Request changed, Another attempt in progress, respectively |
| Native `UNAVAILABLE`, `UNSUPPORTED_PASSPHRASE` | Unlock unavailable, Unsupported passphrase, respectively |
| Typed native pre-submission exception from the unlock call | Not submitted, with the app's fixed diagnostic phrase |
| Unexpected exception from the unlock call | Unconfirmed |
| Ordinary or transaction Status, authorization cancellation or expiry before sending | Preserve previous history |

Native outcomes store their enum name. Exceptional results use `UNCONFIRMED` or `NOT_SUBMITTED/<fixed reason>`. The only other value stored for presentation is the timestamp. Credential verification and rejection cleanup continue to use the native outcome.

After authorization, Android durably writes Unconfirmed before entering JNI. A write failure prevents submission. After that I/O it rechecks cancellation, foreground authorization, expiry and network configuration. If submission is abandoned there, it restores the previous outcome. During a live send the row continues showing the last completed outcome. Native settlement replaces the conservative disk record. A final write failure leaves durable uncertainty and reports the native result to the user.

Process death between the first commit and the final commit restores Unconfirmed, including the short interval before JNI. Its timestamp is the write-ahead time. Only a committed native observed-unlocked result restores Successful. Later status checks cannot resolve uncertainty. A legacy Android-restored `pendingTarget` supplied at schema upgrade imports Unconfirmed for its exact ID/pin pair using recovery time, since the old marker carried no timestamp. Import runs inside the upgrade transaction. An old bundle reopened against schema 3 cannot overwrite newer history.

## Corrective findings and regressions

| Finding | Disposition and evidence |
| --- | --- |
| 49B-01 | The old mutex belonged to a replaceable checker. Read settlement now follows the enrollment key. `repeatedEditsWaitForRetiredNativeReadOutsideTheSharedPermits` holds a cancelled native read through a rename and redirect, fills two sibling permits and verifies that the healthy peer still reads at 30 s. Only the final edit reads after settlement. Both old and replacement rows reject the obsolete reply. |
| 49B-02 | The row snapshot exposes an inline timestamp only when displaying the completed check's status. `networkLossHidesInlineAgeAndKeepsCompletedCheckTimeForDetails` checks both timestamps after network loss. Both derive from the one completed check. |
| 49B-03 | Publishing a fresh ordinary Awaiting reply grants a new presentation token. Suspending the checker clears the token. Reconciliation and transaction Status leave it cleared. The foreground/network-return test and the successful-delivery test hold the resumed read open, then check the new presentation at 249 and 250 ms. The uninterrupted/manual-replacement test checks continuity. |
| 49B-04 | The unit suite injects Unauthorized, IdentityVerification, KeyExchange and InvalidResponse through the ordinary read path. Each revokes an established Awaiting action and publishes the corresponding safe diagnostic. `HistoryTest` reopens a disposable SQLite database after each failure and verifies the saved outcome and timestamp. |
| 49B-05 | `ServerRowPressTest` sends a real pointer down on Check status, holds it until the accessibility action becomes Unlock, releases it and verifies a separate tap admits unlock. It uses a 260 dp row, enlarged type and independent status/history ages. `ForegroundReturnTest` drives the real MainActivity through pause/resume and stop/resume, checks callback identity and foreground state, and invokes its screen-off receiver. |

The five behaviors previously checked in a temporary Robolectric setup all have checked-in Android instrumentation coverage in `HistoryTest`, `PullRefreshTest`, `ServerRowPressTest` and `ForegroundReturnTest`. The row and pull tests share the existing synthetic Activity host. The lifecycle test launches the real app and requires an empty disposable installation because launch opens the enrollment database and runs biometric-key cleanup. It skips an installation with enrollment data or PeerUnlock keys. The maintainer can reproduce these tests with the existing `nix run .#test-device` workflow, or pass the fully qualified class name to select one.

## Complexity and verification

The whole-list ticker, batch jobs, queued refresh gestures, pull timer, global progress flags and outcome-expiry timers were removed in 49B. Relative to 49A, `StatusChecks.kt` goes from 318 to 217 lines. Across seven production Kotlin files the corrected diff adds 459 lines and removes 472. The corrective changes affect read ownership, eligibility publication and selection of the inline age.

Final checkout qualification used these commands.

```sh
gradle --offline assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug testReleaseUnitTest lintRelease
bash tools/verify-apk.sh debug
git diff --check
```

Both unit variants passed 41 tests. Both lint variants reported zero errors and nine warnings on pinned tooling/dependencies and launcher resources. The debug app and instrumentation APKs assembled, and the unsigned debug APK passed the repository verifier. The synthetic host uses the pinned AndroidX runner's deprecated activity-interception API. Device instrumentation and physical biometric, screen-lock and transport qualification remain with the maintainer.

This jail first ran `gradle compileDebugAndroidTestKotlin`. An initial `gradle --offline testDebugUnitTest` lacked two runtime JARs. Running the full Gradle qualification command above once without `--offline` populated the jail cache.

An additional disposable host replay passed all six tests in the four instrumentation classes listed above. Their assertions and device fixtures are retained in the repository. The replay used JDK 17, Android API 35, Robolectric 4.14.1 in native graphics mode, AndroidX Test JUnit 1.2.1, runner 1.6.2 and Compose UI Test 1.8.2. The temporary init script enabled Android resources for unit tests, added those dependencies and `ui-test-manifest` to `testImplementation`, selected `https://repo.maven.apache.org/maven2` for Robolectric SDK resolution and added `/tmp/49b-retained` to the unit-test source directories.

The host ran `HistoryTest` directly. In the copied lifecycle fixture it omitted the physical-installation precondition because Robolectric supplies a fresh app sandbox. In the two rendered fixtures the host substituted `ActivityScenario.launch(MainActivity::class.java)` in that sandbox for the Android runner's interception factory. Each 16 ms device wait advanced one `createEmptyComposeRule()` frame, idled the shadow main looper for 16 ms, and called `waitForIdle()`. The initial replay identified the incompatible instrumentation runner and paused frame clock. The adapted run used this command after resolving its test dependencies.

```sh
gradle --offline -I /tmp/49b-retained.gradle testDebugUnitTest \
  --tests '*HistoryTest' --tests '*ServerRowPressTest' --tests '*ForegroundReturnTest' --tests '*PullRefreshTest'
```

## Physical Android qualification

Use the maintainer's instrumentation workflow and disposable enrollments.

- Check long names, narrow width, large type and TalkBack. Inspect icon alignment, both ages, the unlock arrow, and the announced click action during a manual check.
- Poll a responsive and a slow peer. Rename or redirect the slow peer while its read settles, then verify the healthy peer continues checking. Replace a row refresh with a pull, repeat the pull, and cancel a drag. Observe independent row progress, its five-second limit and the return of the pull indicator to hidden.
- Hold a tap across the appearance of Awaiting. Then explicitly unlock, cancel entry, and repeat with a saved biometric credential. Check sibling polling, protected windows, single submission and target resumption after Stop waiting.
- Exercise Home/return, a prompt overlay, screen lock, rotation and a Wi-Fi change during entry and delivery. Confirm that a network override hides the inline age while Details retains the check time. On return and after a successful unlock, hold the fresh check open and verify the retained Awaiting label has no unlock arrow until a new Awaiting reply stabilizes.
- Interrupt a disposable submission and relaunch. Verify uncertainty survives subsequent checks. Verify a later observed unlock survives restart, a rename retains it, and pin replacement or removal and reenrollment clears it.
