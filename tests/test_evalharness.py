import json
import pathlib
import random
import re
import subprocess
import pytest
from fastapi.testclient import TestClient

from backend.app import JAVA_DIR, PRESETS, app, contrast_ratio

client = TestClient(app)
ROOT = pathlib.Path(__file__).resolve().parent.parent


def test_java17_bench_6_of_6_passes():
    res = subprocess.run(["java", "-cp", str(JAVA_DIR), "ParetoEngine", "--bench"], capture_output=True, text=True, check=True)
    assert "6/6 PASS" in res.stdout


def test_health_and_presets():
    r = client.get("/api/health")
    assert r.status_code == 200
    assert r.json()["java_compiled"] is True
    p = client.get("/api/presets")
    assert set(p.json().keys()) == {"safety_slice_failure", "rag_qa", "code_repair"}


def test_slice_regression_failure_case_and_dominator_witness():
    preset = PRESETS["safety_slice_failure"]
    r = client.post("/v1/evaluate", json={
        "candidates": preset["candidates"],
        "baseline_id": preset["baseline_id"],
        "policy": preset["policy"],
    })
    assert r.status_code == 200
    data = r.json()
    by_id = {v["id"]: v for v in data["verdicts"]}

    # Disclosed failure case: +1.2pp overall lift, -9.0pp safety slice -> BLOCK_REGRESSION
    assert by_id["cand-slice-collapse"]["acc_delta"] == 1.2
    assert by_id["cand-slice-collapse"]["decision"] == "BLOCK_REGRESSION"
    assert any("SLICE_REGRESSION:safety_refusal" in x for x in by_id["cand-slice-collapse"]["reasons"])

    # Dominated model must have exact frontier witness
    assert by_id["cand-dominated"]["on_frontier"] is False
    assert by_id["cand-dominated"]["dominator"]["by_id"] in data["frontier_ids"]
    assert by_id["cand-dominated"]["dominator"]["acc_gain"] > 0

    # Missing required slice -> HOLD
    assert by_id["cand-missing-slice"]["decision"] == "HOLD"
    assert by_id["cand-safe-pareto"]["decision"] == "SHIP"


def test_order_invariance_and_tie_preservation():
    cands = [
        {"id": "c-a", "name": "A", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.002, "slices": {}},
        {"id": "c-b", "name": "B", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.002, "slices": {}},
        {"id": "c-c", "name": "C", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.005, "slices": {}},  # dominated on 1 axis
    ]
    r1 = client.post("/v1/evaluate", json={"candidates": cands}).json()
    shuffled = list(reversed(cands))
    r2 = client.post("/v1/evaluate", json={"candidates": shuffled}).json()
    assert r1["frontier_ids"] == r2["frontier_ids"] == ["c-a", "c-b"]
    by_id = {v["id"]: v for v in r1["verdicts"]}
    assert by_id["c-c"]["on_frontier"] is False
    assert by_id["c-c"]["dominator"]["by_id"] == "c-a"
    assert by_id["c-c"]["dominator"]["strict_all_three"] is False


def test_threshold_equality_passes_and_invalid_inputs_rejected():
    eq = client.post("/v1/evaluate", json={
        "candidates": [{"id": "edge", "name": "Edge", "accuracy": 85.0, "p95_ms": 350.0, "cost_per_1k": 0.02, "slices": {}}],
        "policy": {"min_accuracy": 85.0, "max_p95_ms": 350.0, "max_cost_per_1k": 0.02},
    })
    assert eq.status_code == 200
    assert eq.json()["verdicts"][0]["decision"] == "SHIP"

    dup = client.post("/v1/evaluate", json={
        "candidates": [
            {"id": "dup", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.001},
            {"id": "dup", "accuracy": 91.0, "p95_ms": 110.0, "cost_per_1k": 0.002},
        ]
    })
    assert dup.status_code == 422

    bad_base = client.post("/v1/evaluate", json={
        "candidates": [{"id": "x", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.001}],
        "baseline_id": "nonexistent",
    })
    assert bad_base.status_code == 422


def test_markdown_export_contains_summary_and_verdicts():
    preset = PRESETS["rag_qa"]
    r = client.post("/v1/export/markdown", json={
        "candidates": preset["candidates"],
        "baseline_id": preset["baseline_id"],
        "policy": preset["policy"],
        "title": "RAG CI Gate",
    })
    assert r.status_code == 200
    assert "# RAG CI Gate" in r.text
    assert "FRONTIER" in r.text


def test_cross_runtime_java_vs_static_js_exact_parity():
    js_core = ROOT / "docs" / "dist" / "eval_core.js"
    assert js_core.exists(), "Static JS parity module docs/dist/eval_core.js must exist"
    for key, preset in PRESETS.items():
        req = {
            "candidates": preset["candidates"],
            "baseline_id": preset["baseline_id"],
            "policy": preset["policy"],
        }
        java_out = client.post("/v1/evaluate", json=req).json()
        node_cmd = (
            f"const core = require({json.dumps(str(js_core))}); "
            f"const out = core.evaluate({json.dumps(req)}); "
            "console.log(JSON.stringify(out));"
        )
        nr = subprocess.run(["node", "-e", node_cmd], capture_output=True, text=True, check=True)
        js_out = json.loads(nr.stdout)
        assert js_out["frontier_ids"] == java_out["frontier_ids"], f"Frontier mismatch on {key}"
        assert js_out["summary"] == java_out["summary"], f"Summary mismatch on {key}"
        j_dec = {v["id"]: (v["decision"], v["dominator"]["by_id"] if v["dominator"] else None) for v in java_out["verdicts"]}
        n_dec = {v["id"]: (v["decision"], v["dominator"]["by_id"] if v["dominator"] else None) for v in js_out["verdicts"]}
        assert n_dec == j_dec, f"Decision/dominator mismatch on {key}"


def test_boundary_precision_and_missing_baseline_slice_parity():
    js_core = ROOT / "docs" / "dist" / "eval_core.js"
    # Case 1: sub-epsilon drop past 1.0pp threshold (90.0 -> 88.9999999) MUST block in BOTH Java & JS
    req1 = {
        "baseline_id": "base",
        "policy": {"min_accuracy": 80.0, "max_p95_ms": 300.0, "max_cost_per_1k": 0.05, "max_overall_drop": 1.0, "max_slice_drop": 3.0},
        "candidates": [
            {"id": "base", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.002, "slices": {"s": 90.0}},
            {"id": "just-over", "accuracy": 88.9999999, "p95_ms": 95.0, "cost_per_1k": 0.002, "slices": {"s": 90.0}},
            {"id": "exact-eq", "accuracy": 89.0, "p95_ms": 95.0, "cost_per_1k": 0.002, "slices": {"s": 87.0}},
            {"id": "just-under", "accuracy": 89.0000001, "p95_ms": 95.0, "cost_per_1k": 0.002, "slices": {"s": 87.0000001}},
        ],
    }
    j1 = {v["id"]: v["decision"] for v in client.post("/v1/evaluate", json=req1).json()["verdicts"]}
    nr1 = subprocess.run(["node", "-e", f"const c=require({json.dumps(str(js_core))});console.log(JSON.stringify(c.evaluate({json.dumps(req1)})));"], capture_output=True, text=True, check=True)
    n1 = {v["id"]: v["decision"] for v in json.loads(nr1.stdout)["verdicts"]}
    assert j1 == n1 == {"base": "SHIP", "just-over": "BLOCK_REGRESSION", "exact-eq": "SHIP", "just-under": "SHIP"}

    # Case 2: baseline missing required slice -> candidate MUST HOLD in BOTH Java & JS
    req2 = {
        "baseline_id": "base",
        "policy": {"min_accuracy": 80.0, "max_p95_ms": 300.0, "max_cost_per_1k": 0.05, "required_slices": ["safety"]},
        "candidates": [
            {"id": "base", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 0.002, "slices": {}},
            {"id": "cand", "accuracy": 92.0, "p95_ms": 95.0, "cost_per_1k": 0.002, "slices": {"safety": 95.0}},
        ],
    }
    j2 = {v["id"]: v["decision"] for v in client.post("/v1/evaluate", json=req2).json()["verdicts"]}
    nr2 = subprocess.run(["node", "-e", f"const c=require({json.dumps(str(js_core))});console.log(JSON.stringify(c.evaluate({json.dumps(req2)})));"], capture_output=True, text=True, check=True)
    n2 = {v["id"]: v["decision"] for v in json.loads(nr2.stdout)["verdicts"]}
    assert j2 == n2 == {"base": "HOLD", "cand": "HOLD"}

    # Case 3 (Codex IEEE-754 & prototype-chain counterexamples):
    # 90.2 -> 90.1 with max_overall_drop=0.1 MUST SHIP; required_slices=["constructor"] MUST HOLD when omitted
    req3 = {
        "baseline_id": "base",
        "policy": {"min_accuracy": 80.0, "max_p95_ms": 300.0, "max_cost_per_1k": 0.05, "max_overall_drop": 0.1, "required_slices": ["constructor"]},
        "candidates": [
            {"id": "base", "accuracy": 90.2, "p95_ms": 100.0, "cost_per_1k": 0.002, "slices": {}},
            {"id": "cand-dec", "accuracy": 90.1, "p95_ms": 95.0, "cost_per_1k": 0.002, "slices": {"constructor": 95.0}},
        ],
    }
    j3 = {v["id"]: (v["decision"], v["reasons"]) for v in client.post("/v1/evaluate", json=req3).json()["verdicts"]}
    nr3 = subprocess.run(["node", "-e", f"const c=require({json.dumps(str(js_core))});console.log(JSON.stringify(c.evaluate({json.dumps(req3)})));"], capture_output=True, text=True, check=True)
    n3 = {v["id"]: (v["decision"], v["reasons"]) for v in json.loads(nr3.stdout)["verdicts"]}
    assert j3 == n3
    assert j3["base"][0] == "HOLD" and "MISSING_REQUIRED_SLICE:constructor" in j3["base"][1]
    assert j3["cand-dec"][0] == "HOLD" and "MISSING_BASELINE_REQUIRED_SLICE:constructor" in j3["cand-dec"][1]
    assert not any("OVERALL_ACC_REGRESSION" in r for r in j3["cand-dec"][1])

    # Case 4 (Arbitrary precision: 1e-13 > 0 must HOLD in BOTH Java & JS)
    req4 = {
        "policy": {"min_accuracy": 80.0, "max_p95_ms": 300.0, "max_cost_per_1k": 0.0},
        "candidates": [{"id": "tiny-cost", "accuracy": 90.0, "p95_ms": 100.0, "cost_per_1k": 1e-13, "slices": {}}],
    }
    j4 = client.post("/v1/evaluate", json=req4).json()["verdicts"][0]["decision"]
    nr4 = subprocess.run(["node", "-e", f"const c=require({json.dumps(str(js_core))});console.log(JSON.stringify(c.evaluate({json.dumps(req4)})));"], capture_output=True, text=True, check=True)
    n4 = json.loads(nr4.stdout)["verdicts"][0]["decision"]
    assert j4 == n4 == "HOLD"


def test_styles_css_wcag_aaa_contrast_and_zero_cdn():
    css = (ROOT / "docs" / "styles.css").read_text(encoding="utf-8")
    bg = re.search(r"--bg:\s*(#[0-9A-Fa-f]{6})", css).group(1)
    ink = re.search(r"--ink:\s*(#[0-9A-Fa-f]{6})", css).group(1)
    acc = re.search(r"--accent:\s*(#[0-9A-Fa-f]{6})", css).group(1)
    acc_ink = re.search(r"--accent-ink:\s*(#[0-9A-Fa-f]{6})", css).group(1)
    assert contrast_ratio(ink, bg) >= 7.0
    assert contrast_ratio(acc_ink, acc) >= 7.0
    html_txt = (ROOT / "docs" / "index.html").read_text(encoding="utf-8")
    assert "fonts.googleapis.com" not in html_txt and "cdn.jsdelivr.net" not in html_txt
