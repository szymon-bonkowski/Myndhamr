# Guided object capture (v0.4)

Use a static textured object with space to walk around it. Center the same point in the reticle, arc slowly at object level, then repeat from above looking down. Teal dots are covered sectors. Amber follows the camera and white marks a suggested missing sector. The outside ring is low and the inside ring high. Review pauses selection while keeping the camera and metadata recorder live. Continue adds evidence to this scan. A blocked scan can be saved interrupted, and warnings allow explicit completion. Home saves interrupted. Manual-only mode and the manual button retain the tracked, calibrated current-image requirement.

## What is measured

The common domain GuidedCapture and GuidePolicy implement a sequential, bounded selector. Android samples at most 10 candidates/s in AR frame time. It keeps all admitted metadata and copies I420 and available paired depth/confidence only for selections. The GL owner samples roughly 2,200 luma locations synchronously before releasing the current image. Storage and diagnostic serialization use the existing bounded writer. Above half its byte budget the selector defers image acquisition.

The central two thirds of Y approximate the centered subject. Mean absolute four-neighbor Laplacian below 3.2 levels signals blur. This inexpensive high-frequency measure can also respond to noise. Contrast below 8 levels, mean outside 26–229, or 60% of samples at Y ≤20 or ≥234 indicate severe exposure or information loss. These are conservative engineering defaults, not calibrated optical MTF. Explicit manual overrides retain bad-image reasons and earn no quality credit.

Require exact Camera2 association and rigid tracked poses. Reject more than 1.1 m/s or 85°/s between candidate poses. After the first usable image require 220 ms and 25 mm baseline, then either 65 mm translation or a direction change of 5° (less for narrow lenses, capped at one tenth of the smaller field of view). This aims for small steps relative to field of view. A jump exceeding 35% of the smaller field is a preflight warning. This proxy cannot establish feature correspondences. Validate actual overlap with the unchanged sparse pipeline.

For column-major metric T_world_camera, rays originate at column four and point along negative column three. At least three earlier rays must triangulate with the current ray at angles between 24° and 156°, positive ranges 0.18–4 m and closest approach within 20% of the shorter range. Freeze the coordinate-wise median midpoint. The bootstrap retains 48 recent qualifying rays. No assumed origin or depth. Project object-to-camera bearings around world +Y from the first horizontal view. Each 30° sector has a low and high band split at 30° elevation. Exclude near-vertical, out-of-range and off-axis views. The 3° pointer deadband and sticky missing target stabilize guidance. Most cues need two observations. Tracking loss is immediate.

Coverage estimates viewpoints. It cannot certify visibility behind an occluder, segmentation, center accuracy or AR drift. Fewer than three usable images block normal completion. Readiness requires 36 usable images and 10 sectors per ring without history warnings. A high fraction of tracking, camera or quality failures, large jumps and manual quality overrides remain visible. Review is advisory about reconstruction.

## Reproduce

From the repository root with the foundation toolchains installed, run

```sh
./gradlew :shared:domain:jvmTest :desktopApp:test :androidApp:testDebugUnitTest
tools/validate.sh
# On an isolated emulator
tools/android-jni-test.sh
MYNDHAMR_ANDROID_ABI=x86_64 tools/android-native-test.sh
```

For a stored v1 capture, choose an unused output outside the original. Only stored RGB observations can be reassessed from pixels. No quality is inferred for missing images.

```sh
out=$(mktemp -d "$PWD/build/guided-XXXXXX")
./gradlew :desktopApp:installDist :desktopApp:guidedReplay -Pscan="$scan" \
  -Psubset="$out/subset.scan3d" -Poutput="$out/decisions.csv"
cli=desktopApp/build/install/desktopApp/bin/desktopApp
"$cli" reconstruct "$out/subset.scan3d" "$out/sparse" --python "$PWD/build/v02-venv/bin/python"
python3 tools/check-sparse-acceptance.py "$out/sparse"
```

## Physical gate

Set ANDROID_SERIAL to the authorized physical serial from adb devices -l. Use a fresh output directory. Commands below target debug builds only.

```sh
pkg=io.github.szymonbonkowski.myndhamr
./gradlew :androidApp:assembleDebug :androidApp:assembleDebugAndroidTest :desktopApp:installDist
adb install -r -g androidApp/build/outputs/apk/debug/androidApp-debug.apk
adb install -r -g androidApp/build/outputs/apk/androidTest/debug/androidApp-debug-androidTest.apk
adb shell am instrument -w -e class "$pkg.CaptureDeviceTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb shell am start -W -n "$pkg/.MainActivity" --es capture_command start
capture_command() { adb shell am broadcast -a "$pkg.CAPTURE_COMMAND" -p "$pkg" --es capture_command "$1"; }
adb shell run-as "$pkg" cat files/capture-status.json
adb shell dumpsys meminfo "$pkg"
```

First test steady, pan, tracking recovery, a manual keyframe and cancel. Start a fresh scan. After a partial orbit use `capture_command review`, inspect missing sectors, then `capture_command continue`. Complete both bands and repeat review before `capture_command finish`. Wait for COMPLETED and match the project ID. The desktop replay first validates the journal and assets. GUIDE_V1 events use frame IDs and original AR timestamps, with manualRequest and decision identifying provenance. GUIDE_REVIEW and GUIDE_FINAL retain preflight history.

```sh
out=$(mktemp -d "$PWD/build/physical-XXXXXX")
project=$(adb shell run-as "$pkg" cat files/capture-status.json | python3 -c 'import json,sys; print(json.load(sys.stdin)["project"])')
tools/capture-pull.sh "$ANDROID_SERIAL" "scans/$project" "$out/capture"
tar xf "$out/capture.tar" -C "$out"
scan="$out/scans/$project"
cli=desktopApp/build/install/desktopApp/bin/desktopApp
"$cli" replay "$scan" > "$out/replay.jsonl"
python3 tools/check-guided.py --acceptance < "$out/replay.jsonl"
"$cli" reconstruct "$scan" "$out/sparse" --python "$PWD/build/v02-venv/bin/python"
python3 tools/check-sparse-acceptance.py "$out/sparse"
```

Omit --acceptance for diagnostic probes. Inspect reasons, metric percentiles, spacing, review snapshots and missing sector IDs alongside sparse diagnostics.json. Never substitute a replay-filtered subset for the physical scan denominator.
