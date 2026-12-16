#!/usr/bin/env python3
"""Read validated desktop replay JSONL. Audit candidate decisions against actual assets."""
import argparse
import collections
import json
import statistics
import sys


def distribution(values):
    data = sorted(values)
    if not data:
        return None
    return dict(count=len(data), minimum=data[0], median=statistics.median(data),
                p95=data[(95 * len(data) - 1) // 100], maximum=data[-1])


def audit(lines, acceptance):
    frames, keyframes, reviews, candidates = {}, set(), [], []
    tracking = collections.Counter()
    final = None
    for line in lines:
        record = json.loads(line)
        value = record["value"]
        if record["record"] == "frame":
            fid = int(value["frameId"])
            frames[fid] = int(value["arTimestamp"]["valueNs"])
            tracking[value["trackingState"]] += 1
            if value["keyframe"]:
                assert value["trackingState"] == "TRACKING" and value["poseColumnMajor"]
                assert value["rgb"]["encoding"] == "i420" and value["imageTimestamp"]
                assert value["camera"]["timestamp"]["valueNs"] == value["cameraTimestamp"]["valueNs"]
                assert value["intrinsics"]["fx"] > 0 and value["depth"]
                for depth in value["depth"]:
                    if depth["availability"] == "AVAILABLE":
                        assert depth["depthAsset"] and depth["timestamp"]
                        if depth["confidenceAvailability"] == "AVAILABLE":
                            assert depth["confidenceAsset"] and depth["confidenceTimestamp"]
                keyframes.add(fid)
        elif record["record"] == "event":
            if value["type"] == "GUIDE_V1":
                candidates.append(json.loads(value["detail"]))
            elif value["type"] == "GUIDE_REVIEW":
                reviews.append(json.loads(value["detail"]))
            elif value["type"] == "GUIDE_FINAL":
                final = json.loads(value["detail"])
    assert candidates and final, "Missing Guided Capture diagnostics"
    assert all(frames[c["frame"]] == c["arNs"] for c in candidates)
    assert all(a["arNs"] < b["arNs"] for a,b in zip(candidates, candidates[1:]))
    accepted = [c for c in candidates if c["decision"] == "ACCEPT"]
    assert {c["frame"] for c in accepted} == keyframes, "Provenance mismatch"
    auto = [c for c in accepted if not c["manualRequest"]]
    assert all(c["reason"] in ("FIRST", "NOVEL") and c["calibrated"] for c in auto)
    assert len(auto) == final["automatic"] and len(accepted)-len(auto) == final["manual"]
    if acceptance:
        assert auto and not final["manual"]
        assert len(reviews) >= 2 and reviews[0]["preflight"] != "READY"
        assert reviews[0]["coverage"] < final["coverage"] and final["preflight"] == "READY"
        assert reviews[-1]["coverage"] == final["coverage"]
    return dict(durationSeconds=(max(frames.values())-min(frames.values()))/1e9,
                tracking=tracking, candidates=len(candidates), decisions=collections.Counter(c["decision"] for c in candidates),
                reasons=collections.Counter(c["reason"] for c in candidates), reviews=reviews, final=final,
                guideChanges=sum(a["message"] != b["message"] for a,b in zip(candidates,candidates[1:])),
                spacingSeconds=distribution((b["arNs"]-a["arNs"])/1e9 for a,b in zip(auto,auto[1:])),
                spacingMeters=distribution(c["baselineM"] for c in auto[1:]),
                spacingDegrees=distribution(c["angleDeg"] for c in auto[1:]),
                metrics={k:distribution(c[k] for c in candidates if k in c) for k in
                         ("sharpness","mean","dark","bright","contrast","selectorNs","qualityNs","coverageNs")})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--acceptance", action="store_true")
    print(json.dumps(audit(sys.stdin, parser.parse_args().acceptance), indent=2))
