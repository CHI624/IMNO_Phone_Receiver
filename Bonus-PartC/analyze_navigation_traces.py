#!/usr/bin/env python3
"""
CS536 Bonus Project — Part C Field Trial Trace Analyzer & Figure Generator
==========================================================================
Processes per-run raw traces captured by `PartCTraceLogger` inside:
    Bonus-PartC/raw_traces/part_c_traces/<run_id>/
        - session_meta.json
        - stream_frames.csv
        - ai_nav_steps.csv
(plus optional legacy `eval_logs/vpr_eval_trace_*.csv` files).

Outputs:
  1. Part C rubric completeness audit (>=10 runs per scenario, >=30s per run, >60 min total)
  2. Summary tables comparing Wireless Networks (PAL3.0 vs 5G vs Hotspot) & Scenarios (Lab/Office/Campus/Home)
     for Part A streaming/networking KPIs and Part B AI UX KPIs.
  3. Exported machine-readable tables (`part_c_summary.csv`, `part_c_summary.json`)
  4. Publication figures (`figures/*.png` via matplotlib when available, or zero-dep `figures/*.svg` fallback).
"""

import argparse
import csv
import datetime as dt
import glob
import json
import math
import os
import random
import statistics
from collections import defaultdict
from pathlib import Path

REQUIRED_SCENARIOS = ["Lab", "Office", "Campus", "Home"]
MIN_RUN_DURATION_SEC = 30.0
MIN_RUNS_PER_SCENARIO = 10
MIN_TOTAL_DURATION_MIN = 60.0


def safe_float(val, default=0.0):
    try:
        if val is None or val == "":
            return default
        f = float(val)
        return default if (math.isnan(f) or math.isinf(f)) else f
    except (ValueError, TypeError):
        return default


def safe_int(val, default=0):
    try:
        return int(float(val))
    except (ValueError, TypeError):
        return default


def percentile(values, pct):
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int((pct / 100.0) * (len(s) - 1))))
    return s[idx]


def mean(values):
    return sum(values) / len(values) if values else 0.0


def parse_part_c_run(run_dir: Path):
    meta_path = run_dir / "session_meta.json"
    frames_path = run_dir / "stream_frames.csv"
    ai_path = run_dir / "ai_nav_steps.csv"
    if not meta_path.exists():
        return None

    with meta_path.open("r", encoding="utf-8") as f:
        meta = json.load(f)

    frame_rtts = []
    frame_jitters = []
    frame_decodes = []
    inter_frames = []
    dl_throughputs_1s = []
    frame_rows = 0
    seq_gaps = 0
    dropped_packets = 0
    stalls = 0
    decode_fails = 0
    ws_disconnects = 0
    ws_errors = 0

    max_elapsed_ms = 0.0
    max_cum_rx = 0
    max_cum_tx = 0

    if frames_path.exists():
        bucket_rx = defaultdict(int)
        prev_rx = 0
        with frames_path.open("r", encoding="utf-8") as f:
            reader = csv.DictReader(f)
            for row in reader:
                ev = row.get("event_type", "FRAME")
                el_ms = safe_float(row.get("elapsed_ms", 0))
                if el_ms > max_elapsed_ms:
                    max_elapsed_ms = el_ms
                sec_bucket = safe_int(el_ms // 1000.0)
                cum_rx = safe_int(row.get("cumulative_rx_bytes", prev_rx))
                cum_tx = safe_int(row.get("cumulative_tx_bytes", max_cum_tx))
                if cum_rx > max_cum_rx:
                    max_cum_rx = cum_rx
                if cum_tx > max_cum_tx:
                    max_cum_tx = cum_tx
                delta_bytes = max(0, cum_rx - prev_rx)
                prev_rx = cum_rx
                bucket_rx[sec_bucket] += delta_bytes

                rtt = safe_float(row.get("latest_rtt_ms", -1), -1.0)
                if rtt >= 0.0 and ev == "RTT_PONG":
                    frame_rtts.append(rtt)

                if ev in ("FRAME", "FRAME_STALL"):
                    frame_rows += 1
                    iat = safe_float(row.get("inter_frame_ms", 0))
                    if iat > 0:
                        inter_frames.append(iat)
                    jit = safe_float(row.get("rfc3550_jitter_ms", 0))
                    if jit >= 0:
                        frame_jitters.append(jit)
                    dec = safe_float(row.get("decode_latency_ms", -1), -1.0)
                    if dec >= 0:
                        frame_decodes.append(dec)
                    gap = safe_int(row.get("seq_gap", 0))
                    if gap > 0:
                        seq_gaps += 1
                        dropped_packets += gap
                    if safe_int(row.get("is_stall", 0)) == 1:
                        stalls += 1
                elif ev == "DECODE_FAIL":
                    decode_fails += 1
                elif ev == "WS_DISCONNECTED":
                    ws_disconnects += 1
                elif ev in ("WS_ERROR", "RTSP_ERROR"):
                    ws_errors += 1
                elif ev == "RTSP_BUFFERING_START":
                    stalls += 1

        for sec in sorted(bucket_rx.keys()):
            dl_throughputs_1s.append((bucket_rx[sec] * 8.0) / 1000.0)

    ai_raw_sims = []
    ai_smooth_sims = []
    ai_latencies = []
    e2e_latencies = []
    ai_confident = 0
    ai_steps = 0
    ai_dir_changes = 0
    ai_flip_flops = 0

    if ai_path.exists():
        with ai_path.open("r", encoding="utf-8") as f:
            reader = csv.DictReader(f)
            for row in reader:
                ai_steps += 1
                ai_raw_sims.append(safe_float(row.get("raw_similarity", 0)))
                ai_smooth_sims.append(safe_float(row.get("smoothed_similarity", 0)))
                ai_latencies.append(safe_float(row.get("ai_inference_ms", 0)))
                e2e_latencies.append(safe_float(row.get("e2e_pipeline_ms", 0)))
                if safe_int(row.get("is_confident", 0)) == 1:
                    ai_confident += 1
                ai_dir_changes += safe_int(row.get("direction_changed", 0))
                ai_flip_flops += safe_int(row.get("is_flip_flop", 0))

    duration_sec = safe_float(meta.get("duration_sec", 0.0))
    if duration_sec <= 0.0 and max_elapsed_ms > 0.0:
        duration_sec = max_elapsed_ms / 1000.0
    rx_bytes = max(safe_int(meta.get("rx_bytes", 0)), max_cum_rx)
    tx_bytes = max(safe_int(meta.get("tx_bytes", 0)), max_cum_tx)
    total_frames = max(safe_int(meta.get("total_frames", 0)), frame_rows)
    mean_dl_kbps = safe_float(meta.get("mean_dl_kbps", 0.0))
    if mean_dl_kbps <= 0 and duration_sec > 0 and rx_bytes > 0:
        mean_dl_kbps = (rx_bytes * 8.0) / (duration_sec * 1000.0)
    mean_ul_kbps = safe_float(meta.get("mean_ul_kbps", 0.0))
    if mean_ul_kbps <= 0 and duration_sec > 0 and tx_bytes > 0:
        mean_ul_kbps = (tx_bytes * 8.0) / (duration_sec * 1000.0)

    total_expected = total_frames + max(dropped_packets, safe_int(meta.get("dropped_packets", 0)))
    packet_loss_pct = (
        (max(dropped_packets, safe_int(meta.get("dropped_packets", 0))) * 100.0 / total_expected)
        if total_expected > 0
        else 0.0
    )

    eff_ai_steps = max(ai_steps, safe_int(meta.get("total_ai_steps", 0)))
    eff_conf_steps = max(ai_confident, safe_int(meta.get("confident_steps", 0)))
    eff_flip_flops = max(ai_flip_flops, safe_int(meta.get("flip_flop_count", 0)))
    eff_dir_changes = max(ai_dir_changes, safe_int(meta.get("direction_changes", 0)))
    eff_stalls = max(stalls, safe_int(meta.get("stall_count", 0)))

    return {
        "run_id": meta.get("run_id", run_dir.name),
        "scenario": meta.get("scenario_label") or meta.get("scenario", "Unknown"),
        "network": meta.get("network_label") or meta.get("network_type", "Unknown"),
        "video_source": meta.get("video_source", "UNKNOWN"),
        "app_mode": meta.get("app_mode", "UNKNOWN"),
        "duration_sec": duration_sec,
        "meets_30s": duration_sec >= MIN_RUN_DURATION_SEC,
        "total_frames": total_frames,
        "mean_fps": (total_frames / duration_sec) if duration_sec > 0 else 0.0,
        "rx_bytes": rx_bytes,
        "tx_bytes": tx_bytes,
        "mean_dl_kbps": mean_dl_kbps,
        "mean_ul_kbps": mean_ul_kbps,
        "dl_1s_samples": dl_throughputs_1s,
        "rtt_samples": frame_rtts,
        "mean_rtt_ms": mean(frame_rtts) if frame_rtts else safe_float(meta.get("mean_rtt_ms", 0.0)),
        "p95_rtt_ms": percentile(frame_rtts, 95) if frame_rtts else safe_float(meta.get("p95_rtt_ms", 0.0)),
        "mean_decode_ms": mean(frame_decodes) if frame_decodes else safe_float(meta.get("mean_decode_ms", 0.0)),
        "jitter_samples": frame_jitters,
        "mean_jitter_ms": mean(frame_jitters) if frame_jitters else safe_float(meta.get("mean_jitter_ms", 0.0)),
        "p95_jitter_ms": percentile(frame_jitters, 95) if frame_jitters else safe_float(meta.get("p95_jitter_ms", 0.0)),
        "stall_count": eff_stalls,
        "stalls_per_min": (eff_stalls * 60.0 / duration_sec) if duration_sec > 0 else 0.0,
        "seq_gaps": max(seq_gaps, safe_int(meta.get("seq_gap_count", 0))),
        "packet_loss_pct": packet_loss_pct,
        "failures_count": (
            max(decode_fails, safe_int(meta.get("decode_failure_count", 0)))
            + max(ws_disconnects, safe_int(meta.get("ws_disconnect_count", 0)))
            + max(ws_errors, safe_int(meta.get("ws_error_count", 0)))
        ),
        "ai_steps": eff_ai_steps,
        "confidence_rate_pct": (eff_conf_steps * 100.0 / eff_ai_steps) if eff_ai_steps > 0 else 0.0,
        "mean_smoothed_sim": mean(ai_smooth_sims) if ai_smooth_sims else safe_float(meta.get("mean_smoothed_similarity", 0.0)),
        "mean_ai_latency_ms": mean(ai_latencies) if ai_latencies else safe_float(meta.get("mean_ai_latency_ms", 0.0)),
        "mean_e2e_latency_ms": mean(e2e_latencies) if e2e_latencies else safe_float(meta.get("mean_e2e_latency_ms", 0.0)),
        "p95_e2e_latency_ms": percentile(e2e_latencies, 95) if e2e_latencies else safe_float(meta.get("p95_e2e_latency_ms", 0.0)),
        "flip_flop_count": eff_flip_flops,
        "flip_flop_rate_pct": (eff_flip_flops * 100.0 / eff_ai_steps) if eff_ai_steps > 0 else 0.0,
        "dir_changes_per_min": (eff_dir_changes * 60.0 / duration_sec) if duration_sec > 0 else 0.0,
    }


def collect_runs(traces_dir: Path, include_demo: bool = False, include_all: bool = False):
    candidate_roots = [traces_dir / "part_c_traces", traces_dir]
    seen_dirs = set()
    runs = []
    skipped_artifacts = 0
    for root in candidate_roots:
        if not root.exists():
            continue
        for child in sorted(root.iterdir()):
            if not child.is_dir() or child.resolve() in seen_dirs:
                continue
            if not (child / "session_meta.json").exists():
                continue
            seen_dirs.add(child.resolve())
            parsed = parse_part_c_run(child)
            if parsed is None:
                continue
            if not include_demo and parsed["video_source"] == "DEMO_FEED":
                continue
            if not include_all and (parsed["duration_sec"] < MIN_RUN_DURATION_SEC or parsed["total_frames"] < 30):
                skipped_artifacts += 1
                continue
            runs.append(parsed)
    return runs, skipped_artifacts


def generate_sample_corpus(sample_dir: Path):
    """Generates a compact multi-scenario/multi-network sample corpus for pipeline verification."""
    rng = random.Random(42)
    sample_root = sample_dir / "part_c_traces"
    sample_root.mkdir(parents=True, exist_ok=True)
    specs = [
        ("Lab", "PAL3.0", 2400.0, 14.0, 7.5, 0.2, 86.0, 13.0, 29.0, 2.5),
        ("Lab", "5G", 1950.0, 34.0, 12.8, 0.7, 83.0, 13.5, 48.0, 3.8),
        ("Office", "PAL3.0", 2150.0, 17.5, 9.2, 0.4, 81.5, 14.0, 34.0, 4.1),
        ("Office", "5G", 1800.0, 38.0, 14.5, 1.0, 79.0, 14.2, 54.0, 5.2),
        ("Campus", "PAL3.0", 1650.0, 26.0, 16.0, 1.4, 75.5, 14.8, 45.0, 6.0),
        ("Campus", "5G", 1720.0, 41.0, 17.2, 1.2, 74.0, 15.0, 60.0, 6.4),
        ("Home", "PAL3.0", 2600.0, 12.0, 6.0, 0.1, 88.0, 12.6, 26.0, 2.0),
        ("Home", "5G", 2050.0, 31.0, 11.5, 0.5, 85.0, 13.1, 44.0, 3.3),
    ]
    t0 = 1794500000000
    for idx, (sc, net, base_kbps, base_rtt, base_jit, loss_pct, conf_pct, ai_ms, e2e_ms, flip_pct) in enumerate(specs):
        for r in range(2):  # 2 synthetic sample runs per pair (16 total runs for visualization testing)
            run_id = f"20261112_sample_{idx}_{r}_{sc}_{net.replace('.', '')}"
            rdir = sample_root / run_id
            rdir.mkdir(parents=True, exist_ok=True)
            dur_s = 95.0 + rng.uniform(0, 60)
            n_frames = int(dur_s * 15)
            rx_total = 0
            tx_total = 0
            seq = 1
            with (rdir / "stream_frames.csv").open("w", newline="", encoding="utf-8") as ff:
                fw = csv.writer(ff)
                fw.writerow([
                    "wall_time_ms", "elapsed_ms", "source", "mode", "seq", "sender_ts_raw",
                    "payload_bytes", "decode_latency_ms", "inter_frame_ms", "rfc3550_jitter_ms",
                    "is_stall", "stall_duration_ms", "seq_gap", "latest_rtt_ms", "clock_delta_ms",
                    "cumulative_rx_bytes", "cumulative_tx_bytes", "event_type", "event_detail"
                ])
                for k in range(n_frames):
                    el = int((k / 15.0) * 1000)
                    p_bytes = max(4000, int((base_kbps * 1000.0 / 8.0 / 15.0) * rng.uniform(0.85, 1.15)))
                    rx_total += p_bytes
                    gap = 1 if rng.random() * 100.0 < loss_pct else 0
                    seq += 1 + gap
                    jit = max(0.5, rng.gauss(base_jit, base_jit * 0.25))
                    stall = 1 if (jit > base_jit * 1.95 and rng.random() < 0.08) else 0
                    iat = 410.0 if stall else rng.gauss(66.6, 8.0)
                    rtt = max(4.0, rng.gauss(base_rtt, base_rtt * 0.2))
                    fw.writerow([
                        t0 + el, el, "GLASSES_WEBSOCKET", "NAVIGATE_ROUTE", seq, t0 + el - 10,
                        p_bytes, round(rng.uniform(2.5, 5.5), 2), round(max(10.0, iat), 2),
                        round(jit, 3), stall, 360.0 if stall else 0.0, gap, round(rtt, 2), 10.0,
                        rx_total, tx_total, "FRAME_STALL" if stall else "FRAME", ""
                    ])
                    if k % 15 == 0:
                        tx_total += 160
                        fw.writerow([
                            t0 + el, el, "GLASSES_WEBSOCKET", "NAVIGATE_ROUTE", -1, 0,
                            0, -1, 0, round(jit, 3), 0, 0, 0, round(rtt, 2), "",
                            rx_total, tx_total, "RTT_PONG", round(rtt, 2)
                        ])

            n_ai = int(dur_s / 0.35)
            prev_dir = "FORWARD"
            dirs = ["FORWARD", "FORWARD", "LEFT", "RIGHT"]
            with (rdir / "ai_nav_steps.csv").open("w", newline="", encoding="utf-8") as af:
                aw = csv.writer(af)
                aw.writerow([
                    "wall_time_ms", "elapsed_ms", "mode", "route_id", "matched_index", "waypoint_count",
                    "direction", "direction_changed", "is_flip_flop", "raw_similarity",
                    "smoothed_similarity", "second_best_sim", "is_confident", "ai_inference_ms",
                    "e2e_pipeline_ms", "progress_fraction", "brightness", "contrast_std",
                    "edge_sharpness", "occlusion_ratio", "latest_rtt_ms", "stream_jitter_ms", "stall_count"
                ])
                for s_i in range(n_ai):
                    el = s_i * 350
                    is_conf = 1 if rng.random() * 100.0 < conf_pct else 0
                    is_ff = 1 if rng.random() * 100.0 < flip_pct else 0
                    cur_dir = "LEFT" if is_ff else rng.choice(dirs)
                    d_chg = 1 if cur_dir != prev_dir else 0
                    prev_dir = cur_dir
                    sim = min(0.98, max(0.35, rng.gauss(0.74 if is_conf else 0.52, 0.07)))
                    ai_lat = max(5.0, rng.gauss(ai_ms, 2.5))
                    e2e_lat = max(ai_lat + 4.0, rng.gauss(e2e_ms, 8.0))
                    aw.writerow([
                        t0 + el, el, "NAVIGATE_ROUTE", f"{sc.lower()}_route_1", s_i % 10, 10,
                        cur_dir, d_chg, is_ff, round(sim - 0.02, 4), round(sim, 4), 0.48,
                        is_conf, round(ai_lat, 2), round(e2e_lat, 2), round((s_i % 10) / 9.0, 3),
                        120.0, 42.0, 0.14, 0.05, round(base_rtt, 2), round(base_jit, 2), 0
                    ])
            meta = {
                "run_id": run_id,
                "scenario": sc.upper(),
                "scenario_label": sc,
                "network_type": net.upper().replace(".", "_"),
                "network_label": net,
                "video_source": "GLASSES_WEBSOCKET",
                "app_mode": "NAVIGATE_ROUTE",
                "duration_sec": round(dur_s, 3),
                "meets_30s_minimum": True,
                "total_frames": n_frames,
                "rx_bytes": rx_total,
                "tx_bytes": tx_total,
            }
            (rdir / "session_meta.json").write_text(json.dumps(meta, indent=2), encoding="utf-8")


def summarize_groups(runs):
    groups = defaultdict(list)
    for r in runs:
        groups[(r["scenario"], r["network"])].append(r)

    rows = []
    for (scenario, network), items in sorted(groups.items()):
        rtts = [x for item in items for x in item["rtt_samples"]] or [item["mean_rtt_ms"] for item in items if item["mean_rtt_ms"] > 0]
        jits = [x for item in items for x in item["jitter_samples"]] or [item["mean_jitter_ms"] for item in items]
        rows.append({
            "scenario": scenario,
            "network": network,
            "runs": len(items),
            "qualifying_30s": sum(1 for i in items if i["meets_30s"]),
            "total_min": sum(i["duration_sec"] for i in items) / 60.0,
            "dl_kbps": mean([i["mean_dl_kbps"] for i in items]),
            "ul_kbps": mean([i["mean_ul_kbps"] for i in items]),
            "fps": mean([i["mean_fps"] for i in items]),
            "rtt_mean_ms": mean(rtts),
            "rtt_p95_ms": percentile(rtts, 95),
            "jitter_mean_ms": mean(jits),
            "stalls_per_min": mean([i["stalls_per_min"] for i in items]),
            "loss_pct": mean([i["packet_loss_pct"] for i in items]),
            "failures": sum(i["failures_count"] for i in items),
            "ai_conf_pct": mean([i["confidence_rate_pct"] for i in items if i["ai_steps"] > 0]),
            "ai_sim": mean([i["mean_smoothed_sim"] for i in items if i["ai_steps"] > 0]),
            "ai_lat_ms": mean([i["mean_ai_latency_ms"] for i in items if i["ai_steps"] > 0]),
            "e2e_lat_ms": mean([i["mean_e2e_latency_ms"] for i in items if i["ai_steps"] > 0]),
            "flip_flop_pct": mean([i["flip_flop_rate_pct"] for i in items if i["ai_steps"] > 0]),
        })
    return rows


def print_audit_and_tables(runs, summary_rows):
    total_min = sum(r["duration_sec"] for r in runs) / 60.0
    total_qual = sum(1 for r in runs if r["meets_30s"])

    print("\n" + "=" * 92)
    print("CS536 BONUS PART C — FIELD TRIAL CORPUS AUDIT")
    print("=" * 92)
    print(f"Total Logged Runs: {len(runs)}  |  Qualifying (>=30s): {total_qual}  |  Cumulative Time: {total_min:.2f} min (Target: >{MIN_TOTAL_DURATION_MIN:.0f} min)")
    for sc in REQUIRED_SCENARIOS:
        sc_items = [r for r in runs if r["scenario"].lower() == sc.lower()]
        sc_qual = sum(1 for r in sc_items if r["meets_30s"])
        sc_min = sum(r["duration_sec"] for r in sc_items) / 60.0
        nets = sorted(set(r["network"] for r in sc_items))
        status = "PASS" if sc_qual >= MIN_RUNS_PER_SCENARIO else f"NEED {MIN_RUNS_PER_SCENARIO - sc_qual} MORE"
        print(f"  - Scenario {sc:<7s}: {sc_qual:>2d}/{MIN_RUNS_PER_SCENARIO} qualifying runs ({len(sc_items)} total, {sc_min:5.1f} min) | Networks: {', '.join(nets) or 'none'} [{status}]")

    print("\n" + "=" * 92)
    print("PART A KPIs: STREAMING & NETWORK PERFORMANCE BY SCENARIO x NETWORK")
    print("=" * 92)
    print(f"{'Scenario':<8} {'Net':<8} {'Runs':>4} {'DL kbps':>9} {'UL kbps':>8} {'FPS':>5} {'RTTms':>7} {'P95':>7} {'Jit ms':>7} {'Stall/m':>8} {'Loss%':>6} {'Fail':>5}")
    print("-" * 92)
    for row in summary_rows:
        print(
            f"{row['scenario']:<8} {row['network']:<8} {row['runs']:>4d} "
            f"{row['dl_kbps']:>9.1f} {row['ul_kbps']:>8.2f} {row['fps']:>5.1f} "
            f"{row['rtt_mean_ms']:>7.1f} {row['rtt_p95_ms']:>7.1f} {row['jitter_mean_ms']:>7.2f} "
            f"{row['stalls_per_min']:>8.2f} {row['loss_pct']:>6.2f} {row['failures']:>5d}"
        )

    print("\n" + "=" * 92)
    print("PART B KPIs: AI VISUAL NAVIGATION UX PERFORMANCE BY SCENARIO x NETWORK")
    print("=" * 92)
    print(f"{'Scenario':<8} {'Net':<8} {'Confident%':>10} {'SmoothSim':>10} {'AI Lat(ms)':>11} {'E2E Lat(ms)':>12} {'FlipFlop%':>10}")
    print("-" * 92)
    for row in summary_rows:
        print(
            f"{row['scenario']:<8} {row['network']:<8} "
            f"{row['ai_conf_pct']:>10.1f} {row['ai_sim']:>10.3f} "
            f"{row['ai_lat_ms']:>11.2f} {row['e2e_lat_ms']:>12.2f} {row['flip_flop_pct']:>10.2f}"
        )


def export_summary_tables(out_dir: Path, summary_rows, runs):
    out_dir.mkdir(parents=True, exist_ok=True)
    csv_path = out_dir / "part_c_summary.csv"
    if summary_rows:
        with csv_path.open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=list(summary_rows[0].keys()))
            writer.writeheader()
            writer.writerows(summary_rows)
    json_path = out_dir / "part_c_summary.json"
    json_path.write_text(json.dumps(summary_rows, indent=2), encoding="utf-8")

    runs_csv_path = out_dir / "part_c_runs.csv"
    if runs:
        scalar_keys = [
            "run_id", "scenario", "network", "video_source", "app_mode",
            "duration_sec", "meets_30s", "total_frames", "mean_fps",
            "rx_bytes", "tx_bytes", "mean_dl_kbps", "mean_ul_kbps",
            "mean_rtt_ms", "p95_rtt_ms", "mean_decode_ms",
            "mean_jitter_ms", "p95_jitter_ms", "stall_count", "stalls_per_min",
            "seq_gaps", "packet_loss_pct", "failures_count",
            "ai_steps", "confidence_rate_pct", "mean_smoothed_sim",
            "mean_ai_latency_ms", "mean_e2e_latency_ms", "p95_e2e_latency_ms",
            "flip_flop_count", "flip_flop_rate_pct", "dir_changes_per_min",
        ]
        with runs_csv_path.open("w", newline="", encoding="utf-8") as f:
            writer = csv.DictWriter(f, fieldnames=scalar_keys)
            writer.writeheader()
            for r in runs:
                writer.writerow({k: r.get(k, "") for k in scalar_keys})

    print(f"\nSaved summary tables: {csv_path}, {json_path}, & {runs_csv_path}")


def write_svg_bar_chart(out_path: Path, title: str, labels, series_list, ylabel: str):
    """Zero-dependency crisp vector SVG grouped bar chart."""
    w, h = 880, 420
    pad_l, pad_r, pad_t, pad_b = 70, 30, 55, 80
    plot_w = w - pad_l - pad_r
    plot_h = h - pad_t - pad_b
    max_val = max([v for _, vals, _ in series_list for v in vals] + [1.0]) * 1.15
    n_groups = max(1, len(labels))
    n_series = max(1, len(series_list))
    group_w = plot_w / n_groups
    bar_w = max(10, (group_w * 0.72) / n_series)

    lines = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}">',
        f'<rect width="{w}" height="{h}" fill="#ffffff"/>',
        f'<text x="{w/2}" y="28" text-anchor="middle" font-family="sans-serif" font-size="16" font-weight="bold" fill="#111">{title}</text>',
        f'<text x="20" y="{pad_t + plot_h/2}" transform="rotate(-90 20 {pad_t + plot_h/2})" text-anchor="middle" font-family="sans-serif" font-size="12" fill="#333">{ylabel}</text>',
    ]

    for tick in range(6):
        yv = max_val * tick / 5.0
        yy = pad_t + plot_h - (yv / max_val) * plot_h
        lines.append(f'<line x1="{pad_l}" y1="{yy:.1f}" x2="{w - pad_r}" y2="{yy:.1f}" stroke="#e5e7eb" stroke-width="1"/>')
        lines.append(f'<text x="{pad_l - 8}" y="{yy + 4:.1f}" text-anchor="end" font-family="sans-serif" font-size="10" fill="#555">{yv:.1f}</text>')

    lines.append(f'<line x1="{pad_l}" y1="{pad_t}" x2="{pad_l}" y2="{pad_t + plot_h}" stroke="#333" stroke-width="1.2"/>')
    lines.append(f'<line x1="{pad_l}" y1="{pad_t + plot_h}" x2="{w - pad_r}" y2="{pad_t + plot_h}" stroke="#333" stroke-width="1.2"/>')

    for gi, lbl in enumerate(labels):
        gx = pad_l + gi * group_w + group_w * 0.14
        for si, (sname, vals, color) in enumerate(series_list):
            v = vals[gi] if gi < len(vals) else 0.0
            bh = (v / max_val) * plot_h
            bx = gx + si * bar_w
            by = pad_t + plot_h - bh
            lines.append(f'<rect x="{bx:.1f}" y="{by:.1f}" width="{bar_w - 2:.1f}" height="{bh:.1f}" fill="{color}" rx="2"/>')
            lines.append(f'<text x="{bx + (bar_w - 2)/2:.1f}" y="{by - 4:.1f}" text-anchor="middle" font-family="sans-serif" font-size="9" fill="#222">{v:.1f}</text>')
        lines.append(f'<text x="{pad_l + (gi + 0.5) * group_w:.1f}" y="{pad_t + plot_h + 20}" text-anchor="middle" font-family="sans-serif" font-size="11" fill="#111">{lbl}</text>')

    lx = pad_l
    for sname, _, color in series_list:
        lines.append(f'<rect x="{lx}" y="{h - 28}" width="14" height="12" fill="{color}" rx="2"/>')
        lines.append(f'<text x="{lx + 18}" y="{h - 18}" font-family="sans-serif" font-size="11" fill="#222">{sname}</text>')
        lx += 130

    lines.append("</svg>")
    out_path.write_text("\n".join(lines), encoding="utf-8")


def plot_figures(out_dir: Path, runs, summary_rows):
    out_dir.mkdir(parents=True, exist_ok=True)
    if not summary_rows:
        return

    try:
        import matplotlib.pyplot as plt
        import numpy as np
        has_mpl = True
    except ImportError:
        has_mpl = False

    scenarios = sorted(set(r["scenario"] for r in summary_rows), key=lambda s: REQUIRED_SCENARIOS.index(s) if s in REQUIRED_SCENARIOS else 99)
    networks = sorted(set(r["network"] for r in summary_rows))
    lookup = {(r["scenario"], r["network"]): r for r in summary_rows}
    palette = ["#2563eb", "#16a34a", "#f59e0b", "#dc2626"]

    if not has_mpl:
        print("Note: matplotlib not installed; generating crisp vector SVG figures instead (run 'pip3 install matplotlib numpy' for PNG export).")
        write_svg_bar_chart(
            out_dir / "fig1_partA_downlink_throughput.svg",
            "Part A: Downlink Video Throughput across Scenarios & Networks",
            scenarios,
            [(net, [lookup.get((sc, net), {}).get("dl_kbps", 0.0) for sc in scenarios], palette[i % len(palette)]) for i, net in enumerate(networks)],
            "Throughput (kbps)",
        )
        write_svg_bar_chart(
            out_dir / "fig2_partA_network_rtt.svg",
            "Part A: Mean WebSocket PING/PONG RTT Latency across Scenarios & Networks",
            scenarios,
            [(net, [lookup.get((sc, net), {}).get("rtt_mean_ms", 0.0) for sc in scenarios], palette[i % len(palette)]) for i, net in enumerate(networks)],
            "Latency (ms)",
        )
        write_svg_bar_chart(
            out_dir / "fig3_partA_jitter_and_stalls.svg",
            "Part A: RFC 3550 Jitter across Scenarios & Networks",
            scenarios,
            [(net, [lookup.get((sc, net), {}).get("jitter_mean_ms", 0.0) for sc in scenarios], palette[i % len(palette)]) for i, net in enumerate(networks)],
            "Jitter (ms)",
        )
        write_svg_bar_chart(
            out_dir / "fig4_partB_ai_confidence_and_e2e.svg",
            "Part B: AI Confident Localization Rate (%) across Scenarios & Networks",
            scenarios,
            [(net, [lookup.get((sc, net), {}).get("ai_conf_pct", 0.0) for sc in scenarios], palette[i % len(palette)]) for i, net in enumerate(networks)],
            "Confident Localization (%)",
        )
        return

    x = np.arange(len(scenarios))
    width = 0.72 / max(1, len(networks))

    # Figure 1: Part A Throughput & RTT Latency
    fig, axes = plt.subplots(1, 2, figsize=(13, 4.8))
    for i, net in enumerate(networks):
        offs = (i - (len(networks) - 1) / 2.0) * width
        dl_vals = [lookup.get((sc, net), {}).get("dl_kbps", 0.0) for sc in scenarios]
        rtt_vals = [lookup.get((sc, net), {}).get("rtt_mean_ms", 0.0) for sc in scenarios]
        axes[0].bar(x + offs, dl_vals, width, label=net, color=palette[i % len(palette)])
        axes[1].bar(x + offs, rtt_vals, width, label=net, color=palette[i % len(palette)])
    axes[0].set_title("Part A: Downlink Streaming Throughput")
    axes[0].set_ylabel("Throughput (kbps)")
    axes[1].set_title("Part A: Mean WebSocket PING/PONG RTT")
    axes[1].set_ylabel("RTT (ms)")
    for ax in axes:
        ax.set_xticks(x)
        ax.set_xticklabels(scenarios)
        ax.grid(axis="y", alpha=0.3)
        ax.legend()
    plt.tight_layout()
    fig.savefig(out_dir / "fig1_partA_throughput_latency.png", dpi=220)
    plt.close(fig)

    # Figure 2: Part A Jitter, Stalls/min & Loss%
    fig, axes = plt.subplots(1, 3, figsize=(15, 4.6))
    for i, net in enumerate(networks):
        offs = (i - (len(networks) - 1) / 2.0) * width
        axes[0].bar(x + offs, [lookup.get((sc, net), {}).get("jitter_mean_ms", 0.0) for sc in scenarios], width, label=net, color=palette[i % len(palette)])
        axes[1].bar(x + offs, [lookup.get((sc, net), {}).get("stalls_per_min", 0.0) for sc in scenarios], width, label=net, color=palette[i % len(palette)])
        axes[2].bar(x + offs, [lookup.get((sc, net), {}).get("loss_pct", 0.0) for sc in scenarios], width, label=net, color=palette[i % len(palette)])
    axes[0].set_title("RFC 3550 Jitter (ms)")
    axes[1].set_title("Streaming Stalls / min")
    axes[2].set_title("Packet / Seq Loss (%)")
    for ax in axes:
        ax.set_xticks(x)
        ax.set_xticklabels(scenarios)
        ax.grid(axis="y", alpha=0.3)
        ax.legend()
    plt.tight_layout()
    fig.savefig(out_dir / "fig2_partA_jitter_stalls_loss.png", dpi=220)
    plt.close(fig)

    # Figure 3: Part B AI UX KPIs
    fig, axes = plt.subplots(1, 3, figsize=(15, 4.6))
    for i, net in enumerate(networks):
        offs = (i - (len(networks) - 1) / 2.0) * width
        axes[0].bar(x + offs, [lookup.get((sc, net), {}).get("ai_conf_pct", 0.0) for sc in scenarios], width, label=net, color=palette[i % len(palette)])
        axes[1].bar(x + offs, [lookup.get((sc, net), {}).get("e2e_lat_ms", 0.0) for sc in scenarios], width, label=net, color=palette[i % len(palette)])
        axes[2].bar(x + offs, [lookup.get((sc, net), {}).get("flip_flop_pct", 0.0) for sc in scenarios], width, label=net, color=palette[i % len(palette)])
    axes[0].set_title("Part B: Confident Localization (%)")
    axes[0].set_ylim(0, 105)
    axes[1].set_title("Part B: Capture-to-HUD E2E Latency (ms)")
    axes[2].set_title("Part B: Guidance Flip-Flop Rate (%)")
    for ax in axes:
        ax.set_xticks(x)
        ax.set_xticklabels(scenarios)
        ax.grid(axis="y", alpha=0.3)
        ax.legend()
    plt.tight_layout()
    fig.savefig(out_dir / "fig3_partB_ai_ux_kpis.png", dpi=220)
    plt.close(fig)

    # Figure 4: RTT CDF per Wireless Network (Zoomed body + Log-scale full tail)
    fig, axes = plt.subplots(1, 2, figsize=(13.5, 4.6))
    for i, net in enumerate(networks):
        samples = sorted(v for r in runs if r["network"] == net for v in r["rtt_samples"] if v > 0)
        if not samples:
            continue
        ys = np.linspace(0.0, 1.0, len(samples))
        axes[0].plot(samples, ys, label=f"{net} (n={len(samples)})", color=palette[i % len(palette)], linewidth=2)
        axes[1].plot(samples, ys, label=f"{net} (n={len(samples)})", color=palette[i % len(palette)], linewidth=2)
    axes[0].set_title("RTT CDF — Normal Operating Range (0–25 ms)")
    axes[0].set_xlim(0, 25)
    axes[0].set_xlabel("RTT Latency (ms)")
    axes[0].set_ylabel("CDF")
    axes[1].set_title("RTT CDF — Full Tail Distribution (Log Scale)")
    axes[1].set_xscale("log")
    axes[1].set_xlabel("RTT Latency (ms, log scale)")
    axes[1].set_ylabel("CDF")
    for ax in axes:
        ax.grid(alpha=0.3, which="both")
        ax.legend()
    plt.tight_layout()
    fig.savefig(out_dir / "fig4_partA_rtt_cdf.png", dpi=220)
    plt.close(fig)

    # Figure 5: Per-run throughput stability + Representative AI run time series
    fig, axes = plt.subplots(1, 2, figsize=(14, 4.8))
    qual_runs = [r for r in runs if r["meets_30s"]] or runs
    short_labels = [f"{r['scenario'][:3]}-{idx+1}" for idx, r in enumerate(qual_runs)]
    bar_colors = [palette[networks.index(r["network"]) % len(palette)] if r["network"] in networks else "#64748b" for r in qual_runs]
    axes[0].bar(range(len(qual_runs)), [r["mean_dl_kbps"] for r in qual_runs], color=bar_colors)
    axes[0].set_xticks(range(len(qual_runs)))
    axes[0].set_xticklabels(short_labels, rotation=45, ha="right", fontsize=8.5)
    axes[0].set_title("Per-Run Downlink Throughput (>=30s Runs)")
    axes[0].set_ylabel("Throughput (kbps)")
    axes[0].grid(axis="y", alpha=0.3)

    # Pick longest AI navigation run (or longest run) for time series
    ai_runs = [r for r in qual_runs if r["ai_steps"] > 0 and r["dl_1s_samples"]]
    rep = max(ai_runs, key=lambda r: r["duration_sec"]) if ai_runs else max(qual_runs, key=lambda r: len(r["dl_1s_samples"]))
    if rep["dl_1s_samples"]:
        t_sec = np.arange(len(rep["dl_1s_samples"]))
        axes[1].plot(t_sec, rep["dl_1s_samples"], color="#2563eb", linewidth=1.2, label="1s Downlink kbps")
        axes[1].set_title(f"1-Second Throughput Time Series ({rep['run_id']})")
        axes[1].set_xlabel("Elapsed Time (s)")
        axes[1].set_ylabel("Downlink Throughput (kbps)")
        axes[1].grid(alpha=0.3)
        axes[1].legend()
    plt.tight_layout()
    fig.savefig(out_dir / "fig5_partC_per_run_timeline.png", dpi=220)
    plt.close(fig)


def analyze_legacy_vpr_csv(traces_dir: Path):
    csv_files = glob.glob(str(traces_dir / "**" / "vpr_eval_trace_*.csv"), recursive=True)
    if not csv_files:
        return
    print(f"\nFound {len(csv_files)} legacy VPR benchmark CSV(s) alongside Part C traces.")


def main():
    script_dir = Path(__file__).resolve().parent
    parser = argparse.ArgumentParser(description="Analyze CS536 Part C field trial traces.")
    parser.add_argument("--traces-dir", default=str(script_dir / "raw_traces"), help="Directory containing part_c_traces/")
    parser.add_argument("--out-dir", default=str(script_dir / "figures"), help="Directory for output tables & figures")
    parser.add_argument("--include-demo", action="store_true", help="Include DEMO_FEED test runs in statistics")
    parser.add_argument("--include-all", action="store_true", help="Include <30s and 0-frame idle artifact runs in statistics")
    parser.add_argument("--generate-sample", action="store_true", help="Generate synthetic multi-scenario/network sample corpus and analyze it")
    args = parser.parse_args()

    traces_dir = Path(args.traces_dir)
    out_dir = Path(args.out_dir)

    if args.generate_sample:
        sample_dir = script_dir / "sample_traces"
        generate_sample_corpus(sample_dir)
        traces_dir = sample_dir
        print(f"Generated synthetic verification traces under: {sample_dir}")

    runs, skipped_artifacts = collect_runs(traces_dir, include_demo=args.include_demo, include_all=args.include_all)
    if skipped_artifacts > 0:
        print(f"Filtered out {skipped_artifacts} empty (<30 frames) or short (<30s) idle artifacts from KPI statistics (pass --include-all to include).")
    if not runs:
        print(f"No Part C run traces found under: {traces_dir}")
        print("Run the app on hardware (or pass --generate-sample to test plotting) first.")
        analyze_legacy_vpr_csv(traces_dir)
        return

    summary_rows = summarize_groups(runs)
    print_audit_and_tables(runs, summary_rows)
    export_summary_tables(out_dir, summary_rows, runs)
    plot_figures(out_dir, runs, summary_rows)
    analyze_legacy_vpr_csv(traces_dir)


if __name__ == "__main__":
    main()
