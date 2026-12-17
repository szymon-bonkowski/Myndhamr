# Detect missing object views before leaving the scene

## Status
Completed
## Purpose and user-visible outcome
Collect overlapping object images automatically and show missing directions at review.
## Scope
Android recorder, shared deterministic policy, Compose status, offline replay and acceptance.
## Non-goals
No reconstruction changes, segmentation, new sensors or enhanced images.
## Current state
471676a. CaptureRecorder stores manual current-frame I420 and paired depth with exact Camera2 association. Desktop Ingest consumes keyframe flag. v0.2 reference has 68 images among 2116 records. v0.3 acceptance JSON reports 331345 points and three passing exports.
## Contracts and invariants
Keep v1 frames, IMU, source clocks and assets intact. Append frame-ID keyed SessionEvents. Only persisted, quality-qualified views earn coverage. Keep manual override and interrupted recovery.
## Mathematics / algorithm
ARCore column-major T_world_camera in metres, Y up, forward -Z. Triangulate centered object from sufficiently separated accepted optical rays by closest approach, reject backward, parallel and inconsistent intersections. Freeze reference and first horizontal bearing. Quantize object-to-camera azimuth in 12 sectors and elevation into low/high bands. Require visibility cone, distance and quality. This estimates viewpoints only. Protect overlap with small translation/angular steps, detect gaps. Test translated centers, noisy repeats, complete and partial orbits.
## Implementation map
shared/domain owns pure gates and guidance. Android samples luma on GL before packing selected assets, bounded FIFO persists frames and events. desktopApp test tooling replays stored RGB to a separate subset.
## Milestones
### M1 — deterministic measurements
Pass :shared:domain:jvmTest on image, tracking, spacing, orbit, noise and preflight fixtures.
### M2 — capture and replay
Pass :androidApp:testDebugUnitTest :androidApp:assembleDebug :desktopApp:test. Replay reference and check-sparse-acceptance.py on new subset.
### M3 — physical proof
Install debug and instrumentation on SM-S948B, check CaptureDeviceTest, short gate probes, partial review and improved final orbit. Pull, validate every asset and event and run desktop reconstruct and unchanged sparse checker.
### M4 — regression and closure
tools/validate.sh, emulator JNI/native and gh run view for pushed branch. Close only with verified evidence.
## Test and validation matrix
M1 synthetic, M2 recorded, M3 live and M4 CI. Compare counts, residuals, runtime and memory.
## Performance / resource budgets
Bound sample grid and candidate cadence, existing 32 MiB FIFO, fixed coverage memory, avoid disk on GL. Measure per-stage ns and queue high water.
## Migration and compatibility
Optional events only. Old readers retain all selected frames. Preserve old manual-only captures.
## Failure handling
Defer missing metadata, report tracking and image failures, block unusable review with option to save interrupted. Preserve writer failure handling.
## Risks and mitigations
Off-center framing and AR drift can bias rays. Require centering and report uncertainty. Validate overlap using COLMAP.
## Subagent/model plan
Lead owns policy, geometry, integration and review. Luna high for bounded UI and offline adapter work after interface definition.
## Progress
- [x] M1 — baseline Android unit tests and six new common JVM tests passed (including 4/24 partial, 12/24 single band and 24/24 full).
- [x] M2
- [x] M3
- [x] M4
## Decisions made during implementation
Use event journal to avoid format migration.
## Discoveries
Authorized SM-S948B transport 15, 168G available, app 0.1.0. Preserve pre-existing local AGP update.
## Evidence log

### M2 recorded evidence and integration
Baseline :androidApp:testDebugUnitTest passed. Inventory rejected uncommitted AGP 9.5.3, isolated as stash a4545de25363fe4f98d1470fdea7bba8c71537d6, pinned 9.4.1 inventory passed. An overlapping native rebuild was stopped and serialized. SparseCommand requires three eligible views, so preflight blocks below three usable frames. Compose ring markers now use the indicated elevation, and preview has a physical center reticle.
Replay of 10ff175e-1ee9-4583-ac88-ce95c700c790 stored RGB only (2048 non-RGB records unavailable for image gates) kept 61/68, seven redundant. build/v04/reference-sparse passed check-sparse-acceptance.py with 61/61, one component, 4676 points vs original 5118, mean/median/p95 0.749/0.660/1.639 px vs 0.723/0.632/1.617. Metric inliers 50/61, max residual 161 mm, raw depth ratio 0.9960. Replay 54% WARN. First replay worker 15.38 s vs historical 9.19 s under different concurrent build loads. No speed claim.

### M3 rapid-stop crash
Initial Samsung instrumentation crashed in nativeSharedCameraCaptureSessionClosed (build/v04/first-crash.log). CameraDevice.onClosed could release ARCore before the wrapped capture session closed. Serialize normal shutdown through configuration and session onClosed before device.close. Retain explicit timeout failure. Repeat rapid stop, active scan and background cycles.

### M3 repeat and gates
Rebuilt 9.4.1 debug 0.4.0, installed on SM-S948B Android 17. CaptureDeviceTest passed in 16.509 s including rapid startup/stop, two repeated scans with event provenance, HOME interruption and restart. Probe 2cecfedc had 94 candidates, 39 tracking rejects, 19 dark rejects, 13 auto. Fast pan a76c4461 had 361 candidates, 42 tracking, 259 redundant, 5 motion, 27 interval, 27 auto and 1 explicit manual. Interrupted cancellation retained evidence and passed replay audit. Physical motion gate triggered, no blur-only decision in that pan. Synthetic defocus test passed. First tools/validate.sh passed including 10/10 controlled, 4675 points, 52 object tests. Desktop replay fixture now independently checks 4 to 2 with depth and confidence. Rerun exposed /proc ESRCH after PID reaping, accept IOException only if process path has disappeared. All 31 desktop tests then passed.

### M3 partial review and M4 local checks
c9dfa8fa-9970-4087-a8c5-4f17ce0e4103 partial review captured in build/v04/partial.xml. UI reported 15 useful, upper 3/12, lower 0/12, WARN 12%, clockwise recommendation. Continued without changing session. Upper ring reached 12/12 and prompted lower camera. Final local tools/validate.sh on 2e3e2e6 passed with 158 host JVM/Android test executions, 8 sparse, 4 metric, 52 object, controlled 10/10 4676 points, max 0.770 mm, depth ratio 0.99985. Emulator-5554 explicit JNI 2/2 and x86_64 native tests/benchmark passed. CI 49935643350 running.

### M3 final acceptance
The user walked the centered orbits. At 83%, missing low sectors 7–10 prompted retracing the last half lap from lower down. Device review reached READY (24/24) and completion persisted the project. build/v04/final contains scan.tar (SHA-256 7607ca67b07eeeaf8d02390e1eb9cfe6c3fc704b319fac3b04f06c01ffe7dbeb), replay.jsonl, inspect.json, accepted.json, status.json and sparse/diagnostics.json. Review UI dumps are build/v04/{partial,final}.xml.
- 182.036 s AR span, 4360 frames (4346 tracked, 14 paused). 1412 candidates, 204 automatic and no manual frames. 1000 redundant, 4 tracking rejections, 204 interval deferrals. No overload, exposure, blur or motion rejection in this scan. Median spacing 0.500 s, 65.79 mm and 5.14°, p95 2.499 s, 82.83 mm and 6.84°. Maximum angular step 11.03°.
- CaptureProject validation plus check-guided.py --acceptance passed. All 4360 embedded Camera2 associations exact. All 204 I420 provider-linked current frames have intrinsics, pose, original timestamps, guide reason and paired raw/confidence and smooth assets. Cross-clock numeric equivalence remains unverified. Independent JVM replay of logged statistics and raw poses via build/v04/{observations.py,Replay.java} matched all 1412 final, 361 pan and 94 initial decisions, percentages and preflight outcomes.
- Selector median/p95 0.529/1.432 ms including coverage 0.034/0.079 ms. Sampled luma median/p95 1.731/4.891 ms. Max selector 18.39 ms and quality 14.18 ms. About 7.76 candidate updates/s, 13 guidance changes. Queue peak 14 tasks. Sampled PSS roughly 412–476 MB across debug probes and scan. Process gfxinfo 8.18% janky frames, p95 18 ms, includes previous probes. No observed ANR, queue failure or further crash. Camera disconnect confirmed.
- Unfiltered desktop reconstruct and check-sparse-acceptance.py passed, 204/204 registered, one component, 16756 points, mean/median/p95 reprojection 0.646/0.514/1.620 px. Worker total 44.07 s. Metric scale 0.1618574, 204 inliers, median/max position residual 6.13/28.64 mm. Raw sparse/depth median ratio 0.99516, median absolute residual 14.95 mm and p95 179.49 mm. Sensor agreement is not independent metrology.

## Final validation
[Remote run 49935643350](https://github.com/szymon-bonkowski/Myndhamr/actions/runs/49935643350) passed on executable revision 2e3e2e60f654d7055b71414fd98afcb14b5e04fb. Downloaded XML reports verify the same 158 JVM/Android host tests with zero failures, errors or skips. Logs verify 2 executed JNI tests, emulator native tests and benchmark, controlled 10/10 with 4676 points, Python suites 8/4/52 and build/lint checks. Subsequent commits only document results. Samsung installed base APK and final local debug APK SHA-256 both 062ddaf8270e43e9c48c3e4c009fa7bb41bb858c54a44208f28ce95247d20b54.
Local evidence archive at ~/Documents/Myndhamr/acceptance/v0.4/2026-12-17-c9dfa8fa includes the byte-compared final scan archive and validation reports. Raw evidence excluded from Git.

## Outcome
Completed v0.4. Automatic capture preserved all required measurement associations, manual override and interrupted recovery. Missing-view guidance led from WARN 3/24 to READY 24/24. Unmodified sparse criteria passed for both recorded replay and the final all-automatic scan. Estimated viewpoint coverage cannot establish surface completeness or guarantee reconstruction in other scenes. Live fast motion triggered the motion gate, while blur-specific rejection was demonstrated on controlled fixtures. No release published.
