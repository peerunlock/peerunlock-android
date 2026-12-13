# Review 54 — Native v0.1.3 and Android execution ownership

## Release evidence

The Android baseline is [v0.2.1](https://github.com/peerunlock/peerunlock-android/tree/v0.2.1), tag object `1e739c408410410166fa4f1448d296f454498d0a`, HEAD `45f92b72ff4033433fad594eba6f6c512117aaa5` plus this uncommitted diff. Version 0.2.1 and code 4 stay unchanged. The published Android APK still bundles native v0.1.2. Use a matching v0.1.3 daemon for this candidate.

- The [official release](https://github.com/peerunlock/peerunlock/releases/tag/v0.1.3) is public, immutable, ID 480713826. Annotated tag `add7f856cc3e72916d96c999edd8cf0ececebe69` resolves to **`e9c925d0f174b000b8cb1a468eb8e7a793403c0f`**. The release target and the archive's `build.json` agree on this commit and version 0.1.3. GitHub reports an unsigned tag. This check relies on the official GitHub repository, workflow and release metadata.
- [Tag push 49148769897, attempt 1](https://github.com/peerunlock/peerunlock/actions/runs/49148769897/attempts/1) ran at that SHA. All three builds, all three verifier jobs, checksums and publication succeeded. The [artifact listing](https://api.github.com/repos/peerunlock/peerunlock/actions/runs/49148769897/artifacts) includes mobile ID 16691730688, x86 Linux evidence 16691840570 and draft receipt 16691039361. I checked public metadata and downloaded the release assets for Android. I did not independently inspect private workflow bundles or rebuild Rust. The [v0.1.3 NixOS distribution](https://github.com/peerunlock/peerunlock-nixos/blob/5b82d498a8c349609366147ce3d5fb8072eae9f3/flake.lock) at `5b82d498a8c349609366147ce3d5fb8072eae9f3` locks the same native revision.
- [Review 52](https://github.com/peerunlock/peerunlock/blob/v0.1.3/review/52-v0.1.3-release.md) records pre-tag qualification. The tagged [mobile lock](https://github.com/peerunlock/peerunlock/blob/v0.1.3/mobile/Cargo.lock) hashes to `e8436f01d9bdd33329d8d851fdc0a208c8a6aee48477acd674a0a40751a883ad`. It selects Iroh and Noq 1.7.0, Tokio 1.54.1 and UniFFI 0.33.0. The published binding checks shutdown method checksum 61277 and includes exception variant 18.

| Verified input | SHA-256 |
| --- | --- |
| [SHA256SUMS](https://github.com/peerunlock/peerunlock/releases/download/v0.1.3/SHA256SUMS) | `2a5bc419087c55994552e03d30f36ef51eab30c9a7ee4e6dcc569b528bc1f712` |
| [peerunlock-mobile-v0.1.3-android.tar.gz](https://github.com/peerunlock/peerunlock/releases/download/v0.1.3/peerunlock-mobile-v0.1.3-android.tar.gz), asset 875953764 | `45537d744b3c2d883bfc4c9ad142211af8f76a1e624a48e8f93ea8ed2d8398fb` |
| Generated peerunlock_mobile.kt | `85cf515c8e818379857aa551b8a34da1e82725d6ff7eba9b9ea5a6940d5974bc` |
| arm64-v8a, ELF64 LE shared object, machine 183 | `3d4a3294583fc46326338a443ca0b4d83254a17bd0f1e0166fc07266160fbea8` |
| x86_64, ELF64 LE shared object, machine 62 | `789d23663096106d8d88cd3766e8dd78001af179d8e8dce7ccdd6d020b479ae4` |
| LICENSES.txt | `217cd19a97660619325cba2abaf66919d8319c43af9e0aae8ac34651a80c52ca` |
| licenses/NOTICE | `faf0dc52cf6ce9ab09a04b0c074a378dd2565ee1ed9bc1179d83793bcdba012e` |
| licenses/NOTICE.toolchain | `789714a9076571c580cf531bdcebec776a4d889c12c3c1108adafc6e4338710a` |

Both GitHub asset digests and the published archive checksum passed. The Kotlin hash matches the supplied qualification value. Kotlin and all notices match the [tagged allowlist](https://github.com/peerunlock/peerunlock/blob/v0.1.3/nix/licenses/reviewed.json). The official Ivy dependency now selects 0.1.3. A shell edit set the Gradle SHA-256 from the verified download and changed only the corresponding URL and base64 digest in `package-deps.json` (`sha256-RVN9dEs8LYg7/Eya0UIhGvj3ah5iSkjo+T6o7S2DmPs=`). Full Nix manifest regeneration and review remain with the maintainer. Gradle now checks the compressed bytes before opening the tar tree even outside Nix. One Sync task supplies both libraries, unmodified Kotlin and notices. No vendor fallback.

[Biometric support](https://github.com/peerunlock/peerunlock-android/commit/317308539cc0ff3a74270f8464df8d8b6ee1644c) intentionally raised minSdk to 30. The README already specified Android 11. It now distinguishes the [native compiler's API 28 target](https://github.com/peerunlock/peerunlock/blob/v0.1.3/mobile/flake.nix) from app support. Both APK manifests report minimum 30 and target 35.

## Execution and ownership

[Review 51](https://github.com/peerunlock/peerunlock/blob/v0.1.3/review/51-connection-latency.md#host-binding-and-android-execution) measured a 37.65 ms median longest poll during first Status on Linux, largely first-use hybrid provider work. Interface enumeration can also run inline. The Tokio driver doesn't move a UniFFI poll off its caller. Phone latency and the cause of earlier stalls remain unmeasured.

| Operation | v0.2.1 | Candidate |
| --- | --- | --- |
| Preset map, ownership, publication, polling clocks, lifecycle and prompts | Main | Main |
| Seed and open | IO seed read, Main bind and wipe | IO read, lifetime recheck, bind, collection and wipe |
| Ordinary and fresh transaction Status | Main | Cancellable IO per reader, including lowering, future creation, polling, lifting and disposal |
| Retirement | Main broadcast, shutdown and unconditional close | Main revokes the generation. IO shutdown signals cancellation, joins cleanup and precedes IO wrapper close. Main returns or quarantines capacity. |
| Submission | Undispatched Main through settlement | Undispatched Main entry through first suspension. IO resumes the native call. Main owns the outcome and storage coordination. |

**Opening.** [Review 50A](https://github.com/peerunlock/peerunlock/blob/v0.1.3/review/50A-native-client-lifecycle.md#5-exact-uniffi-boundary) and [50C](https://github.com/peerunlock/peerunlock/blob/v0.1.3/review/50C-transport-1.7-qualification.md) describe [UniFFI #3009](https://github.com/mozilla/uniffi-rs/issues/3009). Freeing a Ready future without collecting its lowered handle can strand a client. The reader only awaits a shared result. The independent owner acquires a cancellable permit. Its outer same-dispatcher NonCancellable block surrounds the entire inner IO round trip. Combining those contexts would allow prompt cancellation on return to Main. The lifetime checks skip retired work before seed access and bind. Once admitted, even a synchronous Ready result or late bind returns to an owner. A retired deferred cannot publish it. The cancelled owner proceeds through protected teardown. A failed open has no handle and returns the permit.

**Reads.** Each Status uses its caller's job. The ordinary progress clock starts on Main at dispatch after endpoint acquisition, so IO queue time can contribute to the estimate. A replaced read unwinds its own future on IO. Its successor waits for read settlement. The current Main owner alone can publish or clear progress. The unclaimed Ready race can still strand a serialized Status or error buffer. Status does not return an endpoint. Cooperative cancellation cannot preempt a synchronous poll.

**Retirement.** [Review 50B](https://github.com/peerunlock/peerunlock/blob/v0.1.3/review/50B-native-client-retirement.md) defines the first shutdown poll as the permanent admission cutoff. It signals admitted subscribers and starts one shared cleanup. The extra `cancelPending()` broadcast would run on the same queued worker, miss future subscribers and add no cutoff. Removed it. Main revokes access first. A racing operation either enters before cutoff and receives the shutdown signal or is refused. An already completed result can still win. Independent read disposal stays runnable while shutdown suspends.

Kotlin waiter cancellation rejoins the retained client. Successful Unit confirms that admitted PeerUnlock operations finished or were destroyed, designated close completed and PeerUnlock released its endpoint references. Foreign collection and all upstream tasks, sockets and buffers can outlive that receipt. Only successful shutdown followed by wrapper disposal returns capacity. A terminal `ClientException.ShutdownFailed` or unexpected teardown exception keeps a strong reference and its permit in the process-wide budget. No retry, reuse, raw exception logging, row failure or history update follows. A persistent list warning survives ViewModel replacement. A defensive mapping treats an unexpected shutdown exception during delivery as unconfirmed.

**Recovery.** The four ordinary and two transaction slots include pending, draining and quarantined owners. Independent budgets protect delivery from ordinary saturation. Four reads per checker collection and per-enrollment serialization still bound work that shutdown cannot schedule or settle for Kotlin. A blocked predecessor, exhausted budget or stalled executor can prevent progress indefinitely. There is no watchdog. Check the server independently for any uncertain delivery. If capacity is exhausted, force stop PeerUnlock in Android Settings and reopen it. This ends the process and restores capacity. Keep app data and enrollment intact.

## Sensitive delivery

A dedicated transaction verifies fresh authenticated Awaiting before entry or biometric authorization. Both dials retain native pin and mandatory X25519MLKEM768 checks. The prompt owns the retained target and copied request ID. Main consumes it once and commits uncertainty before delivery. It rechecks cancellation, Activity readiness, required focus, network configuration and elapsed expiry after the write. Expiry is sampled after network inspection. Lost authorization wipes bytes before restoring previous history. An unsuccessful restoration preserves uncertainty.

Queueing the initial call on IO would separate authorization from use. The generated Kotlin at lines 1542–1550 and 1990–1991 lowers SecretBytes through the byte-array converter before polling. `async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED)` enters immediately. Main can still incur synchronous work up to the first real suspension, including a fully synchronous completion. The caller wipes the same array as soon as that handoff returns. No extra credential copy or warm-up. Managed, provider and transport copies have no universal erasure guarantee.

The independent sensitive job survives ViewModel clearance during Sending. Stop waiting, network loss and backgrounding retire the session without cancelling result collection. Native pre-write refusal can establish non-submission. Possible delivery without a verified reply stays uncertain. Only the native result determines observed activation. Shutdown provides no evidence of delivery or boot. No automatic resend. Manual fallback requires fresh verification and another explicit action.

## Scope and size

The [Review 49 state machine](49B-android-state-machine.md) keeps independent 30-second starts, replacement and outstanding-only debounce, ring feedback, timestamps, history, the 60-second success icon, captured gestures and immediate fresh eligibility. The two-second background grace, lock/network retirement, fresh Unknown on return, foreground modal ownership, sibling polling and manual-entry-only screenshot protection remain. No changes to scheduling policy, discovery, protocol or deadlines. Bind and dial each retain 20 seconds, Status exchange 5 seconds. These are separate cooperative budgets.

Across 12 production Kotlin files, five changed (+83/−32). Total lines increased from 2,590 to 2,641. Excluding blanks and full-line comments gives 2,338 to 2,379. One owner per preset remains. The added code covers dispatcher handoffs, explicit settlement accounting, a bounded quarantine and its warning. No new worker thread, service, runtime, polling job or global read lock.

## Verification

From the Android checkout using the supplied Gradle 8.14.8, JDK 17 and SDK 35. The first unpack used the baseline. After changing the pins, the second unpack hit read-only v0.1.2 files under build. Cleaning generated outputs resolved it. The online passes populated the jail's own dependency cache. The focused run passed 22 tests before the additional queued Ready case. Final clean runs cover the complete candidate.

```sh
gradle unpackMobile
gradle unpackMobile
gradle clean unpackMobile testDebugUnitTest
gradle assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug assembleRelease testReleaseUnitTest lintRelease
gradle --offline testDebugUnitTest --tests '*NetworkSessionsTest' --tests '*UnlockFlowTest'
gradle --offline clean assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug assembleRelease testReleaseUnitTest lintRelease
bash tools/verify-apk.sh debug
bash tools/verify-apk.sh release
for v in debug release; do
  tail -n 1 build/reports/lint-results-$v.txt
  apk=build/outputs/apk/$v/peerunlock-android-$v-unsigned.apk
  "$ANDROID_HOME/build-tools/35.0.0/aapt" dump badging "$apk" | grep -E "^sdkVersion:|^targetSdkVersion:|^native-code:"
  sha256sum "$apk"
done
unzip -tq build/outputs/apk/androidTest/debug/peerunlock-android-debug-androidTest.apk
sha256sum build/outputs/apk/{debug,release}/*-unsigned.apk > /tmp/r54/unsigned.sha256
gradle --offline clean assembleDebug assembleDebugAndroidTest testDebugUnitTest lintDebug assembleRelease testReleaseUnitTest lintRelease
bash tools/verify-apk.sh debug
bash tools/verify-apk.sh release
sha256sum -c /tmp/r54/unsigned.sha256
unzip -tq build/outputs/apk/androidTest/debug/peerunlock-android-debug-androidTest.apk
git add --intent-to-add -- review/54-native-v0.1.3-integration.md
git diff --check
```

- Each final run passed 59 tests per variant, zero skipped. Offline lint reported zero errors and three resource warnings per variant (v26 folder and two monochrome icons). Online lint also reported dependency updates. The existing deprecated AndroidX activity interception warnings remain.
- The host fixtures use handle-free sessions, queued dispatchers and real Dispatchers.IO workers. They cover cancelled requesters, retirement on both sides of Ready, a synchronous opening returning to Main, late binds, cancelled shutdown joins, terminal failure, permit retention, sibling publication, disposal with shutdown pending, and stale results across replacement, background and network change. The sensitive fixture checks inline entry, exact target and request, wiping before resumption, IO continuation, single authorization and phase-specific outcomes.
- Debug, release and instrumentation APKs assembled. Both unsigned apps passed ZIP, metadata, ABI, native byte, notice and unsigned checks. Two local clean builds gave identical SHA-256 values for debug (`1c01ea54c82a96a8a4257bb6729372eb9458a3dd89e897a432a5914289d03c9c`) and release (`6b4c7a2d3aca4b6fc51625c283552293e7290a2f6e0b7ed1122176f249dba5dc`). Independent Nix/CI reproduction remains outstanding.
- The instrumentation APK passed ZIP inspection. The real native loopback StatusCancellationTest now uses the production IO path. ForegroundProgressTest adds invalidation while SQLite blocks the marker write, checks zero submissions and wiping, and retains the Back and post-submission tests. The jail built the device suite. All phone and Nix results below come from the maintainer.

### Maintainer qualification and gesture replay

On 13 December 2026 the maintainer reported a passing `nix flake check`, successful device installation and a successful fingerprint unlock. The first `test-device` run reported three failures among 21 tests. The maintainer reran the tests with the screen on and reported success. The first run's display state and the number of skipped tests are unknown.

All three failures used the synthetic Activity with simulated reads. In a disposable API 35 Robolectric replay, all three tests passed with advancing Compose frames. Pausing the Compose clock after the first visible pull, the initial Check status press or the initial half-full ring reproduced the corresponding failure verbatim. The indicator stayed visible, the Unlock action never appeared and the zero fraction was missing. Restoring frame advancement passed all three again. This isolates one sufficient cause. It does not establish whether the phone stopped delivering frames during the first run. Keep the phone awake and unlocked for rendered tests. The checked-in assertions and timeouts are unchanged.

The temporary host setup followed [Review 49](49B-android-state-machine.md) with Robolectric 4.14.1, native graphics, Compose UI Test 1.8.2 and a sandbox MainActivity. The initial looper-only replay missed Unlock and shake motion. A plain ComponentActivity could not resolve in the host manifest. The controlled runs used `createEmptyComposeRule()` with automatic advancement disabled, advanced one Compose frame per 16 ms wait, idled the Android looper and waited for Compose idle. The paused control omitted only the Compose frame advance at each transition. No replay dependencies or scripts enter the project.

```sh
gradle -I /tmp/r54/replay.gradle testDebugUnitTest --tests '*PullRefreshTest' --tests '*ServerRowPressTest'
gradle --offline -I /tmp/r54/replay.gradle testDebugUnitTest --tests '*PullRefreshTest' --tests '*ServerRowPressTest'
gradle --offline testDebugUnitTest
git diff --check
```

The ordinary host suite passed all 59 tests after the replay.

### Archive verification commands

The following Bash check ran as `bash /tmp/r54/verify.sh` after Gradle resolution. It independently repeated the release and digest checks and compared the Gradle cache and extracted inputs. Temporary downloads stay outside the checkout.

```bash
set -euo pipefail
root=$PWD
work=$(mktemp -d)
cd "$work"
api=https://api.github.com/repos/peerunlock/peerunlock
src=https://raw.githubusercontent.com/peerunlock/peerunlock/v0.1.3
url=https://github.com/peerunlock/peerunlock/releases/download/v0.1.3
rev=e9c925d0f174b000b8cb1a468eb8e7a793403c0f
archive=peerunlock-mobile-v0.1.3-android.tar.gz
tag=$(curl -fsSL "$api/git/ref/tags/v0.1.3" | jq -er .object.sha)
curl -fsSL "$api/git/tags/$tag" | jq -e --arg r "$rev" '.object.sha==$r and .object.type=="commit"'
curl -fsSL "$api/releases/tags/v0.1.3" -o release.json
jq -e --arg r "$rev" '.id==480713826 and .immutable and (.draft|not) and (.prerelease|not) and .target_commitish==$r' release.json
run=$api/actions/runs/49148769897/attempts/1
curl -fsSL "$run" | jq -e --arg r "$rev" '.head_sha==$r and .head_branch=="v0.1.3" and .event=="push" and .conclusion=="success"'
curl -fsSL "$run/jobs" | jq -e '.jobs|length==8 and all(.conclusion=="success")'
curl -fsSL https://raw.githubusercontent.com/peerunlock/peerunlock-nixos/v0.1.3/flake.lock |
  jq -e --arg r "$rev" '.nodes.releaseSrc.locked.rev==$r'
for f in SHA256SUMS "$archive"; do
  curl -fsSL "$url/$f" -o "$f"
  jq -r --arg n "$f" '.assets[]|select(.name==$n)|(.digest|ltrimstr("sha256:"))+"  "+.name' release.json | sha256sum -c -
done
sha256sum --ignore-missing -c SHA256SUMS
curl -fsSL "$src/nix/licenses/reviewed.json" -o reviewed.json
diff -u <(jq -r '.android|keys[]' reviewed.json | cat - <(printf '%s\n' build.json jniLibs/{arm64-v8a,x86_64}/libpeerunlock_mobile.so) | sort) \
  <(tar tzf "$archive" | sed -e '/\/$/d' -e 's|^\./||' | sort)
tar xzf "$archive"
jq -e --arg r "$rev" '.=={version:"0.1.3",revision:$r}' build.json
jq -r '.android|to_entries[]|.value+"  "+.key' reviewed.json | sha256sum -c -
echo '85cf515c8e818379857aa551b8a34da1e82725d6ff7eba9b9ea5a6940d5974bc  kotlin/uniffi/peerunlock_mobile/peerunlock_mobile.kt' | sha256sum -c -
for abi in arm64-v8a x86_64; do
  so=jniLibs/$abi/libpeerunlock_mobile.so
  machine=b700
  if [[ $abi == x86_64 ]]; then machine=3e00; fi
  [[ $(od -An -tx1 -N20 "$so" | tr -d ' \n') == 7f454c46020101??????????????????0300"$machine" ]]
done
sha256sum jniLibs/*/* LICENSES.txt licenses/*
sha=$(sha256sum "$archive" | cut -d' ' -f1)
sri=$(printf '%b' "$(echo "$sha" | sed 's/../\\x&/g')" | base64)
cd "$root"
test "$(jq -r '."https://github.com"."peerunlock/peerunlock/releases/download/v0.1.3/peerunlock-mobile-v0.1.3-android"."tar.gz"' package-deps.json)" = "sha256-$sri"
grep -F "val mobileSha256 = \"$sha\"" build.gradle.kts
cmp "$work/$archive" ~/.gradle/caches/modules-2/files-2.1/org.peerunlock/peerunlock-mobile/0.1.3/*/*.tar.gz
for f in kotlin/uniffi/peerunlock_mobile/peerunlock_mobile.kt jniLibs/{arm64-v8a,x86_64}/libpeerunlock_mobile.so; do
  cmp "$work/$f" "build/peerunlock-mobile/$f"
done
for f in LICENSES.txt licenses/NOTICE licenses/NOTICE.toolchain; do
  cmp "$work/$f" "build/peerunlock-mobile/assets/peerunlock-mobile/$f"
done
```

## Physical qualification for the maintainer

1. Regenerate and inspect the Nix dependency manifest, then run the standard build and flake checks. Use an empty disposable test installation and the [test-device workflow](../CONTRIBUTING.md#instrumentation-on-an-enrolled-device). Run the full suite and isolate `ANDROID_SERIAL=DEVICE_SERIAL nix run .#test-device -- org.peerunlock.android.StatusCancellationTest` as needed. Avoid connected Gradle tasks. Cover Android 11 and a current phone, plus x86_64 where available.
2. Use the [v0.1.3 encrypted-boot lab](https://github.com/peerunlock/peerunlock/blob/v0.1.3/docs/LAB.md). Allowlist the test phone's verified public ID at creation. Use disposable credentials, confirm the guest pin at the trusted console and prove offline console recovery. Check ordinary Wi-Fi, cellular and the separately pinned relay-only lab. Verify root, swap and boot from the console independently.
3. Compare cold and repeat checks with a slow sibling and the [Review 49 trace](49B-android-state-machine.md#review-49c-03--polling-liveness-and-recent-success). Check Main responsiveness, 30-second starts, daemon exit for three cycles, ring timing, manual replacement, shake, pull and held gestures. Repeat Home/return on both sides of two seconds, lock, rotation and DNS/network changes during bind and Status. Require fresh eligibility and no stale publication.
4. Exercise manual and saved credentials, prompt cancellation, expiry and loss of foreground before submission. Check secure manual entry only, sibling polling and at most one send. Interrupt after submission with Stop waiting, network loss and relaunch. Verify persistent uncertainty or native success, the one-minute icon and no replay. Record only non-secret stage timings, build identities and outcomes.
