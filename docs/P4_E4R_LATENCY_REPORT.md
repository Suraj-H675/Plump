# P4-E4R — Low-interruption coherent automatic checkpoints

Status: delivered for independent mastermind acceptance. Recommend bounded acceptance of the measured automatic checkpoint path and exercised lifecycle cases; production integration remains NO-GO. Base: 580e830ef9abc82d4a0efb8b33836119a875f6e8 (accepted E4Q). No frozen core, proof, state format, save authority, retention policy or production package activation changed. Direct engineering execution: Poteto/pstack entrypoints unavailable. One isolated disposable APK, dev.plump.emulator.e4latency, installed once. All ADB operations explicitly targeted the designated I2202 test device; no other target operated.

## Method and root cause

Read the authoritative project sources and accepted E4P/E4Q implementation and archive. Inspected the pinned upstream Libretro implementation: serialize-size calculation caches the size after its initial sizing pass; the state serializer writes the MELN buffer at a stopped core boundary. Upstream section headers have reserved bytes, so a reused scratch buffer must be zeroed each capture. No simultaneous guest execution/serialization was assumed or implemented. The frozen optimized ARM core remains unchanged. The Android debug JNI adapter was compiled without optimization (archived host-compile-flags.txt); its vector construction and destruction loop byte-by-byte through allocator calls (archived adapter-disassembly.txt). The core itself is not the dominant cost. Native host capture total includes destruction and JNI return overhead after measured sub-stages, so residual is attributed to adapter cleanup/overhead, not a separately timed destructor.

Same APK, same frozen core, same new original CC0 audio/animation/EEPROM diagnostic. E4R_BASELINE selects the E4Q stop/restart and temporary vector path; candidate is default. Five ordinary baseline captures followed by clean close and reopen, six ordinary candidate captures. Each begins from a cold serializer cache (first capture), remaining warm. Baseline wrote native A, candidate wrote B; subsequent captures unchanged native. Both exercise a first changed native generation and repeated unchanged saves. Accelerated 5 s interval only for qualification; not a production timing decision. Baseline is instrumented equivalent path rather than the exact E4Q APK. Measurements are monotonic clock around actual guest frame completion intervals, including capture scheduling; not optical display measurements. Nearest-rank p95 equals maximum at these small sample counts. Ordinary comparable samples are separated from injected delays, process stops and user lifecycle events.

### Device latency (ms)

| Stage | Baseline median | Candidate median | Remarks |
|---|---:|---:|---|
| Completed-frame gap | 778.703 | 19.459 | 97.5% reduction |
| Frame gap p95 / max | 865.291 | 39.952 | n=5 / 6 |
| Cold frame gap | 865.291 | 39.952 | first in each run |
| Warm frame gap median | 777.017 | 19.449 | n=4 / 5 |
| Warm frame gap max | 795.010 | 20.545 | |
| JNI capture total | 422.410 | 14.897 | p95 429.462 / 36.562 |
| First serialize-size | 11.582 | 16.130 | warm 1–3 us |
| Buffer allocation/preparation | 245.496 | 1.417 | first 242.322 / 7.198 |
| Native extraction inside capture | 0.003 | 0.002 | 8 KiB |
| Actual Libretro serialize | 4.299 | 4.378 | max 4.327 / 5.487 |
| Native save recheck | 0.041 | 0.018 | bytes identical |
| JNI machine array allocation | 0.050 | 0.051 | reported phase, not separate GC guarantee |
| JNI copy | 7.615 | 8.209 | |
| Other JNI transfer | 0.040 | 0.048 | |
| Preflight admission | 73.446 | 88.013 | candidate outside stopped interval |
| Stop + pause receipt | 189.660 | none | baseline max 245.520 |
| Frame thread join | 0.072 | none | baseline samples include final stop, n=6 |
| Audio thread join | 42.412 | none | max 52.320; n=6 |
| Paused admission | 61.843 | none | baseline re-admission |
| Paused native verify | 3.407 | none | candidate worker verifies captured native |
| Paired validation | 1.178 | 0.040 | candidate off frame thread |
| Paused native reverify | 3.189 | none | worker verifies durable pair before publication |
| Candidate native verify | — | 8.102 | outside frame boundary |
| Changed native journal | 5.891 | 4.424 | one changed generation each |
| Changed native selector | 28.678 | 29.141 | one changed generation each |
| Restart + RUNNING receipt | 86.603 | none | max 110.902 |
| Candidate durable publication | — | 183.163 | range 178.155–185.890; prior E4Q median 193 |
| Total committed operation | 1045 | 318 | baseline 1021–1106; candidate 301–442; includes admission and I/O |

Baseline native-save admission 66.513–83.664, extraction 0.078–0.184; paused receipt ~63–71, running receipt ~79–110 during periodic restarts. Candidate no periodic receipt writes, frame/audio teardown or restart. Cold baseline first-frame-after-restart 4 ms, warm 3–14 ms; audio open 31–44 ms after thread starts. Compare source logs baseline.log and comparison.log; candidate final-close log adds four later audio capture gaps 35.112/18.625/21.660/17.606 ms. Across entire device evidence 19 recorded boundary gaps: 18 below 40 ms (including deliberately failed capture and pre-cut attempt); one intentional 1,240.957 ms debug hold for input/lifecycle testing. Other held captures stopped by lifecycle have no next-frame measurement; do not count them as ordinary capture observations. All six comparable ordinary candidates below 50 ms. No claim of universal DS latency or an all-frame pacing histogram.

### Audio and input

New fixture (tests/roms/p4-e4r-audio) synthesizes continuous looping PCM, animated console and interactive EEPROM A/B/C. Host actual 720-frame run produced 785,666 nonzero PCM values; frame CRC changed. Android baseline repeatedly tore down AudioTrack: stop-to-first-PCM 789.973–883.315 ms across five captures (median 807.255 ms), including real restart; one stop record shows 10,504 queued frames discarded. Candidate retained AudioTrack throughout six periodic captures, nonzero window up to 199,130 values, measured auto source gaps 35.698–43.060 ms and queued 9,197–9,543 frames at those gap observations, no measured queue depletion. Existing buffer (~0.32 s in initial comparison) masks short capture gap. Later audio reopen used smaller queue, e.g. 2,235 queued frames during 38.397 ms source gap. Audio evidence uses PCM values, submitted minus playback-head frames, source gap, queue depletion estimates, and deliberate teardown timestamps; not acoustic loopback or human perception. Some baseline stop logs lost on interrupted logging thread; first-PCM timestamps preserved. Core/post counts are logged; no physical display photodiode or full pacing histogram.

Runtime-only single-frame latch preserves a virtual-button rising edge that occurs entirely inside capture. Actual 65 ms A press during artificial 1.2 s hold consumed at frame 421, after captured frame 420. Earlier checkpoint retained A, next actual guest write committed B. Latch cleared at stop; no general multi-edge/stylus timing qualification, no claim of subframe input latency or broad stuck-input immunity.

### Memory / capacity

Comparison sampled process HWM 218.801 MiB baseline / 246.879 MiB candidate (candidate same process across close/reopen; HWM is lifetime not isolated). Sampled Java 49.793 / 78.539 MiB, native 80.478 / 80.201 MiB, separate peaks not additive. Full journey peak 276.809 MiB process HWM (E4Q 271.2 MiB), Java 113.832 MiB, native 80.951 MiB. Candidate retains one native scratch allocation (actual 19,228,045 bytes, bounded 64 MiB) zeroed each use, released on unload; Java capture arrays remain freshly owned to avoid reuse while publishing. At most one in-flight pair, no new durable dependency. GC/memory-pressure coverage remains limited. Each fixture checkpoint allocated 19,263,488 B = 18.37 MiB; eight = 146.97 MiB/ROM, 16 minutes of periodic-only capture at existing 120 s interval before cap, earlier with lifecycle events. Final private file blocks 597,520,384 B (569.84 MiB), checkpoints 577,921,024 B including damaged/unpublished, historical branch 19,296,256 B; excludes directory blocks. Archive compression is not sustainable storage allocation. Experimental cap/byte safeguards remain, no pruning or retention finalization.

## Implementation and authority

- nds_host.cpp / NativeDs.java: profiled capture, single bounded scratch zeroed each time, JNI returns independently owned machine/native arrays; existing frozen core mutex, actual serialization and SRAM equality check. Runtime-only frameLatched method ORs edge bits for one guest frame. No core/serializer format change.
- FrameCheckpointMailbox.java: bounded single request, run-token check, pending/claimed/completed states, cancellation of unclaimed requests, bounded wait for unclaimed request, claimed capture must complete before retirement. Frame thread captures only after retro_run returns. No concurrent execution.
- EmulatorSessionOwner.java: transition lock and storage lease cover admission, capture and immutable pair validation, existing journal and selector commit if captured native changed (or reuse exact verified authority), strict revalidation and existing coherent publication. Later guest writes stay in RAM until next durable save; cannot change captured arrays. Ordinary native flush cannot interleave with this transaction. Ambiguous possible native write failure blocks run. RUNNING receipt stays unchanged during ordinary periodic capture. Accepted manual/paused path retained and profiled. Historical auto disabled.
- DsActivity.java: desired foreground/pause state reconciled by worker, cancel unclaimed request on lifecycle stop, finish claimed work before retirement/handoff; coalesced periodic triggers, deferred one open/close intent, asynchronous pause/close, retained user-paused state. No waiting for storage in UI callback for exercised periodic-pending cases. E4R instrumentation debug/disposable scoped, evidence cap expanded to 512 KiB.
- Package/build manifests and admission identity isolate the disposable APK. Native workload generator and host probes pin two known ROM identities; no owner ROMs accessed.

Host real frozen-core probe captured A at frame 180, advanced live guest 180 further frames to B before publication; first committed A and next B, exact restore B, stale A refused, historical A -> C independent, canonical B retained. Separate Alpha A; capture fault and capacity deferrals, no loop restart; both CLOSED. Real host cold serializer size ~16–18 ms and warm ~3 us, actual serialization ~3–5 ms, allocation ~7–14 ms; supports measured Android bottleneck. Final host pass PASS_E4R_FROZEN_FRAME_BOUNDARY_TWO_ROM; E4Q real host regression also passed. Independent host audit 4 valid checkpoints, 2 replay receipts, 1 historical branch, both CLOSED.

## Actual Android lifecycle and recovery

| Case | Observation |
|---|---|
| Background during capture | Artificial 1.2 s hold, HOME, owned completion, PAUSED receipt reconciled, normal hot return/resume |
| Background during delayed publication + early foreground | 4 s hold, hot return 23 ms before completion, reconciled then resumed |
| Pause/resume while pending | desired=true then false during 4 s publication, resumed after reconciliation |
| Recreation during capture | Old Activity destroy while switching, new owner waited; exact checkpoint 7034a434-9dc6-4205-9be2-4bd1034d0fe3, paused=true preserved |
| Recreation during publication | 6.5 s hold; old owner retired cleanly after publication; new owner reopened verified native B, paused=false and resumed; not exact replay when frame mismatch |
| Switch during pending publication | 6.5 s hold, Open queued, picker appeared only after completion, switch to audio ROM, explicit native fallback and real playback, clean close |
| Repeated triggers | 6.5 s hold exceeds 5 s test interval; one capture/publish, no overlapping second capture in observed hold |
| Failed capture | Debug unsupported one-shot, deferred and running, next ordinary capture committed |
| Cancellation | 6.5 s delayed pre-rename cancellation; unpublished pair preserved, running continued |
| Capacity | Limit=1 with existing history, deferred before capture, no thread teardown; no deletion |
| Death after durable publication | Actual SIGKILL PID 32281, RUNNING receipt, cold explicit exact B checkpoint 23929f76-e63e-4ca3-8737-7901b807a3e8, 813 ms |
| Death before rename | Actual SIGKILL PID 8495 at E4Q_CUT_READY BEFORE_RENAME; latest RUNNING receipt gen 35, unpublished pair remained |
| Damaged newest | Preserved original e4a66fd3-35ac-4f24-ab97-0586571af376; zeroed first byte in owned disposable state only; checksum mismatch rejected; earlier 8371e2dd-3d57-431b-861b-37bc7b2de36c exact restored 1006 ms |
| Native fallback chooser | Explicitly selected on two occasions, continued real guest playback; no auto crash-state load |
| Stale canonical | Generation-1 A rejected when B latest (93 ms) |
| Historical isolation | Actual A restore from abda0129-c9cb-42b0-8f42-827af127540f, branch 4b812aea-08f2-4d17-afdd-317419da1cff, two guest writes -> C, return canonical B |
| Separate ROMs | Actual audio diagnostic and original Alpha distinct executables/ROM hashes, both independent native journals A->B |

Final archive verifies 27 intact published auto checkpoints (audio 15, Alpha 12), 2 complete unpublished candidates, 1 deliberately damaged published slot with original separately retained, 4 replay receipts, 1 historical branch, two independent canonical selectors with B and CLOSED receipts (audio gen30, Alpha gen41). No unrestricted import, no automatic crash-state load, no deletion. Process-death tests are not power-loss guarantees.

## Regression and exact evidence

4195 JVM tests, 16 variant suites (262 each except E3interrupt 265), zero failure/error/skip. Production/E4general/E4runtime assemble and lint passed. Full gate 5m33s, 466 tasks. Original XML, native host evidence, app logs, exact fixture hashes and disassembly archived. Three APK copies byte-identical to final built APK. Independent private extraction verified every file hash, directory and link inventory, before/after/device pre-uninstall inventories identical. Independent audit validates journal payloads, selectors, identities, actual MELN embedded native and RAM, checkpoint manifests, replay receipts and historical dependencies. 119 files, 51 directories, zero symlinks.

Archive: retained offline; location not published
891 SHA256SUMS entries verified; SHA256SUMS hash 2ded5e4c40ed6ec48d93473ba24b4acfab0315fb226f5127eecbfd55c2cfa2d8.
Exact APK e197279bb7b7a8455b1da815a5128221726d107c597fa1bc49084d7bf586cf58
Complete private tar.gz 4777f7ecaf814b89319794a9190670e9a94b048bfffa788c2ba8680cc3857d51
Frozen host core 80bd1ae5891c39915bfc79b5fea23ff8ff737215819e6a8e82745a47ffa1512c
Frozen ARM core 49b428ed25528a1c67f8ade80097ba4cae217233a3da8beef98c6b77e08e4bbd
Frozen proof 63432c878ddff5174c9aa8da2bb158836321d744dade3a1926613bca59e1dc5e
New JNI host 751d2ef5cf7842306107e3b968b6e92a6a8b6d1780238ec779f99523c56a5e54
Alpha fb4a27fc4f26179ae6e6dcef28d028798f66c8d46ea6fe7684aca7e0759449f6
Audio e20554ef3117ea774d0f572148837637716d1c4af49b0f4b3c8ca17007c20a67
A b4d4674129a630ac45507b62713dfdcbe70e70d42de945e32e18dfecb1f127bf
B 6fd2bc968e9507b0d854ca0980f83c9b603a6a1455d69607ad9e289ee645e07b
C 6fcbae83a708a9d0fe81e287de8001cb490422579e033df7df78024c9e27ae66

All prior accepted binaries and owner docs checksummed unchanged. Exact owned shared fixture hashes verified before removing only those files and owned picker XML. Archive verified BEFORE uninstall. Only production dev.plump.emulator remains installed on designated I2202. No push. One local commit on main.

## Limitations / decisions

- Use frame-thread immutable pair and existing native journal authority rather than waiting for durable I/O at stopped frame; retain serialized storage owner. Do not preempt claimed serializer or abandon it on timeout (avoids unsafe retirement; a hung core needs fresh process; no comprehensive watchdog).
- Scratch memory reused but no Java buffer reuse while publisher owns bytes. No optimization flags/core change necessary for measured target. JNI cleanup residual inferred from disassembly and total, not directly measured; no independent timing for storage lock contention separate from admission.
- Ordinary capture gaps measured at guest frame completion; p95 small-n and no full all-frame presentation pacing, no acoustic loopback, no continuous audio guarantee across actual user pause/background. No comprehensive multi-touch/stylus/input stress. 30 s ordinary native flush remains on frame thread and separate admission logged up to 364.453 ms in comparison; not a measured global maximum frame gap. This is a remaining production performance blocker. Safe-event pauses remain asynchronously durable, may wait for publication; not instant, and queued switch waits until ownership resolves. Artificial held publication intentionally prolonged; no general stress of all concurrent import/lifecycle cases, no native I/O fault injection in optimized device path or real OOM/LMK.
- Two CC0 workloads, not commercial compatibility or all Android devices. Comparison HWM lifetime rather than separate cold process; full journey memory increased. Broader memory pressure, full frame/audio qualification still needed.
- E4Q recovery semantics and experimental cap retained. No production rolling retention, no automatic deletion, no checkpoint capacity expansion outside disposable override, no writable SD coherence or production activation. Unbounded history exposure after cap. Explicit next milestone only as assigned by mastermind: dependency-closed retention; address residual native-flush stalls and broader latency/audio/memory qualification before production.
