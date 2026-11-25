# P4-E4S — Dependency-closed automatic checkpoint retention

Status: **bounded experimental qualification for mastermind review; production NO-GO.**
Base: accepted E4R b432581f2a233436af658e2532202d858824723c. Main checkout.
Actual host and Android rolling histories, independently archived before every
removal. No production deletion activation, no previous milestone retirement,
no native-save/branch/manual deletion, no writable-SD checkpoint extension.
Poteto/pstack entrypoints unavailable; direct engineering. One fresh disposable
Android package dev.plump.emulator.e4retention, one installation; all ADB calls
explicitly targeted the designated I2202 test device.

## Dependency graph and policy

Read authoritative project sources (especially SV-01..10), E4C/E4I retention
designs and E4P–R code/evidence. Reuse the E4I independent inventory primitives
and real CheckpointStore, ActiveTimelineStore, HistoricalBranchStore,
GameSaveStore, SessionReceiptStore and StorageOwnership. No new save authority,
core change, checkpoint format or promotion protocol. NativeSavePromotionStore
and backup namespaces are fail-closed blockers in this experiment; not parsed
as eligible for reclamation. Actual branch reopen requires source checkpoint
via HistoricalBranchStore.openCoherent even when immutable pair is duplicated.

| Vertex / dependency | Protection |
|---|---|
| Both PLSV slots and PLHR history marker | Never removed; independent CRC/hash/geometry and ROM checks; latest matches committed selector |
| Both selector slots (PREPARED/COMMITTED pair) | Verify checksums, identities, adjacent generations, same transaction/body, journal reference; source and coherent IDs pinned |
| Manual PCM v2 | All retained, unlimited count; storage capacity still applies |
| Latest two exact and latest two structural records | Pinned, full pair and MELN embedded native/RAM checks |
| Captured native generation + digest | Newest representative pinned even after journal advances; strictly more conservative than initially proposed |
| replay.ok | Verify hash and core+machine+native binding; pin checkpoint, require earlier replayed exact candidate before retirement |
| HBR v1 branch | Never delete branch; independently verify immutable pair, journal, source edge, both identities |
| Live resume | lastAutoRecord passed as pin; existing session transition/retirement gate excludes competing handoff, owner and chooser. Cold prefs identify ROM URI/hash, not checkpoint |
| Pending checkpoint, branch, promotion, invalid data or legacy checkpoint | Refuse whole-plan retirement, retain all evidence |
| Local/portable backup, SD/other namespace, unknown SAF | Refuse rather than infer independence; only explicitly known read grants and exact staged fixture URI/hash supported |
| Retirement intent/tombstone | Preserve; blocks further retirement. Native fallback and intact checkpoint chooser remain available; explicit host rollback only |
| Ordinary unpinned older coherent automatic checkpoint | Candidate, never delete until successor durable, independently verified archive and closed dependency plan |

Legacy pruneAutos now restricted to legacy GBA records, never DS or coherent
records; new unit test verifies eight legacy DS automatic records preserved.
Existing GBA test policy unchanged. No production rolling host opts in.

Experimental host six autos/ROM, per-ROM 112 MiB and global 224 MiB automatic
allocation budgets; actual Android 6 audio / 7 Alpha, per-ROM cap*20 MiB and
global 2*cap*20 MiB auto allocation, existing coordinated overall allocation
and free-space floor. Count includes pinned autos. Manual/branch/unknown bytes
still count toward coordinated total. Headroom 69 MiB (maximum 64 MiB state,
1 MiB native, 4 MiB metadata) before new capture; actual payload admission also
checked. Headroom uses allocated blocks not compressed archives. One replacement
above cap allowed only for periodic E4R frame-boundary path after external
archive admission. If no eligible candidate or cap already exceeded, refuse.
Safe-event capture still uses existing cap deferral. Per-ROM current scope:
no cross-ROM retirement for another game's replacement. This is not final
policy, and a changing native generation can consume additional permanent pins.

## Transaction design

Host-only planner scripts/p4-e4s-retention.py uses actual st_blocks*512,
lstat dev/ino/size/timestamps and SHA-256 for complete bounded namespace,
strict PCM/HBR/selector/journal validation, edges, reasons, eligibility, byte
budgets, expected reclaimable allocation, full fingerprint. Stable sort by
generation/id. Under the same permanent POSIX record lock as StorageOwnership;
stale or changed plans refused. Fresh owned fixture marker/path required.
Archive complete pre-removal history and independently compare every member
with inventory. Persist exact plan/inventory/archive. fsync exclusive intent,
revalidate snapshot, atomic same-filesystem rename to .retired-ID, sync parent,
revalidate survivor and candidate bytes, unlink only the three identified
regular singly linked files, fsync each, remove empty tombstone and sync;
re-audit survivors and publish measured allocation receipt, then clear intent.
No false success for interruption. Host explicit --recover verifies archive
and live survivor identity before reconstructing original slot with staged
fsync/rename; retains intent and any partial tombstone for review.

Android: E4SArchiveRetention is deliberately disposable debug package-specific,
explicit E4S_ROLL flag + fresh token in cache/e4s-exchange + fixture ROM allowlist.
Independent controller scripts/p4-e4s-device-archive-gate.py collects complete
private tar (including evidence and exchange), verifies every stable object
against device inventory, verifies exact ROM URI, builds closed graph from
extracted files with original device allocation counts, responds to one
nonce/request digest with archive and plan hashes. Logs/exchange are explicitly
non-authoritative and excluded from stability comparison (still archived).
Under existing owner transition lock and StorageOwnership lease, app rechecks
whole private stable inventory (content, device, inode, link count, allocation),
candidate kind and age, both exact candidates, replay receipt, latest two
structural/exact, newest representative of each captured generation+digest,
selector/branch/preference reference and live boundary pin. Intent exclusive
fsynced, atomic quarantine, full inventory recheck, exact three-file cleanup,
surviving inventory and exact candidates rechecked, allocation measured before
result and intent cleanup. E4MAdmission recognizes only matching known
retirement tombstone for cartridge recovery; no cleanup/resume of retirement.
No external approval = no reclamation. Test controller is not a production
dependency or proposed user workflow.

## Genuine host rolling history and interruption

New E4SRollingHostProbe reuses frozen real E4P/E4R guest path, executes guest
before publication; two distinct Alpha/Beta ROM identities (same diagnostic
executable with distinct title/CRC). Each writes A, B, restores A only as
historical, writes C on branch, retains manual state, replays exact B, then
nine more periodic captures with rolling. 14 completed retirements, 7 each.
Six retained autos/ROM, two manual checkpoints, two branches, canonical B,
latest and earlier exact real replay after rolling, existing source branch
reopened, stale A exact refused, capacity=1 safe deferral. Host planner external
calls occur between captures, not concurrent wall-clock rendering benchmark.
Actual reclamation 19,238,912 bytes each (18.35 MiB, conservatively includes
intent) = 269,344,768 bytes total. Allocated namespace after each completed
cycle: 154,038,272 B for first ROM and 308,072,448 B for two. Complete prior
private trees archived before each removal; archive storage is not reclaimed.
Final stricter policy re-inspected host graph and repeated 20-case negative
matrix, source unchanged (initial matrix also passed; first harness attempt
failed due incorrect byte-budget test accounting, fixed, no unapproved removal).
Six actual host subprocess SIGKILL cuts: intent, rename, machine unlink,
native unlink, manifest unlink, cleanup. Original full slot intact or explicitly
reconstructed from verified archive, unresolved intent and partial evidence
retained; subsequent retirement denied. Other tests: stale plan, changed pin,
corrupt manifest, missing object, unexpected file, symlink, hardlink, unknown
backup, pending promotion, pending checkpoint, lease conflict, no eligible
candidate, insufficient headroom (synthetic observation, no disk fill),
filesystem error (archive path blocked). Host root names/inventories archived;
negative cases are disposable copies of this milestone only.

## Actual Android rolling and replay

Audio (E4R nonzero PCM/animation diagnostic) created A, manual state,
native B, exact B replay; historical A -> C, return canonical B. Six-slot
history filled and 3 actual retirements. Latest checkpoint 374d2279-f967-4030-aaef-926c376d718c
exact replay 1039 ms, earlier 50d8bec0-4f7f-47d0-b10b-d4cdfcdd934e 765 ms.
Audio branch 9c0be2a4-5809-447b-bb08-475fcf5983c6 source
3151f822-e9ae-4c54-969d-64e99b92f119, manual c3724960-da5d-4dc6-bd8c-c159541de83e.

Alpha initially committed blank native gen1 at ordinary native flush, then
A gen2 and B gen3 via real input. Exact B replay, manual
307c7304-c05b-4c4c-a154-0748b6b9df9a, historical A source
330a6af3-87e8-430d-92b4-50e8545c4cd4 -> branch C
497e31bf-e29e-491e-9293-50614412aa41, return canonical B.
First rollover at six-slot cap: planner approved old gen1 but device guard
refused because it was last representative of captured generation. Durable
replacement remained, no removal. Corrected host planner to protect all
captured generation representatives, no device code or APK change. Raised
experimental cap to seven to accommodate preserved slot. Three completed
retirements at seven-slot cap. Latest b559a852-d938-4e09-a059-9c65cbd800cb
restored 1027 ms, earlier 31dc7958-ef19-40fa-adfb-8881e2591305 restored 1036 ms,
full 4 MiB RAM verified. Existing branch C reopened 670 ms, return B 299 ms.
A direct manual attempt immediately after exact restore was refused (no
positive guest execution boundary); resumed and paused then manual succeeded.
Some UI test taps were missed and retried based on actual picker bounds;
no false claim of an Android stale-exact refusal in E4S (host did verify it).

Each of 6 actual device removals reclaimed 19,262,976 B (18.37 MiB)
conservative allocation, total 115,577,856 B (110.22 MiB). Audio namespace after
retirement 154,398,720 / 154,402,816 / 154,406,912 B. Two ROMs after Alpha
retirement 327,992,320 / 327,996,416 / 328,004,608 B. Minor metadata growth.
Actual per-ROM automatic counts 6 / 7; manual and branch allocations retained.
Final entire private allocation 347,789,824 B (331.68 MiB), includes cut
tombstone, log and archive exchange. 16 independently verified pre-operation
device archives (8 admissions and 8 retirement plans, including one guarded
refusal and one cut); separate prior audit checked all tar members and extracted
contents.

Physical cut: actual SIGKILL of disposable process at observed atomic
quarantine transition, intent 111e4402-0ae2-44f3-9594-64d7df6f94ab, candidate
2d370ffe-9813-42e2-a439-b6974fc86c17, replacement
b3cb3885-b406-4601-8fe7-a87e7da20071. All three candidate files survive in
tombstone and match archived original; no reclamation result. Cold explicit
chooser excluded tombstone and offered replacement and earlier verified
recovery; replacement exact restore 790 ms and full RAM/native B verified.
Further automatic attempts deferred at cap; did not observe explicit
Unresolved retirement intent message after re-enabling via onNewIntent,
so intent-specific Android admission refusal is not claimed. Host explicitly
verified unresolved intent blocks retirement. App closed; both latest receipts
CLOSED. No real power-loss or device cleanup cut after each individual unlink
tested; six host process cuts cover those boundaries. No on-device rollback
executor; tombstone remains for review, entire prior archive available.

Independent final verifier tests/roms/verify-p4-e4s-final.py compares tombstone
with exact prior archive, verifies intent/plan/request hash, absence of
reclamation result, builds separate copy projection of published history
without changing archived evidence, resolves complete surviving graph. Final
15 intact published records (13 auto, 2 manual), 7 replay receipts, 2
historical branches with C, 2 independent canonical B authorities, 6
successfully retired IDs absent from live tree and all archived, 1 preserved
tombstone. Projected graph 30 edges; 11 protected / 4 structurally eligible,
actual unresolved intent prevents any retirement. No auto crash-state loading.

## Latency / memory

16 measured ordinary boundary gaps min 16.932 median 22.610 p95=max 46.255 ms
(nearest rank). All below 50 ms, accepted E4R median 19.4585 / max 39.952 ms.
Publication 16 samples median 201.042, min179.488 max224.196 ms.
Admission 16 completed min74.198 median6135.596 max48226.438 ms; includes
archive gate wait. Device full inventory scan 16 median373.5 range196–627 ms,
admission approval 8 median23051 range11498–47737 ms; retirement approval
8 median23166.5 range12342–25482 ms; retirement stage 7 completed including
refusal median23356.678 range13495.290–26981.244 ms.
Full completion-gap windows (3s) 156, 28,023 recorded gaps in windows,
window p95 median20 max23 ms; window maxima median25 p95 42 max737 ms.
No all-gap raw histogram and not physical presentation timing. Separate
ordinary synchronous native flush 8 samples median264.582 min94.811
max734.156 ms; one 737 ms full frame gap. Queue depletion/underruns observed
during flush; not falsely attributed to serializer. Some frame gaps while
autoPending include ordinary flush just before transition. Nonzero audio
fixture actual gameplay; no acoustic loopback. Process HWM 284.566 MiB, sampled
Java peak119.173 MiB, native80.217 MiB, RSS284.195 MiB (not additive).
Retention planning and cleanup on owner worker, not gameplay thread.
However external archival gate holds transition and lease tens of seconds,
defers native flush and user lifecycle resolution; unacceptable as production
UX/durability exposure. Not a production architecture recommendation.

## Regression / scope limits

Full final gate 4,211 JVM tests across 16 variants, zero failure/error/skip.
Production/E4general/E4runtime assembly and lint passed (6m8s, 466 tasks).
Final APK matches exact build and pre-uninstall byte-for-byte. Frozen native
identities retained: host core 80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c,
ARM core 49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd,
proof 63432c878ddff5174c9aa8da2bb158836321d744dade3a1926613bca59e1dc5e,
E4R JNI host 751d2ef5cf7842306107e3b968b6e92a6a8b6d1780238ec779f99523c56a5e54.
Only disposable APK enabled with explicit archive gate. Prior archives and
unrelated owner docs unchanged. All file allocation claims refer to observed
live namespace st_blocks, not filesystem-wide free space or archive size;
archive storage remains intentionally allocated. No independent backup/SAF
semantic closure for arbitrary production namespace: conservative blocker.
Protected histories may exceed budget, especially replay receipts or many
native generations; no automatic eviction of pins. Need mastermind decision
on safe bounded pin policy, robust local retirement protocol with no external
controller, actual lifecycle and native-save flush performance, complete
backup/portable import dependency schema and device cut/recovery before
production. No general commercial compatibility claim. Recommend bounded
acceptance of disposable proof, not general sustainable production retention.

## Evidence / delivery

Archive retained offline; location not published
Exact APK SHA-256 59832077d3b52e82be54c304fa4f9e319f3178bd51ac4dc3e1b95dd87ae7678f
Final private tar SHA-256 c042ea796b74195347b3b45a54c796d86b747b7a4b711ae7701ded21c76ece17
127 private files, 44 dirs, 0 links; before/after inventories identical,
extracted file, directory and link inventories exact. Prior histories/negative
copies, complete device private archive, all exact APK copies, request/approval
plans, actual logs and regression XML archived. Archive checksum manifest and
final uninstall verification recorded below.

Archive manifest 4,616 entries, all verified before uninstall. SHA256SUMS
9e1dca6b69724a8af65383a951a838f9c5047e37ba4958e3e97da8b74fbd89e1.
Source equality checked for 3,860 host regular files and each prior device
archive/plan file, directory and deliberate negative-test link inventories
verified. Independent pre-uninstall phone inventory repeated and identical.
Exact staged ROM hashes verified, removed only those two disposable fixtures
and owned picker XML; uninstall returned Success. Final designated iQOO
package list only package:dev.plump.emulator. No push.


### Public-source reproduction note

The milestone and artifact identifiers above describe the original local test
runs, not a new device acceptance or a public release. The public archive
controller requires both an explicit test-device serial (`--device`) and the
fresh disposable installation's expected owner marker (`--run-id`). It will
not select a handset automatically. Each request stays bound to that same run;
losing the connection or the owner marker stops the controller without admitting
a replacement. The public targeting checks use a fake ADB
executable; no physical-device result is claimed for that adaptation.
