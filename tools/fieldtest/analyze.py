#!/usr/bin/env python3
"""Offline analyzer and HTML report generator for SightLine Field Test JSON exports.

Uses only Python 3 standard library modules. Never modifies input files.
"""

from __future__ import annotations

import argparse
import html
import json
import math
import sys
from pathlib import Path
from typing import Any

SCHEMA_VERSION = "1.0"
VALID_MODES = {"CASUAL", "STANDARD", "COMPETITIVE", "MARKERS"}
VALID_PRESETS = {
    "PERF_ONLY",
    "EMPTY_SCENE",
    "SINGLE_EXPECTED",
    "NO_CONFIRMATION",
    "TWO_PLAYER",
}
VALID_STATUSES = {"COMPLETE", "INTERRUPTED"}
VALID_THERMAL = {"NORMAL", "MODERATE", "SEVERE", "CRITICAL", "UNAVAILABLE"}
MAX_INPUT_BYTES = 10 * 1024 * 1024  # 10 MiB safety cap
MAX_STRING_LEN = 2000


class ValidationError(ValueError):
    """Raised when an exported JSON report fails schema or consistency checks."""


def _is_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_num(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def _req_dict(parent: dict[str, Any], key: str, path: str) -> dict[str, Any]:
    if key not in parent or not isinstance(parent[key], dict):
        raise ValidationError(f"{path}.{key}: expected object")
    return parent[key]


def _req_list(parent: dict[str, Any], key: str, path: str) -> list[Any]:
    if key not in parent or not isinstance(parent[key], list):
        raise ValidationError(f"{path}.{key}: expected array")
    return parent[key]


def _req_str(parent: dict[str, Any], key: str, path: str, allowed: set[str] | None = None) -> str:
    val = parent.get(key)
    if not isinstance(val, str):
        raise ValidationError(f"{path}.{key}: expected string")
    if len(val) > MAX_STRING_LEN:
        raise ValidationError(f"{path}.{key}: string too long ({len(val)} > {MAX_STRING_LEN})")
    if allowed is not None and val not in allowed:
        raise ValidationError(f"{path}.{key}: unexpected value {val!r} (expected one of {sorted(allowed)})")
    return val


def _opt_str(parent: dict[str, Any], key: str, path: str) -> str | None:
    if key not in parent:
        raise ValidationError(f"{path}.{key}: missing field")
    val = parent[key]
    if val is None:
        return None
    if not isinstance(val, str):
        raise ValidationError(f"{path}.{key}: expected string or null")
    if len(val) > MAX_STRING_LEN:
        raise ValidationError(f"{path}.{key}: string too long")
    return val


def _req_bool(parent: dict[str, Any], key: str, path: str) -> bool:
    if key not in parent or not isinstance(parent[key], bool):
        raise ValidationError(f"{path}.{key}: expected boolean")
    return parent[key]


def _req_int(parent: dict[str, Any], key: str, path: str, min_val: int = 0) -> int:
    val = parent.get(key)
    if not _is_int(val):
        raise ValidationError(f"{path}.{key}: expected integer")
    if val < min_val:
        raise ValidationError(f"{path}.{key}: expected >= {min_val}, got {val}")
    return val


def _opt_int(parent: dict[str, Any], key: str, path: str, min_val: int = 0) -> int | None:
    if key not in parent:
        raise ValidationError(f"{path}.{key}: missing field")
    val = parent[key]
    if val is None:
        return None
    if not _is_int(val) or val < min_val:
        raise ValidationError(f"{path}.{key}: expected integer >= {min_val} or null")
    return val


def _opt_num(
    parent: dict[str, Any],
    key: str,
    path: str,
    min_val: float = 0.0,
    max_val: float | None = None,
) -> float | None:
    if key not in parent:
        raise ValidationError(f"{path}.{key}: missing field")
    val = parent[key]
    if val is None:
        return None
    if not _is_num(val):
        raise ValidationError(f"{path}.{key}: expected finite number or null")
    fval = float(val)
    if fval < min_val:
        raise ValidationError(f"{path}.{key}: expected >= {min_val}, got {fval}")
    if max_val is not None and fval > max_val:
        raise ValidationError(f"{path}.{key}: expected <= {max_val}, got {fval}")
    return fval


def _validate_duration_stats(obj: dict[str, Any], path: str) -> None:
    count = _req_int(obj, "count", path)
    mean_ms = _opt_num(obj, "meanMs", path)
    median_ms = _opt_num(obj, "medianMs", path)
    p95_ms = _opt_num(obj, "p95Ms", path)
    max_ms = _opt_num(obj, "maxMs", path)
    min_ms = _opt_num(obj, "minMs", path)
    overflow = _req_int(obj, "overflowCount", path)
    _req_bool(obj, "approximate", path)

    if overflow > count:
        raise ValidationError(f"{path}.overflowCount ({overflow}) > count ({count})")
    if count == 0:
        for name, val in (
            ("meanMs", mean_ms),
            ("medianMs", median_ms),
            ("p95Ms", p95_ms),
            ("maxMs", max_ms),
            ("minMs", min_ms),
        ):
            if val is not None:
                raise ValidationError(f"{path}.{name}: expected null when count == 0")
    else:
        vals = [min_ms, median_ms, p95_ms, max_ms]
        if any(v is None for v in vals) or mean_ms is None:
            raise ValidationError(f"{path}: expected non-null stats when count > 0")
        if min_ms > median_ms + 1e-4 or median_ms > p95_ms + 1e-4 or p95_ms > max_ms + 1e-4:
            raise ValidationError(
                f"{path}: invalid percentile ordering min={min_ms} median={median_ms} p95={p95_ms} max={max_ms}"
            )


def _reject_non_finite(token: str) -> Any:
    raise ValidationError(f"Non-finite JSON constant not allowed: {token}")


def load_and_validate(path: Path) -> dict[str, Any]:
    if not path.exists() or not path.is_file():
        raise ValidationError(f"{path}: file not found")
    size = path.stat().st_size
    if size > MAX_INPUT_BYTES:
        raise ValidationError(f"{path}: file exceeds {MAX_INPUT_BYTES} byte safety limit")
    try:
        raw_text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        raise ValidationError(f"{path}: could not read UTF-8 text: {exc}") from exc
    try:
        data = json.loads(raw_text, parse_constant=_reject_non_finite)
    except json.JSONDecodeError as exc:
        raise ValidationError(f"{path}: malformed JSON: {exc}") from exc
    if not isinstance(data, dict):
        raise ValidationError(f"{path}: root JSON value must be an object")
    validate_report(data)
    return data


def validate_report(data: dict[str, Any]) -> None:
    meta = _req_dict(data, "metadata", "root")
    version = _req_str(meta, "schemaVersion", "metadata")
    if version != SCHEMA_VERSION:
        raise ValidationError(f"Unsupported schemaVersion {version!r} (expected {SCHEMA_VERSION!r})")
    _req_int(meta, "runId", "metadata", min_val=1)
    _req_str(meta, "appVersionName", "metadata")
    _req_int(meta, "appVersionCode", "metadata", min_val=0)
    _req_int(meta, "androidApiLevel", "metadata", min_val=1)
    _req_str(meta, "deviceModel", "metadata")
    _req_str(meta, "manufacturer", "metadata")
    _req_bool(meta, "isEmulator", "metadata")
    _req_int(meta, "createdEpochMs", "metadata", min_val=0)
    _req_bool(meta, "thermalApiAvailable", "metadata")
    _req_str(meta, "targetAnalysisSize", "metadata")

    cfg = _req_dict(data, "config", "root")
    _req_str(cfg, "mode", "config", allowed=VALID_MODES)
    _req_str(cfg, "preset", "config", allowed=VALID_PRESETS)
    duration_ms = _req_int(cfg, "durationMs", "config", min_val=1000)
    _req_int(cfg, "warmUpMs", "config", min_val=0)
    bucket_ms = _req_int(cfg, "bucketMs", "config", min_val=1000)
    expected_ids = _req_list(cfg, "expectedIds", "config")
    for eid in expected_ids:
        if not _is_int(eid) or not (0 <= eid <= 7):
            raise ValidationError(f"config.expectedIds: invalid id {eid!r}")
    if len(set(expected_ids)) != len(expected_ids):
        raise ValidationError("config.expectedIds: duplicate expected IDs")
    expected_labels = _req_list(cfg, "expectedLabels", "config")
    if not all(isinstance(lbl, str) and len(lbl) <= 64 for lbl in expected_labels):
        raise ValidationError("config.expectedLabels: expected short strings")
    _req_int(cfg, "enrolledOutfitCount", "config", min_val=0)
    mc = _req_dict(cfg, "manualContext", "config")
    _req_str(mc, "distance", "config.manualContext")
    _req_str(mc, "lighting", "config.manualContext")
    _req_str(mc, "visibleBands", "config.manualContext")

    status = _req_str(data, "status", "root", allowed=VALID_STATUSES)
    interrupt_reason = _opt_str(data, "interruptReason", "root")
    if status == "COMPLETE" and interrupt_reason is not None:
        raise ValidationError("status is COMPLETE but interruptReason is non-null")
    if status == "INTERRUPTED" and interrupt_reason is None:
        raise ValidationError("status is INTERRUPTED but interruptReason is null")

    _req_bool(data, "analyzerAvailable", "root")
    _req_bool(data, "emptyRun", "root")
    active_ms = _req_int(data, "activeDurationMs", "root", min_val=0)
    _req_int(data, "warmUpDurationMs", "root", min_val=0)
    _opt_num(data, "analyzedFps", "root")
    _opt_num(data, "publishedFps", "root")
    if active_ms > duration_ms:
        raise ValidationError(f"activeDurationMs ({active_ms}) exceeds configured durationMs ({duration_ms})")

    counters = _req_dict(data, "counters", "root")
    for ck in (
        "delivered",
        "analyzed",
        "published",
        "skippedNotReady",
        "skippedNonMonotonic",
        "skippedThermal",
        "skippedFallback",
        "skippedInvalidTransform",
        "unclassified",
        "counterResets",
        "droppedTelemetryEvents",
        "warmUpInFlightExcluded",
        "inFlightAtEnd",
    ):
        _req_int(counters, ck, "counters", min_val=0)
    if counters["published"] > counters["analyzed"]:
        raise ValidationError("counters.published cannot exceed counters.analyzed")

    _validate_duration_stats(_req_dict(data, "latencyMs", "root"), "latencyMs")
    _req_int(data, "gapsOver600Ms", "root", min_val=0)
    _opt_int(data, "maxInterResultGapMs", "root", min_val=0)
    _opt_int(data, "timeToFirstConfirmedMs", "root", min_val=0)

    geom = _req_dict(data, "geometry", "root")
    _opt_int(geom, "width", "geometry", min_val=1)
    _opt_int(geom, "height", "geometry", min_val=1)
    _opt_int(geom, "rotationDegrees", "geometry", min_val=0)
    _req_int(geom, "dimensionChanges", "geometry", min_val=0)
    _req_int(geom, "rotationChanges", "geometry", min_val=0)

    copy_stats = _req_dict(data, "copyStats", "root")
    for ck in ("emptyFrames", "regionFrames", "fullFrames", "totalCopiedPixels"):
        _req_int(copy_stats, ck, "copyStats", min_val=0)
    _opt_num(copy_stats, "avgCopiedPixelsPerAnalyzed", "copyStats")
    for rk in ("emptyRatio", "regionRatio", "fullFrameRatio"):
        _opt_num(copy_stats, rk, "copyStats", min_val=0.0, max_val=1.0001)

    stage_stats = data.get("stageStats")
    if stage_stats is not None:
        if not isinstance(stage_stats, dict):
            raise ValidationError("stageStats: expected object or null")
        for sk in ("convertMs", "rotateMs", "inferenceMs", "copyMs", "matchMs", "mapMs"):
            _validate_duration_stats(_req_dict(stage_stats, sk, "stageStats"), f"stageStats.{sk}")

    thermal = _req_dict(data, "thermal", "root")
    t_sum = 0
    for tk in ("normalMs", "moderateMs", "severeMs", "criticalMs", "unavailableMs"):
        t_sum += _req_int(thermal, tk, "thermal", min_val=0)
    _req_int(thermal, "fallbackThrottledMs", "thermal", min_val=0)
    _req_bool(thermal, "measuredAvailable", "thermal")
    _req_int(thermal, "transitions", "thermal", min_val=0)
    if t_sum != active_ms:
        raise ValidationError(
            f"thermal durations sum ({t_sum} ms) does not match activeDurationMs ({active_ms} ms)"
        )

    heap = _req_dict(data, "heap", "root")
    for hk in ("startUsedBytes", "endUsedBytes", "peakUsedBytes", "maxHeapBytes"):
        _opt_int(heap, hk, "heap", min_val=0)
    _req_int(heap, "sampleCount", "heap", min_val=0)

    rec = _req_dict(data, "recognition", "root")
    _req_str(rec, "preset", "recognition", allowed=VALID_PRESETS)
    rec_labels = _req_list(rec, "expectedLabels", "recognition")
    if not all(isinstance(lbl, str) and len(lbl) <= 64 for lbl in rec_labels):
        raise ValidationError("recognition.expectedLabels: expected short strings")
    for rk in (
        "scoredFrames",
        "analyzedEmptySceneFrames",
        "noPoseFrames",
        "completeMatchFrames",
        "framesWithMissedExpected",
        "missedExpectedIdCount",
        "framesWithUnexpected",
        "unexpectedIdCount",
        "falseConfirmationFrames",
        "ambiguousFrames",
        "unconfirmedPoseFrames",
        "unconfirmedDurationMs",
    ):
        _req_int(rec, rk, "recognition", min_val=0)
    for rkey in (
        "completeMatchRate",
        "falseConfirmationRate",
        "ambiguousRate",
        "missedFrameRate",
        "unexpectedFrameRate",
    ):
        _opt_num(rec, rkey, "recognition", min_val=0.0, max_val=1.0001)
    if rec["scoredFrames"] == 0:
        for rkey in (
            "completeMatchRate",
            "falseConfirmationRate",
            "ambiguousRate",
            "missedFrameRate",
            "unexpectedFrameRate",
        ):
            if rec[rkey] is not None:
                raise ValidationError(f"recognition.{rkey}: expected null when scoredFrames == 0")

    buckets = _req_list(data, "buckets", "root")
    prev_end = 0
    for idx, b in enumerate(buckets):
        bpath = f"buckets[{idx}]"
        if not isinstance(b, dict):
            raise ValidationError(f"{bpath}: expected object")
        b_index = _req_int(b, "index", bpath, min_val=0)
        if b_index != idx:
            raise ValidationError(f"{bpath}.index: expected {idx}, got {b_index}")
        start_off = _req_int(b, "startOffsetMs", bpath, min_val=0)
        end_off = _req_int(b, "endOffsetMs", bpath, min_val=0)
        dur = _req_int(b, "durationMs", bpath, min_val=1)
        if start_off != prev_end:
            raise ValidationError(f"{bpath}.startOffsetMs: expected {prev_end}, got {start_off}")
        if end_off - start_off != dur:
            raise ValidationError(f"{bpath}.durationMs: {dur} != {end_off - start_off}")
        if dur > bucket_ms:
            raise ValidationError(f"{bpath}.durationMs: {dur} exceeds bucketMs {bucket_ms}")
        partial = _req_bool(b, "isPartial", bpath)
        if partial != (dur < bucket_ms):
            raise ValidationError(f"{bpath}.isPartial does not match durationMs vs bucketMs")
        for bk in ("delivered", "analyzed", "published", "skipped", "gapsOver600Ms"):
            _req_int(b, bk, bpath, min_val=0)
        _opt_num(b, "analyzedFps", bpath)
        _opt_num(b, "publishedFps", bpath)
        _opt_num(b, "meanLatencyMs", bpath)
        _opt_num(b, "maxLatencyMs", bpath)
        _opt_num(b, "p95LatencyMs", bpath)
        _req_str(b, "dominantThermal", bpath, allowed=VALID_THERMAL)
        _req_bool(b, "fallbackThrottled", bpath)
        _opt_num(b, "fullFrameRatio", bpath, min_val=0.0, max_val=1.0001)
        _opt_int(b, "heapUsedBytes", bpath, min_val=0)
        prev_end = end_off

    if active_ms == 0 and len(buckets) != 0:
        raise ValidationError("buckets must be empty when activeDurationMs == 0")
    if active_ms > 0 and prev_end != active_ms:
        raise ValidationError(f"buckets end at {prev_end} ms, expected activeDurationMs {active_ms} ms")

    caveats = _req_list(data, "caveats", "root")
    if not all(isinstance(c, str) and len(c) <= MAX_STRING_LEN for c in caveats):
        raise ValidationError("caveats: expected list of strings")


def _fmt(val: float | int | None, unit: str = "", decimals: int = 2) -> str:
    if val is None:
        return "N/A"
    suffix = f" {unit}" if unit else ""
    if isinstance(val, int):
        return f"{val}{suffix}"
    return f"{val:.{decimals}f}{suffix}"


def _fmt_pct(rate: float | None, num: int, den: int) -> str:
    if rate is None or den == 0:
        return f"N/A ({num}/{den})"
    return f"{rate * 100.0:.1f}% ({num}/{den})"


def _compute_window_trend(report: dict[str, Any]) -> dict[str, Any] | None:
    full_buckets = [b for b in report["buckets"] if not b["isPartial"] and b["analyzed"] > 0]
    if len(full_buckets) < 4:
        return None
    half = len(full_buckets) // 2
    early = full_buckets[:half]
    late = full_buckets[-half:]
    early_dur = sum(b["durationMs"] for b in early)
    late_dur = sum(b["durationMs"] for b in late)
    early_fps = sum(b["analyzed"] for b in early) * 1000.0 / early_dur if early_dur else None
    late_fps = sum(b["analyzed"] for b in late) * 1000.0 / late_dur if late_dur else None
    e_lat = [b["meanLatencyMs"] for b in early if b["meanLatencyMs"] is not None]
    l_lat = [b["meanLatencyMs"] for b in late if b["meanLatencyMs"] is not None]
    early_lat = sum(e_lat) / len(e_lat) if e_lat else None
    late_lat = sum(l_lat) / len(l_lat) if l_lat else None
    return {
        "bucketPairs": half,
        "earlyFps": early_fps,
        "lateFps": late_fps,
        "fpsDelta": (late_fps - early_fps) if (early_fps is not None and late_fps is not None) else None,
        "earlyMeanLatMs": early_lat,
        "lateMeanLatMs": late_lat,
        "latDeltaMs": (late_lat - early_lat) if (early_lat is not None and late_lat is not None) else None,
        "lateThrottled": any(b["dominantThermal"] in {"MODERATE", "SEVERE", "CRITICAL"} or b["fallbackThrottled"] for b in late),
    }


def compare_reports(base: dict[str, Any], target: dict[str, Any]) -> dict[str, Any]:
    warnings: list[str] = []
    bc, tc = base["config"], target["config"]
    if bc["mode"] != tc["mode"]:
        warnings.append(f"Different mode: {bc['mode']} vs {tc['mode']}.")
    if bc["preset"] != tc["preset"]:
        warnings.append(f"Different expectation preset: {bc['preset']} vs {tc['preset']}.")
    elif bc["expectedIds"] != tc["expectedIds"]:
        warnings.append("Different expected IDs.")
    if bc["durationMs"] != tc["durationMs"]:
        warnings.append(f"Different target duration: {bc['durationMs'] / 1000:.0f}s vs {tc['durationMs'] / 1000:.0f}s.")
    if bc["warmUpMs"] != tc["warmUpMs"]:
        warnings.append(f"Different warm-up: {bc['warmUpMs'] / 1000:.0f}s vs {tc['warmUpMs'] / 1000:.0f}s.")
    if base["status"] != "COMPLETE" or target["status"] != "COMPLETE":
        warnings.append("At least one run was interrupted and is incomplete.")
    if base["emptyRun"] or target["emptyRun"]:
        warnings.append("At least one run had zero analyzed frames.")
    if base["metadata"]["targetAnalysisSize"] != target["metadata"]["targetAnalysisSize"]:
        warnings.append(
            f"Different target analysis size: {base['metadata']['targetAnalysisSize']} vs {target['metadata']['targetAnalysisSize']}."
        )
    if base["geometry"]["width"] != target["geometry"]["width"] or base["geometry"]["height"] != target["geometry"]["height"]:
        warnings.append("Different observed frame dimensions.")
    if base["thermal"]["measuredAvailable"] != target["thermal"]["measuredAvailable"]:
        warnings.append("OS thermal API availability differs between runs.")
    if not base["analyzerAvailable"] or not target["analyzerAvailable"]:
        warnings.append("Analyzer unavailable in at least one run.")

    def _row(label: str, unit: str, bval: float | int | None, tval: float | int | None, is_pp: bool = False) -> dict[str, Any]:
        bv = float(bval) * (100.0 if is_pp else 1.0) if bval is not None else None
        tv = float(tval) * (100.0 if is_pp else 1.0) if tval is not None else None
        delta = (tv - bv) if (bv is not None and tv is not None) else None
        note = ""
        if bv is None or tv is None:
            note = "Unavailable"
        elif bv == 0.0:
            note = "Zero baseline (signed diff only)"
        return {
            "label": label,
            "unit": "pp" if is_pp else unit,
            "baseline": bv,
            "target": tv,
            "delta": delta,
            "note": note,
        }

    b_peak = base["heap"]["peakUsedBytes"]
    t_peak = target["heap"]["peakUsedBytes"]
    rows = [
        _row("Analyzed FPS", "fps", base["analyzedFps"], target["analyzedFps"]),
        _row("Published FPS", "fps", base["publishedFps"], target["publishedFps"]),
        _row("Mean latency", "ms", base["latencyMs"]["meanMs"], target["latencyMs"]["meanMs"]),
        _row("Median latency", "ms", base["latencyMs"]["medianMs"], target["latencyMs"]["medianMs"]),
        _row("p95 latency", "ms", base["latencyMs"]["p95Ms"], target["latencyMs"]["p95Ms"]),
        _row("Max latency", "ms", base["latencyMs"]["maxMs"], target["latencyMs"]["maxMs"]),
        _row("Gaps > 600 ms", "count", base["gapsOver600Ms"], target["gapsOver600Ms"]),
        _row("Time to first ID", "ms", base["timeToFirstConfirmedMs"], target["timeToFirstConfirmedMs"]),
        _row("Full-frame copy rate", "pp", base["copyStats"]["fullFrameRatio"], target["copyStats"]["fullFrameRatio"], is_pp=True),
        _row("Avg copied pixels", "px/frame", base["copyStats"]["avgCopiedPixelsPerAnalyzed"], target["copyStats"]["avgCopiedPixelsPerAnalyzed"]),
        _row("Complete match rate", "pp", base["recognition"]["completeMatchRate"], target["recognition"]["completeMatchRate"], is_pp=True),
        _row("False confirmation rate", "pp", base["recognition"]["falseConfirmationRate"], target["recognition"]["falseConfirmationRate"], is_pp=True),
        _row("Ambiguous frame rate", "pp", base["recognition"]["ambiguousRate"], target["recognition"]["ambiguousRate"], is_pp=True),
        _row(
            "Peak JVM heap",
            "MB",
            (b_peak / (1024.0 * 1024.0)) if b_peak is not None else None,
            (t_peak / (1024.0 * 1024.0)) if t_peak is not None else None,
        ),
    ]
    return {"compatible": len(warnings) == 0, "warnings": warnings, "rows": rows}


def render_text(reports: list[dict[str, Any]]) -> str:
    lines: list[str] = []
    for idx, r in enumerate(reports):
        m, c, lat, cnt = r["metadata"], r["config"], r["latencyMs"], r["counters"]
        th, cp, rec, hp = r["thermal"], r["copyStats"], r["recognition"], r["heap"]
        if idx > 0:
            lines.append("")
            lines.append("=" * 72)
        lines.append(
            f"Run #{m['runId']} | {r['status']}"
            + (f" ({r['interruptReason']})" if r["interruptReason"] else "")
            + f" | {c['mode']} | {c['preset']}"
        )
        lines.append(
            f"Device: {m['manufacturer']} {m['deviceModel']} (API {m['androidApiLevel']}"
            + (", EMULATOR" if m["isEmulator"] else "")
            + f") | App {m['appVersionName']} ({m['appVersionCode']})"
        )
        lines.append(
            f"Duration: {r['activeDurationMs'] / 1000.0:.2f} s active "
            f"(target {c['durationMs'] / 1000.0:.0f} s, warm-up {r['warmUpDurationMs'] / 1000.0:.2f} s)"
        )
        lines.append(
            f"Context: distance={c['manualContext']['distance']}, "
            f"lighting={c['manualContext']['lighting']}, bands={c['manualContext']['visibleBands']}"
        )
        lines.append(
            f"Throughput: analyzed={_fmt(r['analyzedFps'], 'fps')} | published={_fmt(r['publishedFps'], 'fps')}"
        )
        lines.append(
            f"Latency (ms): mean={_fmt(lat['meanMs'])}, median={_fmt(lat['medianMs'])}, "
            f"p95={_fmt(lat['p95Ms'])}, max={_fmt(lat['maxMs'])}, overflow={lat['overflowCount']}"
        )
        lines.append(
            f"Gaps > 600 ms: {r['gapsOver600Ms']} (max {_fmt(r['maxInterResultGapMs'], 'ms')}) | "
            f"Time to first ID: {_fmt(r['timeToFirstConfirmedMs'], 'ms')}"
        )
        lines.append(
            f"Counters: delivered={cnt['delivered']}, analyzed={cnt['analyzed']}, published={cnt['published']}, "
            f"unclassified={cnt['unclassified']}, resets={cnt['counterResets']}, droppedEvents={cnt['droppedTelemetryEvents']}"
        )
        lines.append(
            "Skips: "
            f"notReady={cnt['skippedNotReady']}, nonMonotonic={cnt['skippedNonMonotonic']}, "
            f"thermal={cnt['skippedThermal']}, fallback={cnt['skippedFallback']}, "
            f"invalidTransform={cnt['skippedInvalidTransform']}, "
            f"warmUpInFlight={cnt['warmUpInFlightExcluded']}, inFlightAtEnd={cnt['inFlightAtEnd']}"
        )
        lines.append(
            f"Copies: empty={cp['emptyFrames']}, regions={cp['regionFrames']}, full={cp['fullFrames']}, "
            f"avgPx/frame={_fmt(cp['avgCopiedPixelsPerAnalyzed'], 'px')}"
        )
        if r.get("stageStats") is not None:
            ss = r["stageStats"]
            lines.append(
                "Stages (mean ms): "
                f"convert={_fmt(ss['convertMs']['meanMs'])}, "
                f"rotate={_fmt(ss['rotateMs']['meanMs'])}, "
                f"infer={_fmt(ss['inferenceMs']['meanMs'])}, "
                f"copy={_fmt(ss['copyMs']['meanMs'])}, "
                f"match={_fmt(ss['matchMs']['meanMs'])}, "
                f"map={_fmt(ss['mapMs']['meanMs'])}"
            )
        lines.append(
            f"Thermal (measured={th['measuredAvailable']}): "
            f"N={th['normalMs'] / 1000:.1f}s M={th['moderateMs'] / 1000:.1f}s "
            f"S={th['severeMs'] / 1000:.1f}s C={th['criticalMs'] / 1000:.1f}s "
            f"UNAVAIL={th['unavailableMs'] / 1000:.1f}s | "
            f"fallback={th['fallbackThrottledMs'] / 1000:.1f}s | transitions={th['transitions']}"
        )
        peak_mb = hp["peakUsedBytes"] / (1024.0 * 1024.0) if hp["peakUsedBytes"] is not None else None
        lines.append(
            f"JVM Heap (managed only): peak={_fmt(peak_mb, 'MB')} over {hp['sampleCount']} sample(s)"
        )
        lines.append(
            f"Recognition ({rec['preset']}): expected={rec['expectedLabels'] or '[]'}, "
            f"scored={rec['scoredFrames']}, match={_fmt_pct(rec['completeMatchRate'], rec['completeMatchFrames'], rec['scoredFrames'])}, "
            f"falseConfirm={_fmt_pct(rec['falseConfirmationRate'], rec['falseConfirmationFrames'], rec['scoredFrames'])}, "
            f"ambiguous={_fmt_pct(rec['ambiguousRate'], rec['ambiguousFrames'], rec['scoredFrames'])}, "
            f"emptyScene={rec['analyzedEmptySceneFrames']}, noPose={rec['noPoseFrames']}"
        )
        trend = _compute_window_trend(r)
        if trend is not None:
            fps_delta_str = f"{trend['fpsDelta']:+.2f} fps" if trend["fpsDelta"] is not None else "N/A"
            lines.append(
                f"Trend (early vs late {trend['bucketPairs']} full bucket(s)): "
                f"FPS {_fmt(trend['earlyFps'])} -> {_fmt(trend['lateFps'])} "
                f"({fps_delta_str}), "
                f"meanLat {_fmt(trend['earlyMeanLatMs'], 'ms')} -> {_fmt(trend['lateMeanLatMs'], 'ms')}"
                + (" [thermal/fallback active late]" if trend["lateThrottled"] else "")
            )
        if r["caveats"]:
            lines.append("Caveats:")
            for cv in r["caveats"]:
                lines.append(f"  - {cv}")

    if len(reports) == 2:
        cmp_res = compare_reports(reports[0], reports[1])
        lines.append("")
        lines.append("=" * 72)
        lines.append(f"COMPARISON: Run #{reports[0]['metadata']['runId']} -> Run #{reports[1]['metadata']['runId']}")
        if not cmp_res["compatible"]:
            lines.append("WARNINGS (runs may not be directly comparable):")
            for w in cmp_res["warnings"]:
                lines.append(f"  ! {w}")
        for row in cmp_res["rows"]:
            d_str = f"{row['delta']:+.2f} {row['unit']}" if row["delta"] is not None else "N/A"
            b_str = _fmt(row["baseline"], "" if row["unit"] == "pp" else row["unit"])
            t_str = _fmt(row["target"], "" if row["unit"] == "pp" else row["unit"])
            if row["unit"] == "pp":
                b_str = f"{b_str}%" if row["baseline"] is not None else "N/A"
                t_str = f"{t_str}%" if row["target"] is not None else "N/A"
            extra = f"  [{row['note']}]" if row["note"] else ""
            lines.append(f"  {row['label']:<24} {b_str:>14} -> {t_str:>14} | diff: {d_str:>14}{extra}")
    return "\n".join(lines) + "\n"


def _svg_timeline(report: dict[str, Any]) -> str:
    buckets = report["buckets"]
    if not buckets:
        return "<p><em>No active time buckets recorded.</em></p>"
    w, h = 760, 210
    pad_l, pad_r, pad_t, pad_b = 48, 16, 18, 34
    plot_w = w - pad_l - pad_r
    plot_h = h - pad_t - pad_b
    max_t = max(1, report["activeDurationMs"])
    fps_vals = [b["analyzedFps"] for b in buckets if b["analyzedFps"] is not None]
    max_fps = max(fps_vals, default=1.0)
    max_fps = max(1.0, max_fps * 1.15)
    lat_vals = [b["meanLatencyMs"] for b in buckets if b["meanLatencyMs"] is not None]
    max_lat = max(lat_vals, default=1.0)
    max_lat = max(1.0, max_lat * 1.15)

    thermal_colors = {
        "NORMAL": "#1d3b2b",
        "MODERATE": "#5a4617",
        "SEVERE": "#6b2b1d",
        "CRITICAL": "#7a1616",
        "UNAVAILABLE": "#253134",
    }

    parts = [
        f'<svg viewBox="0 0 {w} {h}" role="img" aria-label="FPS, latency, and thermal timeline">',
        f'<rect x="0" y="0" width="{w}" height="{h}" fill="#101618" rx="8"/>',
    ]
    # Thermal background bands
    for b in buckets:
        x0 = pad_l + (b["startOffsetMs"] / max_t) * plot_w
        x1 = pad_l + (b["endOffsetMs"] / max_t) * plot_w
        color = thermal_colors.get(b["dominantThermal"], "#253134")
        parts.append(
            f'<rect x="{x0:.1f}" y="{pad_t}" width="{max(1.0, x1 - x0):.1f}" height="{plot_h}" fill="{color}" opacity="0.72"/>'
        )
    # Grid lines
    for i in range(5):
        y = pad_t + (plot_h * i) / 4.0
        parts.append(f'<line x1="{pad_l}" y1="{y:.1f}" x2="{w - pad_r}" y2="{y:.1f}" stroke="#39494e" stroke-width="1"/>')
        lbl = max_fps * (1.0 - i / 4.0)
        parts.append(f'<text x="{pad_l - 6}" y="{y + 4:.1f}" fill="#c2d2d5" font-size="10" text-anchor="end">{lbl:.0f}</text>')

    # FPS polyline
    fps_pts = []
    for b in buckets:
        if b["analyzedFps"] is None:
            continue
        cx = pad_l + ((b["startOffsetMs"] + b["endOffsetMs"]) / 2.0 / max_t) * plot_w
        cy = pad_t + (1.0 - b["analyzedFps"] / max_fps) * plot_h
        fps_pts.append(f"{cx:.1f},{cy:.1f}")
    if fps_pts:
        parts.append(f'<polyline fill="none" stroke="#caff54" stroke-width="2.2" points="{" ".join(fps_pts)}"/>')

    # Mean latency polyline (normalized to max_lat)
    lat_pts = []
    for b in buckets:
        if b["meanLatencyMs"] is None:
            continue
        cx = pad_l + ((b["startOffsetMs"] + b["endOffsetMs"]) / 2.0 / max_t) * plot_w
        cy = pad_t + (1.0 - b["meanLatencyMs"] / max_lat) * plot_h
        lat_pts.append(f"{cx:.1f},{cy:.1f}")
    if lat_pts:
        parts.append(f'<polyline fill="none" stroke="#60d5ff" stroke-width="2.0" stroke-dasharray="5,3" points="{" ".join(lat_pts)}"/>')

    parts.append(f'<text x="{pad_l}" y="{h - 10}" fill="#c2d2d5" font-size="10">0 s</text>')
    parts.append(f'<text x="{w - pad_r}" y="{h - 10}" fill="#c2d2d5" font-size="10" text-anchor="end">{max_t / 1000.0:.1f} s</text>')
    parts.append(
        f'<text x="{pad_l + 6}" y="{pad_t + 12}" fill="#caff54" font-size="10">FPS (solid, max {max_fps:.1f})</text>'
    )
    parts.append(
        f'<text x="{pad_l + 170}" y="{pad_t + 12}" fill="#60d5ff" font-size="10">Mean latency (dashed, max {max_lat:.1f} ms)</text>'
    )
    parts.append("</svg>")
    return "\n".join(parts)


def render_html(reports: list[dict[str, Any]]) -> str:
    esc = html.escape
    sections: list[str] = []
    for r in reports:
        m, c, lat, cnt = r["metadata"], r["config"], r["latencyMs"], r["counters"]
        th, cp, rec, hp = r["thermal"], r["copyStats"], r["recognition"], r["heap"]
        peak_mb = hp["peakUsedBytes"] / (1024.0 * 1024.0) if hp["peakUsedBytes"] is not None else None
        bucket_rows = []
        for b in r["buckets"]:
            bucket_rows.append(
                "<tr>"
                f"<td>{b['index']}</td>"
                f"<td>{b['startOffsetMs'] / 1000.0:.1f}–{b['endOffsetMs'] / 1000.0:.1f}s{'*' if b['isPartial'] else ''}</td>"
                f"<td>{b['analyzed']} / {b['published']}</td>"
                f"<td>{esc(_fmt(b['analyzedFps'], 'fps', 1))}</td>"
                f"<td>{esc(_fmt(b['meanLatencyMs'], 'ms', 1))}</td>"
                f"<td>{esc(_fmt(b['p95LatencyMs'], 'ms', 1))}</td>"
                f"<td>{esc(b['dominantThermal'])}{' (fb)' if b['fallbackThrottled'] else ''}</td>"
                f"<td>{b['gapsOver600Ms']}</td>"
                "</tr>"
            )
        caveat_items = "".join(f"<li>{esc(cv)}</li>" for cv in r["caveats"])
        sections.append(
            f"""<section class="card">
<h2>Run #{m['runId']} — {esc(r['status'])}{(' (' + esc(r['interruptReason']) + ')') if r['interruptReason'] else ''}</h2>
<p class="meta">{esc(c['mode'])} &middot; {esc(c['preset'])} &middot; {esc(m['manufacturer'])} {esc(m['deviceModel'])} (API {m['androidApiLevel']}{', Emulator' if m['isEmulator'] else ''}) &middot; App {esc(m['appVersionName'])}</p>
<div class="grid">
  <div><strong>Active</strong><span>{r['activeDurationMs'] / 1000.0:.2f} s</span></div>
  <div><strong>Analyzed FPS</strong><span>{esc(_fmt(r['analyzedFps'], 'fps'))}</span></div>
  <div><strong>Published FPS</strong><span>{esc(_fmt(r['publishedFps'], 'fps'))}</span></div>
  <div><strong>Latency mean / p95</strong><span>{esc(_fmt(lat['meanMs'], 'ms', 1))} / {esc(_fmt(lat['p95Ms'], 'ms', 1))}</span></div>
  <div><strong>Gaps &gt; 600 ms</strong><span>{r['gapsOver600Ms']}</span></div>
  <div><strong>Peak JVM heap</strong><span>{esc(_fmt(peak_mb, 'MB'))}</span></div>
</div>
{_svg_timeline(r)}
<p class="legend">Thermal background: dark green = NORMAL, amber = MODERATE, rust = SEVERE, red = CRITICAL, slate = UNAVAILABLE. * indicates partial final bucket.</p>
<div class="scroll">
<table>
<thead><tr><th>#</th><th>Interval</th><th>Ana / Pub</th><th>Analyzed FPS</th><th>Mean lat</th><th>p95 lat</th><th>Thermal</th><th>Gaps&gt;600ms</th></tr></thead>
<tbody>{''.join(bucket_rows) or '<tr><td colspan="8">No active buckets</td></tr>'}</tbody>
</table>
</div>
<h3>Counters &amp; Recognition</h3>
<p>Delivered {cnt['delivered']}, analyzed {cnt['analyzed']}, published {cnt['published']}, skipped (notReady={cnt['skippedNotReady']}, nonMono={cnt['skippedNonMonotonic']}, thermal={cnt['skippedThermal']}, fallback={cnt['skippedFallback']}, transform={cnt['skippedInvalidTransform']}), unclassified={cnt['unclassified']}.</p>
<p>Copies: empty={cp['emptyFrames']}, regions={cp['regionFrames']}, full={cp['fullFrames']}, avg px/frame={esc(_fmt(cp['avgCopiedPixelsPerAnalyzed'], 'px', 0))}.</p>
<p>Recognition ({esc(rec['preset'])}): expected={esc(', '.join(rec['expectedLabels']) if rec['expectedLabels'] else 'none')}, match={esc(_fmt_pct(rec['completeMatchRate'], rec['completeMatchFrames'], rec['scoredFrames']))}, falseConfirm={esc(_fmt_pct(rec['falseConfirmationRate'], rec['falseConfirmationFrames'], rec['scoredFrames']))}, ambiguous={esc(_fmt_pct(rec['ambiguousRate'], rec['ambiguousFrames'], rec['scoredFrames']))}.</p>
<ul class="caveats">{caveat_items}</ul>
</section>"""
        )

    cmp_html = ""
    if len(reports) == 2:
        cmp_res = compare_reports(reports[0], reports[1])
        warn_html = ""
        if not cmp_res["compatible"]:
            warn_items = "".join(f"<li>{esc(w)}</li>" for w in cmp_res["warnings"])
            warn_html = f'<div class="warn"><strong>Incomparable run warnings:</strong><ul>{warn_items}</ul></div>'
        crows = []
        for row in cmp_res["rows"]:
            d_str = f"{row['delta']:+.2f} {row['unit']}" if row["delta"] is not None else "N/A"
            crows.append(
                "<tr>"
                f"<td>{esc(row['label'])}</td>"
                f"<td>{esc(_fmt(row['baseline'], row['unit']))}</td>"
                f"<td>{esc(_fmt(row['target'], row['unit']))}</td>"
                f"<td>{esc(d_str)}</td>"
                f"<td>{esc(row['note'])}</td>"
                "</tr>"
            )
        cmp_html = (
            f'<section class="card"><h2>Comparison: Run #{reports[0]["metadata"]["runId"]} vs Run #{reports[1]["metadata"]["runId"]}</h2>'
            f'{warn_html}<div class="scroll"><table><thead><tr><th>Metric</th><th>Baseline</th><th>Target</th><th>Signed Diff</th><th>Note</th></tr></thead>'
            f'<tbody>{"".join(crows)}</tbody></table></div></section>'
        )

    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:;">
<title>SightLine Field Test Report</title>
<style>
  :root {{ color-scheme: dark; }}
  body {{ margin: 0; padding: 16px; background: #0c1113; color: #eef3f4; font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 13px; line-height: 1.45; }}
  h1 {{ color: #caff54; font-size: 20px; margin: 0 0 12px; }}
  h2 {{ color: #caff54; font-size: 16px; margin: 0 0 6px; }}
  h3 {{ color: #caff54; font-size: 13px; margin: 14px 0 4px; }}
  .card {{ background: #141c1f; border: 1px solid #2b393d; border-radius: 10px; padding: 14px; margin-bottom: 14px; }}
  .meta, .legend {{ color: #b5c6ca; font-size: 11px; }}
  .grid {{ display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 8px; margin: 10px 0 12px; }}
  .grid div {{ background: #1d272b; border-radius: 6px; padding: 8px; display: flex; flex-direction: column; gap: 2px; }}
  .grid strong {{ font-size: 10px; color: #b5c6ca; text-transform: uppercase; }}
  .grid span {{ font-size: 14px; color: #fff; font-weight: bold; }}
  .scroll {{ overflow-x: auto; }}
  table {{ width: 100%; border-collapse: collapse; margin-top: 8px; font-size: 11px; }}
  th, td {{ border-bottom: 1px solid #2b393d; padding: 6px 8px; text-align: left; white-space: nowrap; }}
  th {{ color: #caff54; }}
  svg {{ width: 100%; height: auto; display: block; margin-top: 8px; }}
  .warn {{ background: #3b2a14; border: 1px solid #ffb74d; border-radius: 6px; padding: 8px 10px; margin: 8px 0; }}
  .caveats {{ color: #b5c6ca; font-size: 11px; padding-left: 18px; }}
  @media print {{
    :root {{ color-scheme: light; }}
    body {{ background: #fff; color: #000; }}
    .card {{ background: #fff; border-color: #999; break-inside: avoid; }}
    h1, h2, h3, th {{ color: #111; }}
    .grid div {{ background: #f2f2f2; }}
    .grid span {{ color: #000; }}
  }}
</style>
</head>
<body>
<h1>SightLine Field Test Report</h1>
{''.join(sections)}
{cmp_html}
</body>
</html>
"""


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Validate, summarize, compare, and visualize SightLine Field Test JSON exports."
    )
    parser.add_argument("inputs", nargs="+", help="One or two exported JSON report paths.")
    parser.add_argument("--html", dest="html_out", help="Optional output path for self-contained HTML report.")
    args = parser.parse_args(argv)

    if len(args.inputs) > 2:
        print("Error: supply one or two input JSON files.", file=sys.stderr)
        return 2

    input_paths = [Path(p) for p in args.inputs]
    reports: list[dict[str, Any]] = []
    for p in input_paths:
        try:
            reports.append(load_and_validate(p))
        except ValidationError as exc:
            print(f"Validation error: {exc}", file=sys.stderr)
            return 1

    print(render_text(reports), end="")

    if args.html_out:
        out_path = Path(args.html_out)
        resolved_out = out_path.resolve()
        for inp in input_paths:
            if resolved_out == inp.resolve():
                print(f"Error: refusing to overwrite input file {inp}", file=sys.stderr)
                return 2
        try:
            out_path.parent.mkdir(parents=True, exist_ok=True)
            out_path.write_text(render_html(reports), encoding="utf-8")
        except OSError as exc:
            print(f"Error writing HTML report: {exc}", file=sys.stderr)
            return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
