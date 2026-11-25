# P4-E4P — Coherent DS cartridge-native checkpoints

**Status:** implementation and host/physical-device qualification completed; submit for independent mastermind acceptance. Production remains NO-GO. Scheduling, retention policy, SD/DSi machine-state coherence and promotion UX are explicitly outside this milestone.

## Baseline and scope

- Parent: `33399c2c0bbee687d96b92ebfd817df7a7434ab2`, accepted E4O-R.
- Frozen host core: `80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c`.
- Frozen ARM64 core: `49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd`.
- Frozen ARM64 proof adapter: `63432c878ddff5174c9aa8da2bb158836321d744dade3a1926613bca59e1dc5e`.
- Changed ARM64 JNI DS host (not emulator core): `4568fd75f114dd89d2ada23a4f64872ca485eb09d8740defece07d4e4aa33a0d`.
- Core revision `16f127dbb587a73371827ce79689c5d237c4b59b`; frontend `f394adbacb5722ee97c1b37c8064da9a25818310`; Libretro API 1.
- Actual runtime: fixed 256×384 software output, 64 MiB admission bound, offline configuration, exact installed binary check. No core source, dependency, DLDI proof, or accepted binary changes.
- Fresh disposable UID/package `dev.plump.emulator.e4checkpoint`, not production or E4O-R storage. One isolated package was installed, then updated in place before gameplay to include the corrected route guard. Both exact initial APK copies and complete private pre-update inventory/tar were independently verified and retained. No other package was installed, updated or removed.

## Semantics and source changes

1. Reuse `EmulatorSessionOwner` transition lock, exclusive paused-session ownership, `StorageOwnership` permanent namespace lease and capacity admission, canonical PLSV `GameSaveStore`, `SessionReceiptStore` and the existing `ActiveTimelineStore` PREPARED/COMMITTED transaction. No new canonical authority.
2. Pausing stops and joins native frame and audio threads, clears input/audio and durably verifies native progress. Coherent capture runs only for admitted DS cartridge sessions with nonzero SRAM, on the canonical timeline, while paused. It requires a verified native generation before capture, checks the same stopped frame and verifies the durable journal again afterward. Native serialize and snapshot are taken under the native core mutex; verify unchanged SRAM before/after serialization. No checkpoint success message before fsync/atomic directory rename/root sync/readback.
3. `CheckpointStore` version 2 adds verified native generation, UUID session identity, run token, capture frame, frozen state format, alongside existing ROM/core/ABI/revisions and size/digest fields. `DsCheckpointPair` verifies MELN 14.0 header and bounded unique section envelope, actual NDCS embedded cartridge bytes and NDSG main-RAM extent. Immutable state/native files and manifest are hashed; restore re-reads and rechecks both. Existing v1 records remain preserved but ineligible for E4P restore. Failed v2 staging remains evidence. E4P does not invoke legacy auto scheduling or pruning.
4. Exact canonical eligibility is computed from the requested coherent record and current committed canonical PLSV generation **and** SHA/bytes. No second canonical pointer authority is introduced. Stale exact restore is refused before disturbing the loaded core. The explicit exact resume reinitializes the pinned core and calls strict JNI unserialize, then independently compares its actual exposed EEPROM and all 4 MiB main RAM with the captured sections. No post-unserialize native overlay. The legacy restore entry is unavailable to coherent hosts.
5. Historical restore first creates a fresh HBR branch using the verified immutable pair and branch-local PLSV journal/core-data/system directories, then PREPAREs the existing active selector. Only after actual restore and native/RAM readback does it COMMIT the branch selector and publish a paused receipt. Subsequent guest saves target the branch journal. Failed core restore is retired without flushing; verified latest canonical native progress is explicitly reopened if possible, otherwise recovery is blocked and evidence preserved. Branch C can be reopened later as native-only, without replaying its source machine state or promoting it.
6. Cold open resolves the current verified selector and restores only selected native bytes, even if classification is POTENTIAL_EXACT_STATE. No automatic crash-state loading. Ambiguity requires explicit choice of latest verified canonical native recovery. Returning from a branch uses latest verified canonical bytes, never a machine/native cross-overlay. New route guard recognizes owned checkpoint/branch directory names and rejects unexpected objects or conflicting same-ROM SD authority; unresolved metadata cannot authorize SD. Known incomplete staging is retained. Unrelated valid historical records do not block a different ROM's SD admission. Reattach updates receipt-store ownership once prior hosts/sessions are retired.
7. Experimental toolbar States menu is explicit and pause-only: create, exact resume, restore as fresh isolated branch, reopen existing historical native progress; branch menu returns to canonical. Operations run off the UI thread, prevent concurrent open/recreate transitions, log capture/restore timings and memory, and remain paused. No promotion command or automatic checkpoint. Actual Activity interaction tested below. This is a diagnostic UI, not finalized UX.

## Real native host proof

Fixture is the existing licensed synthetic EEPROM diagnostic (98,816 bytes, SHA-256 `fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6`). The Java probe drives the actual owner/stores, with a fresh pinned native child for each core reopen, synchronous real guest frames and actual Libretro serialize/unserialize. Worker validates captured state RAM against actual native main RAM, then verifies the restored RAM differs from cold RAM and equals the captured RAM. No state-file-only or fake-memory proof.

Final host run: `native-journey-v3`; checkpoint A `9c036729-2851-4179-8017-2e63b82e5e2e`, machine SHA `a7d9a5bdf4da3ea4395e06e79423b0598999e87f427c34ab3228b2d30eda2e32`, RAM SHA `87f59a4ba30ac3fd5d20b2fd21007a87b2bea22c8e27a0955c7078c7a391fe46`; cold RAM SHA `b7f61d1ee716c24227f5f01477442bf2c21c0b3ee67412a0ab945d1eb8bfa30c`. Capture at frame 180, 19,228,045 machine bytes + 8,192 EEPROM bytes. Exact native unserialize 25 ms, historical native unserialize 37 ms, host serialize A 30 ms (fixture-specific native-worker timings, not UI latency).

| Progress | Generation | EEPROM step | SHA-256 |
|---|---|---|---|
| Canonical A | 1 | 1 | `b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf` |
| Canonical B | 2 | 2 | `6fd2bc968e9507b0d854ca0980f83c9b603a6a1455d69607ad9e289ee645e07b` |
| Historical C | branch 2 | 3 | `6fcbae83a708a9d0fe81e287de8001cb490422579e033df7df78024c9e27ae66` |

Checkpoint B `d295cfc8-b6e3-4571-85e9-ddaec7eda2db`, machine SHA `ddc830ca6051574437969ff64a8297a86524f770dfc490e681dcb0f6dd6fa784`. Host branch C `706b1f83-53f8-41f8-bde7-def7cd7046a8`. Exact A -> genuine B -> refused stale A -> historical A -> two real writes C -> close, same-owner reattach and cold native C -> canonical B -> explicit C reopen -> canonical return. All three payloads independently match expected hashes. Actual rendering callbacks, input polls, PCM sample counts and frame CRCs logged for each 180-frame segment. Fixture is silent; no audible game soundtrack claim.

## Failure and interruption matrix

Final source-consistent native journey and `failure-matrix-v3` both pass. Tests preserve copies of real A/B and previous authoritative PLSV bytes. Distinct cases include serializer refusal (injected host refusal), wrong ROM/core/ABI, identical native digest with incorrect generation, stale generation/digest, truncated and corrupted machine files, valid individually hashed but mismatched pair including recomputed manifest, coordinated and checkpoint-local capacity denial, canceled checkpoint and branch publication, concurrent permanent namespace lease conflict (capture and restore refused), repeated historical restore from historical branch refused, explicit repeated branch reopen/return. Actual core rejection is **not** synthetic API return: a test-only copy of A's state has incompatible NDSG console configuration word, with internally consistent file hashes and native bytes. Real frozen retro_unserialize returns false; retire without flush and return to verified B. This deliberately invalid diagnostic checkpoint/branch is preserved in host evidence, not an endorsed gameplay checkpoint.

Six actual independent Java processes SIGKILLed (exit 137): checkpoint before/after rename, branch before/after publication, selector after PREPARED and after COMMITTED. Before rename, pending evidence retained. After rename, complete candidate/branch visible; canonical native unchanged. PREPARED selector returns AMBIGUOUS and explicit canonical recovery succeeds; COMMITTED selector identifies branch A, but cold opening policy is native-only. Each restart reacquires ownership, verifies both prior checkpoint pairs and byte-identical canonical journal. These are host process-death storage tests, not Android power-loss or disk-controller durability proof. Prior attempt logs and histories retained.

## Physical Android journey

API 34 iQOO I2202, actual Activity and Android picker opened only the exact licensed ROM from an owned shared test directory. Phone was initially securely locked; normal user unlock enabled actual interaction. A contemplated headless diagnostic was never installed and was removed; final APK contains no such probe. Initial no-game candidate had the older admission guard and was archived before in-place update of the same isolated package. Final exact build/installed/pre-uninstall APK copies all SHA-256 `b9dd8d44bf98505e294ce45aaa95358ebadbceea9a5643551b36ac8585aa2a56`.

- Actual A-button press and pause: canonical A gen1, frame 297. Checkpoint `e2b6f75c-fdfc-4341-86b1-9014ddc4bf71`, machine SHA `87566f28092c7a660ce635e6e732067d490a8e8ec054816032cca3e8e346eeff`, RAM SHA independently extracted `f61fe90f63017221d9dc4c7d9adb30e2ef2a4d1dcab0e1240b35bb968400ccec`.
- Exact canonical resume success; JNI `E4P_RESTORE_VERIFIED nativeBytes=8192 mainRamBytes=4194304`. Resume real gameplay, A press advances canonical B. Stale exact A refused without loading older machine into canonical.
- Fresh historical A restore also verifies full main RAM + EEPROM. Two additional A presses produce C in branch `588442e1-a3d9-4518-87c3-f72b4002aea8`, gen2, step3. Clean close, force-stop **after** close, cold process and reselect same ROM: restored branch gen2, subsequent 180+ real frames and unchanged C. Explicit return to canonical B, 180+ rendered frames, pause unchanged B; explicitly reopen existing C and return to B again, close successfully.
- Each tested running segment reported 180/180 posted frames, zero rejected and zero audio underruns at observed stats, stereo PCM track started 32728 Hz, PCM delivered, BUTTON_MASK=256 for actual presses. Licensed diagnostic is silent; pipeline observed, no audible music or broad audio quality claim. No screenshot/visual-fidelity assessment claimed beyond real surface rendering and interactive controls. No personal ROM used.

| Measured operation (device, single workload) | Observed |
|---|---:|
| Native capture/JNI transfer | 366 ms |
| Checkpoint end-to-end capture/publication/readback | 778 ms |
| State size | 19,228,045 bytes |
| State+native+manifest allocated blocks | 19,263,488 bytes |
| Manual pause including native commit/quiescence | 195–258 ms |
| Exact restore end-to-end to paused | 843 ms |
| Stale exact rejection | 74 ms |
| Historical branch creation and restore to paused | 1,103 ms |
| First frame after explicit resume, exact / historical | 17 / 15 ms |
| Cold branch load stage | 513 ms |
| Native-only return to canonical | 267 / 315 ms |
| Explicit existing branch reopen | 333 ms |
| Highest observed process VmHWM | 271,032 KiB (~264.7 MiB) |
| Highest sampled Java/native allocated heap | 102,300,360 / 85,386,608 bytes (not simultaneous) |

Manual pause duration and paused restore duration are distinct; user waited between operations, so no uninterrupted-play or automatic background-checkpoint latency claim. End-to-end publication includes serialization and admission; difference is not a pure filesystem latency measurement. These are observed workload metrics, not universal bounds or instant-resume guarantee.

## Independent archive verification and cleanup

Private archive: the private QA archive. Complete pre-uninstall private tar SHA-256 `e4b4a380a8f79a82b6614921d611137f907d42e36f48b5d7a311d286c3fc2114`. Stable before/after device file digests, independent extraction 20 files, 21 directories, no symlinks. Four device PLSV generations across two journals independently parsed, history receipts checked; machine/native and HBR/PCM manifest digests, embedded EEPROM, captured RAM, selector checksum/identity and latest session CLOSED receipt checked. Latest canonical selector gen16 binds exact B, latest receipt CLOSED gen19. Host final independent audit likewise passes. Initial private snapshots (2 files, 10 dirs) independently verified before update; original initial APK and complete snapshots retained. All 1,153 archive files independently passed the SHA-256 manifest check before uninstall; manifest SHA-256 `22e5885d0129b88992f9d86b041992f78b822a5d1758b35b34627188126ee70f`. Device file inventory was rechecked immediately before archive finalization and matched. The exact-hash owned shared ROM and its empty directory and temporary UI dump were removed. Disposable uninstall returned Success; only production package `dev.plump.emulator` remains installed. Frozen binaries and unrelated owner docs rechecked. No push.

## Complete final regression gate

Final-source gate: BUILD SUCCESSFUL in 3m 56s; 466 Gradle tasks (87 executed, 379 up-to-date). All 16 explicit variant suites: 4,131 JVM tests, zero failures, errors or skips. The final runtime debug APK matches the device-tested build byte-for-byte. All original XML results and the final gate log are in the private archive.

## Remaining blockers / limits

- Acceptance requires independent mastermind review. Production integration remains NO-GO. One licensed EEPROM fixture, one ARM64 device, fixed renderer/configuration. Not a generic untrusted MELN parser; no import of arbitrary states, and checksum is integrity not authentication. Other cartridge types and wider ROM compatibility not established.
- No writable-SD machine-state coherence, DSi NAND/SD or combined authority. No new retention, pruning, periodic or safe-event checkpoint scheduling, or promotion UX. Legacy v1 checkpoint functionality not requalified for production by this work.
- Actual native unserialize failure and SIGKILL matrix host-side; normal physical-device restore/reopen verified, not Android process death during each transaction or power failure. Pending and invalid evidence preserved, not silently adopted.
- Frozen E4O-R residual native allocation/lifecycle risks remain; no new core revision.
- Poteto/pstack entrypoints unavailable; direct execution. No unverified model/account substitution.
- The old E4O-R admission guard was discovered to reject even recognized checkpoint folders; corrected and reran host/Android journeys. Normal unlock was needed before physical UI; a proposed headless fallback was discarded. Full final-source gate rerun after the correction, not conflated with the earlier successful intermediate gate.
