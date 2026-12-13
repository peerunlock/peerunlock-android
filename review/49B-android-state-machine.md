# Android state machine and independent server checkers

## Review 49C-04 — Native session lifecycle and observable checker state

This section describes the current candidate. The 49B through 49C-03 notes below record the earlier behavior and qualification runs.

### Native investigation

In 49C-03 a genuine pause already revoked ordinary jobs and detached their pool. The observer could survive until Stop. A prompt-owned pause kept the pool. Ordinary readers shared one deferred open per transport preset. Cancellation of a waiter left the shared open alive. Retiring the pool started asynchronous cleanup for each handle, including any returned later by bind. No limit covered the number of pools still opening or closing across repeated transitions. A replacement could run alongside all those pools. The previous status and completed-check time also survived.

The [v0.1.2 mobile binding](https://github.com/peerunlock/peerunlock/blob/v0.1.2/mobile/src/lib.rs#L118-L173) constructs a resolver from Android DNS and a new client on every open. The [client](https://github.com/peerunlock/peerunlock/blob/v0.1.2/crates/client/src/lib.rs#L220-L292) binds a separate Iroh endpoint with its own cancellation channel. Direct and discovery use different presets. Each Status dials anew. The installation identity persists, while the endpoint, connections and cancellation subscriptions are transient. The async runtime can be shared. Reopening does not require restarting the process.

The generated `uniffiRustCallAsync` polls a cancellable continuation and frees its Rust future in `finally`. Cancelling one ordinary waiter leaves siblings alone. Dropping an established [peer connection](https://github.com/peerunlock/peerunlock/blob/v0.1.2/crates/client/src/lib.rs#L124-L135) requests connection close. `cancelPending` signals current subscribers on that client and leaves the endpoint reusable. Shutdown signals cancellation and awaits endpoint close. Kotlin `close()` releases the wrapper's handle. [Iroh 1.6.0 close](https://github.com/n0-computer/iroh/blob/v1.6.0/iroh/src/endpoint.rs) drains connections subject to transport and RTT conditions. Remaining endpoint clones can keep UDP sockets alive.

**Settlement limit.** The binding offers no hard maximum for cancellation, future cleanup or shutdown and no handle to signal during bind. Android retains ownership through a late bind, drains and closes the returned handle even after retirement, and wipes the seed. A cancelled pool drops queued opens. A process-wide limit of four ordinary handles covers opening, use and shutdown, allowing two presets and a full replacement while the first pair drains. Transactions have two separate slots for the current and draining attempt. These caps are Android ownership choices. They do not alter native deadlines.

A same-key read must still settle before its successor runs. Four unsettled reads can occupy every read permit. Unsettled opens or closes at the handle cap can also delay a new session. Keystore access can serialize on the installation lock. No Android watchdog abandons a handle, grants a second reader or fabricates a result. If physical traces show a permanent stall, the proposed upstream change is an explicit cancellable opening operation and a bounded native drain with a terminal resource-release acknowledgement. Native phase/deadline reporting would also allow exact in-call progress. No Rust, JNI, transport, retry or archive changes here.

### Current transitions

| Event | Android behavior |
| --- | --- |
| Cold start or genuine return | Start at Unknown with neither live timestamp nor unlock token. Once foreground, identity, enrollment and network are ready, start each eligible checker immediately. Endpoints open on demand. |
| Genuine pause | Revoke jobs and eligibility, clear live status and progress, interrupt sensitive work according to its phase, and arm one two-second grace period for the ordinary pool. Stop does not restart it. |
| Return with matching configuration | Reuse the pool strictly before expiry, otherwise open a fresh one. Check elapsed time on resume even if the delayed callback has yet to run. Both paths require new results. |
| Screen-off, lock or ViewModel clearance | Retire immediately, including during grace. Process death leaves only durable data. |
| Default network or link properties change | Revoke live state and retire immediately. Wait for usable configuration, then restart. Duplicate callbacks coalesce. An explicit offline diagnostic may cover Unknown. |
| App-owned prompt pause or credential dialog | Preserve session continuity. A genuine stop or screen lock still interrupts. Only the sensitive target suspends polling during its flow. |
| Normal read | Retain the last valid state during the read. Wait for any retired read of this enrollment outside the four shared read permits. Schedule the next start 30 seconds from read admission, with at most one overdue start. |
| Individual refresh | Replace an automatic check, sleeping checker or manual check aged at least two seconds. An earlier tap during an outstanding manual request only shakes its ring. Completion immediately ends debounce. |
| Pull | Keep the separate two-second gesture debounce. An accepted pull replaces all active checks, including recent individual requests. Each row owns its own ring. |
| Fresh visible Awaiting | The label, arrow, click action and captured token enable immediate unlock. Changing intent replaces the clickable node. Disposal invalidates the presentation. Admission checks the exact enrollment, live checker and period, foreground and current network. A held refresh cannot become unlock. |

Sensitive work still opens its own session and performs independent authenticated Status before credential authorization. Only an explicit action can deliver once for the exact pinned target and request. Write-ahead uncertainty, native settlement, verified success, sibling polling, the modal progress dialog and secure manual-entry window are unchanged. Ordinary retirement never closes the transaction's handle. Background or Stop waiting can request transaction interruption, but the submitted call still owns the final result.

### Time and presentation

The inline age uses the first wall-clock observation of the continuous row state. It says nothing about when the remote machine actually transitioned. Both Unreachable variants share one age. Changing diagnostic text on Status unavailable also preserves the age. Details still advances the last completed check time on confirmations. Unknown has no age. SQLite history keeps its own timestamp and the existing 60-second success icon rules.

The [native timeout definitions and bind](https://github.com/peerunlock/peerunlock/blob/v0.1.2/crates/core/src/network.rs#L18-L68) and [Status query](https://github.com/peerunlock/peerunlock/blob/v0.1.2/crates/client/src/lib.rs#L144-L227) give separate budgets. There is no single end-to-end deadline.

| Phase | One ring per outstanding check |
| --- | --- |
| Settlement, read or endpoint permit, seed, resolver and shared endpoint acquisition | Show an empty track immediately. Bind itself has a separate 20-second allowance. A shared bind may already be in flight or unnecessary. |
| Native Status | Start monotonic timing at the call. Display elapsed time divided by the combined upper allowance of 20 seconds for connect and 5 seconds for exchange, clamped to [0, 1]. The exchange gets its own limit after connect. Unused connect time does not transfer. The binding exposes neither the handoff instant nor remaining phase time. |
| Overrun or delayed return | Keep the full ring until settlement. A queued successor stays empty. Inspect the last `PeerUnlockPoll` stage to distinguish a retired read, permit, endpoint wait and native Status. |
| Completion, cancellation or replacement | Remove the ring or immediately replace it with the new operation's ring. An obsolete owner cannot publish, hide the new ring or change its deadline. |

Removed the five-second presentation child and deadline, manual-only visibility flag, residual row cooldown, 250 ms eligibility clock, frame wait and stabilization coroutine. One outstanding check holds the manual acceptance time if applicable, the Status start and a feedback counter. The visible ring samples elapsed time every 100 ms while consuming budget. Only the ring translates horizontally for two 3 dp oscillations in 200 ms at normal scale. Disabled and reduced animation scales suppress the shake.

**Production size.** The baseline is the supplied 49C-03 working tree, including its uncommitted changes. The twelve production Kotlin files grow from 2,496 to 2,590 lines. Five change (+221/−127). Excluding blanks and line comments gives 2,259 to 2,338. The added code covers bounded ownership, one grace timer per model, separate observation and completion times, determinate rendering and motion. Each checker retains one read/sleep job and no presentation child. Each opened preset has one owner through shutdown.

### Verification

The initial `gradle --offline testDebugUnitTest` lacked the Android plugin. `gradle testDebugUnitTest`, `gradle compileDebugAndroidTestKotlin` and the full build command below without `--offline` populated the jail cache. Iteration used `gradle --offline testDebugUnitTest` and `gradle --offline compileDebugAndroidTestKotlin`. The temporary host setup first ran `gradle -I /tmp/49c04/replay.gradle testDebugUnitTest --tests '*HistoryTest'`.

Final checks from the checkout root used these commands.

```sh
gradle --offline -I /tmp/49c04/replay.gradle testDebugUnitTest \
  --tests '*ServerRowPressTest' --tests '*HistoryTest' --tests '*PullRefreshTest' \
  --tests '*ForegroundReturnTest' --tests '*ForegroundProgressTest' --tests '*ScreenshotScopeTest'
gradle --offline assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug testReleaseUnitTest lintRelease
bash tools/verify-apk.sh debug
git diff --check
```

- Debug and release each passed 51 unit tests with zero skips. Both lint runs reported zero errors and nine dependency or resource warnings. Both debug APKs assembled. Unsigned debug APK inspection and whitespace checks passed.
- The unit suite holds a bind across retirement, cancels one shared waiter, retries a failed open and holds shutdown across 100 retirements. Four handles remain while blocked and all permits return after release. Virtual time covers the 1,999/2,000 ms boundary, early completion, late settlement, scheduling, observation ages and immediate eligibility. Existing biometric, single-delivery and cancellation tests passed.
- All 12 tests in the six host-replayed classes passed. This used the temporary API 35 Robolectric 4.14.1 setup described under 49B, with a fresh sandbox, adapted Activity host and Compose frame clock. The replay advanced the shake frame by frame and skipped Compose idle waits while the Activity was stopped. Initial harness attempts stalled on continuous frames or the missing stopped window, or failed to focus a paused window. The final replay used the production UI and checked-in assertions. No replay dependencies or scripts enter the project.
- The host build compiled the Android native loopback test for device execution. It now retires during a dial, opens another pool, checks handle disposal and dials again.

**Maintainer qualification, 2026-12-13.** The maintainer reported that `nix flake check`, the on-device tests and smoke testing of the new 49C-04 behavior all passed.

### Physical qualification checklist

1. Use a disposable installation and the maintainer's instrumentation workflow, including `StatusCancellationTest`. With `PeerUnlockPoll` DEBUG enabled, compare Home/return inside and outside two seconds, repeated returns, lock and a Wi-Fi/DNS change. Check pool reuse or retirement, immediate fresh reads, no stale Awaiting and preserved history.
2. Hold a slow peer alongside a healthy one. Check independent 30-second starts, a single ring for each outstanding read, an empty ring while queued and removal at settlement. Confirm the inline age survives identical replies while Details advances.
3. Refresh during automatic and manual reads, immediately after completion and by pull. Check reset, two-second replacement, ring-only shake and disabled/reduced motion. Check large text, icon alignment and TalkBack.
4. Hold a refresh across Awaiting, then tap anew. Check fresh verification, manual and biometric paths, protected entry only, sibling polling, single delivery, Stop waiting and rotation. Verify persisted uncertainty or native success and the one-minute success icon after relaunch.

## Historical 49B handoff

### Row and interaction model

Each enrollment has an in-memory completed status and check time, one checker, and at most one durable unlock outcome. Launch starts the live status at **Unchecked**. A row snapshot supplies the name, status, status icon, last-check time, manual progress and unlock history. Groups follow the current status. Both ages use wall time. Polling, debounce, progress and action eligibility use elapsed time.

A fresh ordinary Awaiting result with a visible **Awaiting unlock** label starts a 250 ms presentation interval. The row measures the label's clipped window bounds and waits for a frame. Repeated Awaiting results retain the same eligibility token. A different status, retired checker or disposed presentation invalidates it. The arrow, accessibility action and click handler switch together. Changing the action replaces the clickable node, so a press already in progress cannot acquire unlock intent on release. Admission rechecks the enrollment, foreground ownership and captured token. A refresh always requests a read.

The name and history can wrap. The check timestamp moves below the status when space is tight. A network or identity override hides the inline check age. Details retains the timestamp of the last completed check. The leading icon aligns near the name and remains visible during manual progress. The progress indicator sits beside the name.

### Polling and settlement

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

Each checker coroutine owns its read and its next deadline. Replacement revokes that job's right to publish status, clear progress or schedule another read. An in-memory map associates each enrollment key with a settlement signal while a read is acquiring a shared permit or running. A replacement awaits that signal before acquiring one of the four shared FIFO permits. The reader removes and completes the signal in its own `finally`. This holds across a rename, direct-address edit or checker deletion. One slow enrollment therefore occupies at most one permit. The separately guarded unlock transaction uses its own endpoint and fresh authenticated Status, consumes one exact target/request pair, and awaits its native submission result.

### Persistence and interruption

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

### Corrective findings and regressions

| Finding | Disposition and evidence |
| --- | --- |
| 49B-01 | The old mutex belonged to a replaceable checker. Read settlement now follows the enrollment key. `repeatedEditsWaitForRetiredNativeReadOutsideTheSharedPermits` holds a cancelled native read through a rename and redirect, fills two sibling permits and verifies that the healthy peer still reads at 30 s. Only the final edit reads after settlement. Both old and replacement rows reject the obsolete reply. |
| 49B-02 | The row snapshot exposes an inline timestamp only when displaying the completed check's status. `networkLossHidesInlineAgeAndKeepsCompletedCheckTimeForDetails` checks both timestamps after network loss. Both derive from the one completed check. |
| 49B-03 | Publishing a fresh ordinary Awaiting reply grants a new presentation token. Suspending the checker clears the token. Reconciliation and transaction Status leave it cleared. The foreground/network-return test and the successful-delivery test hold the resumed read open, then check the new presentation at 249 and 250 ms. The uninterrupted/manual-replacement test checks continuity. |
| 49B-04 | The unit suite injects Unauthorized, IdentityVerification, KeyExchange and InvalidResponse through the ordinary read path. Each revokes an established Awaiting action and publishes the corresponding safe diagnostic. `HistoryTest` reopens a disposable SQLite database after each failure and verifies the saved outcome and timestamp. |
| 49B-05 | `ServerRowPressTest` sends a real pointer down on Check status, holds it until the accessibility action becomes Unlock, releases it and verifies a separate tap admits unlock. It uses a 260 dp row, enlarged type and independent status/history ages. `ForegroundReturnTest` drives the real MainActivity through pause/resume and stop/resume, checks callback identity and foreground state, and invokes its screen-off receiver. |

The five behaviors previously checked in a temporary Robolectric setup all have checked-in Android instrumentation coverage in `HistoryTest`, `PullRefreshTest`, `ServerRowPressTest` and `ForegroundReturnTest`. The row and pull tests share the existing synthetic Activity host. The lifecycle test launches the real app and requires an empty disposable installation because launch opens the enrollment database and runs biometric-key cleanup. It skips an installation with enrollment data or PeerUnlock keys. The maintainer can reproduce these tests with the existing `nix run .#test-device` workflow, or pass the fully qualified class name to select one.

### Complexity and verification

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

### Physical Android qualification

Use the maintainer's instrumentation workflow and disposable enrollments.

- Check long names, narrow width, large type and TalkBack. Inspect icon alignment, both ages, the unlock arrow, and the announced click action during a manual check.
- Poll a responsive and a slow peer. Rename or redirect the slow peer while its read settles, then verify the healthy peer continues checking. Replace a row refresh with a pull, repeat the pull, and cancel a drag. Observe independent row progress, its five-second limit and the return of the pull indicator to hidden.
- Hold a tap across the appearance of Awaiting. Then explicitly unlock, cancel entry, and repeat with a saved biometric credential. Check sibling polling, protected windows, single submission and target resumption after Stop waiting.
- Exercise Home/return, a prompt overlay, screen lock, rotation and a Wi-Fi change during entry and delivery. Confirm that a network override hides the inline age while Details retains the check time. On return and after a successful unlock, hold the fresh check open and verify the retained Awaiting label has no unlock arrow until a new Awaiting reply stabilizes.
- Interrupt a disposable submission and relaunch. Verify uncertainty survives subsequent checks. Verify a later observed unlock survives restart, a rename retains it, and pin replacement or removal and reenrollment clears it.

## Review 49C-01 — Screenshot scope

At `a9f2483`, composing the unlock dialog set the Activity's `FLAG_SECURE` during Checking and Prompt. Disposing the dialog cleared it. The biometric change in `3173085`, carried into 49B (`1660eea`), moved that flag to `PeerModel.runSensitive`. Every admitted operation secured the entire list window until the job completed, including fresh Status, saved-credential authorization, submission and settlement. Activity recreation reapplied the flag. Ordinary Compose dialogs inherit the host policy. This accounts for blocked captures during those operations. The source has no unconditional restriction on a cold, idle list.

49C-01 removes the host-window helper, its completion callback and both call sites. Both forms of manual passphrase entry already use a separate Compose dialog window with `SecureFlagPolicy.SecureOn`. The dialog owns the flag until Android removes its window. The list, progress, outcomes and public dialogs use their usual window policy. Android owns the biometric prompt.

`ScreenshotScopeTest` inspects the actual Activity and dialog window flags on a disposable installation. It opens Details, admits a credential operation, verifies the protected field window, and checks that dismissal, background/return and Activity recreation remove the dialog and wipe the field. It also checks navigation to public identity and enrollment. In a disposable API 35 Robolectric replay, the 49B baseline failed at operation admission because the list window became secure.

The corrected host replay passed the retained regression and a supplemental rendering check of manual unlock with and without the save option. The latter supplied synthetic entry presentation to the production renderer. The replay used the 49B host setup described above and ran `gradle --offline -I /tmp/49c-replay.gradle testDebugUnitTest --tests '*ScreenshotScopeTest'`. The full offline Gradle, APK and diff checks listed above also passed for 49C-01, with 41 unit tests per variant and the same nine lint warnings. The instrumentation APK assembled. Physical screenshot behavior awaits maintainer qualification.

Use a disposable passphrase for physical qualification.

- Capture the idle list, Details, public identity, enrollment and a manual status check.
- Attempt capture during manual unlock and local save/replace. Confirm no passphrase field contents appear. Cancel, rotate or leave and return, then capture the list again.
- Use an existing fingerprint credential. Observe the platform prompt's capture policy and capture the application's unlock progress and outcome once the prompt is gone. Use the progress screenshot for the pending layout review.

## Review 49C-02 — Foreground unlock progress dialog

The maintainer confirmed 49C-01 screenshot behavior on the phone. The remaining layout issue was a full-width progress surface drawn over the first server row. A Material 3 alert dialog now names the target server, describes the current operation and displays an indeterminate linear progress indicator. The row list stays visible with its actions disabled. The ordinary checkers keep their existing schedules.

| Interaction | Window and action |
| --- | --- |
| Fresh Status or credential preparation | The progress dialog permits screenshots. Cancel and Back request pre-submission cancellation. Outside taps leave it open. |
| Manual entry | The dedicated secure dialog owns the field, keyboard and cancellation. |
| Biometric authorization | The app releases its dialog and waits for Activity focus before opening Android's prompt. The app keeps the Activity window free through the existing foreground authorization and durable pre-submission checks. Back during the pending write requests cancellation before delivery. |
| Native delivery and settlement | After the final authorization check, the dialog shows **Stop waiting**. Back and outside taps leave the operation alone. Stop waiting uses the existing interruption path, disables the button and leaves progress visible until settlement. A recreated Activity renders the retained operation. |
| Completion | The operation clears its presentation. An outstanding notice can then appear, and the row shows the recorded outcome and its own timestamp. |

Progress replaces the previous display label. Each action captures the displayed progress object, so a late verification click cannot stop delivery or cancel a later attempt. Disposing a window has no transaction callback. The native result still determines the outcome.

`ForegroundProgressTest` uses a gated verification fixture and a handle-free UniFFI session inside the real sensitive job. It exercises secure entry, the focus handoff, Back during a blocked pre-submission write, single delivery, Back, outside taps, stale cancellation, Stop waiting, Activity recreation and persisted observed success. It inspects the attached window flags, indeterminate progress semantics and the disabled list behind the dialog. The fixture uses the existing empty-installation guard. It does not need a peer or a fingerprint.

Host qualification used the following commands. The two temporary Robolectric setups use the API 35 and frame-clock configuration described above. Device instrumentation remains available through the maintainer's ordinary workflow.

```sh
gradle --offline compileDebugAndroidTestKotlin
gradle --offline -I /tmp/49c02-replay.gradle testDebugUnitTest --tests '*ForegroundProgressTest' --tests '*ScreenshotScopeTest'
gradle --offline -I /tmp/49b-retained.gradle testDebugUnitTest --tests '*HistoryTest' --tests '*ServerRowPressTest' --tests '*ForegroundReturnTest' --tests '*PullRefreshTest'
gradle --offline assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug testReleaseUnitTest lintRelease
bash tools/verify-apk.sh debug
git diff --check
```

Both build variants passed 41 unit tests and lint reported zero errors and nine existing warnings per variant. All nine host-replayed instrumentation tests passed. The debug app and instrumentation APKs assembled, the unsigned app passed APK verification, and the diff passed its whitespace check.

### Physical UI evaluation

- Capture fresh verification and settlement with a long target name and large text. Check the centered dialog, readable action and visible list behind it.
- Repeat with manual entry, fingerprint, and fingerprint fallback to manual entry. Check that only one modal owns input, manual entry stays protected and fingerprint authorization leads to one submission.
- During a slow delivery, try Back and an outside tap, then Stop waiting and rotation. Verify that the button disables, sibling statuses keep updating, and the target row reports the final outcome once.

## Review 49C-03 — Polling liveness and recent success

**Finding on the phone.** An increasing check age establishes the time of the last visible publication. The cause on the phone remains open. A fresh Status must return Awaiting before the app can submit a passphrase. Verified success updates the outcome record. A subsequent live **No pending unlock** comes from a native Status response of `NotAwaiting`. “Just now” groups timestamps less than five seconds old. The check and outcome can have different timestamps within that window.

**Reproduction.** A virtual-clock test suspends the target checker for an unlock, resumes it, accepts one NotAwaiting reply and then times out three automatic reads. It backgrounds and resumes, replaces the fresh read manually, holds the retired read beyond the spinner deadline and finally returns Unreachable. The check time advances on each current failure. A rendered Activity test drives the real sensitive job, database update, saved-credential verification and checker reconciliation with simulated fingerprint approval and a handle-free native session. It observes No pending unlock and then Unreachable in the actual list, followed by new timestamps after both kinds of foreground return and manual refresh. The ordinary daemon-loss sequence passed with the original checker as well as the corrected checker.

| Failure isolated on the original checker | Correction and regression |
| --- | --- |
| A current read returning native Cancelled silently kept its previous timestamp. A cancelled dependency throwing Kotlin cancellation to a still-active checker ended its loop and cleared its owner. A manual refresh then had no owner to replace. | Check the owner's actual cancellation state. A live owner publishes the failed result and completion time and keeps its deadline. A retired owner unwinds. Separate tests inject each exception. |
| A replacement joined the entire cancelled checker job. Holding a cancelled presentation child open kept a replacement waiting even after the native read settled and released its permit. | Wait only for the per-enrollment read's settlement. The regression independently gates the read and the child, verifies serialization until read settlement, then allows the replacement to publish while the child is still held. |

**Native boundary.** Unlock settlement retires the transaction endpoint, refreshes credential metadata and releases sensitive ownership before target reconciliation. Ordinary reads use a separate endpoint pool. Foreground or network retirement revokes publication before the old pool cancels pending operations, shuts down and closes its endpoints asynchronously. The bundled Kotlin binding polls a cancellable continuation and frees the Rust future in `finally`. The pinned client gives endpoint bind and connect separate 20-second limits, and the Status exchange a 5-second limit. Permit waits, Android seed access and retirement are separate phases. Its cancellation signal belongs to one client instance. [Native client](https://github.com/peerunlock/peerunlock/blob/v0.1.2/crates/client/src/lib.rs) · [Bind and deadline definitions](https://github.com/peerunlock/peerunlock/blob/v0.1.2/crates/core/src/network.rs)

The join and cancellation failures above are independently reproducible. Neither was observed in a phone trace. If a native read or its future cleanup itself never returns, the one-read-per-enrollment invariant still requires its successor to wait. A missing native settlement on the physical build warrants discussion before changing endpoint ownership or deadlines.

**Presentation.** The row's existing clock selects the previous green check-circle for a persisted `OBSERVED_UNLOCKED` with a positive timestamp and age in `[0, 60_000)` ms. Eligible live states are Unchecked, No pending unlock and both forms of Unreachable. The rule affects only icon and tint. The SQLite reopen test uses the original success time; unit tests cover the exact expiry, invalid/future times, other outcomes, Awaiting and security errors. The submission and settlement dialog title now reads **Unlocking [server name]**.

### Physical qualification

1. Enable DEBUG for the `PeerUnlockPoll` logcat tag for a disposable run. The maintainer can use `adb shell setprop log.tag.PeerUnlockPoll DEBUG` and capture `adb logcat -v monotonic -s PeerUnlockPoll:D`. Restore the prior tag setting afterward. The trace emits fixed stage names, readiness flags and a current list position. It includes no server names, addresses, identities, exception payloads, request IDs or credential material.
2. Unlock with a saved fingerprint credential. Let the daemon exit while the VM stays up. Observe at least three polling deadlines with the app foregrounded, then Home/return and refresh manually. Compare Details' completed-check time to the successful outcome time. Record the last stage for the target if the age keeps increasing.
3. Look for ready reconciliation with the target released, a checker start, any retired-read wait, permit acquisition, endpoint acquisition, native Status, publication and settlement. A native timeout should produce Unreachable with a new check time. Repeated `published` events with a stale visible age point to a different boundary from an outstanding read with no settlement.
4. Run the device `StatusCancellationTest` with a disposable installation. It holds a real loopback dial, checks sibling isolation and replaces a silent dial through the production scheduler on the same endpoint. Verify the green icon clears at one minute or immediately on Awaiting/error, and inspect the submission and Stop waiting titles.

### Verification

The focused baseline run was `gradle --offline testDebugUnitTest --tests '*StatusChecksTest'`. An isolated comparison build retained the original polling implementation for the three fault injections and the rendered saved-submission sequence. The host replays use the API 35 setup documented above.

```sh
gradle --offline -I /tmp/49c02-replay.gradle testDebugUnitTest --tests '*ForegroundProgressTest' --tests '*ScreenshotScopeTest'
gradle --offline -I /tmp/49b-retained.gradle testDebugUnitTest --tests '*HistoryTest' --tests '*ServerRowPressTest' --tests '*ForegroundReturnTest' --tests '*PullRefreshTest'
gradle --offline assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug testReleaseUnitTest lintRelease
bash tools/verify-apk.sh debug
git diff --check
```

The corrected debug and release suites each passed 46 unit tests. All ten host-replayed instrumentation tests passed. Lint reported zero errors, with three debug warnings and nine release warnings. The debug application and instrumentation APKs assembled, the unsigned app passed repository APK verification, and the diff passed its whitespace check. The real Android native cancellation test was assembled for the maintainer's device run.
