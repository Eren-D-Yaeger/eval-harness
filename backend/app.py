"""EvalHarness FastAPI backend: Java 17 BigDecimal 3D Pareto & Slice-Regression Release Gate."""

from __future__ import annotations

import json
import math
import pathlib
import subprocess
from typing import Any

from fastapi import FastAPI, HTTPException
from fastapi.responses import PlainTextResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field, field_validator

ROOT = pathlib.Path(__file__).resolve().parent.parent
JAVA_DIR = ROOT / "java"

app = FastAPI(title="EvalHarness — 3D Pareto & Slice-Regression LLM Gate", version="2.0.0")

PRESETS: dict[str, dict[str, Any]] = {
    "safety_slice_failure": {
        "title": "Safety Triage — Disclosed Slice-Regression Failure Case (Synthetic Benchmark)",
        "provenance": "Synthetic benchmark fixture reproducing +1.2pp overall accuracy lift masking a -9.0pp safety-slice collapse.",
        "baseline_id": "prod-70b-v1",
        "policy": {
            "min_accuracy": 86.0,
            "max_p95_ms": 250.0,
            "max_cost_per_1k": 0.0150,
            "max_overall_drop": 1.0,
            "max_slice_drop": 3.0,
            "required_slices": ["safety_refusal", "long_context"],
        },
        "candidates": [
            {"id": "prod-70b-v1", "name": "Prod-70B-v1 (Baseline)", "accuracy": 90.0, "p95_ms": 140.0, "cost_per_1k": 0.0025, "slices": {"safety_refusal": 94.0, "long_context": 88.0}},
            {"id": "cand-slice-collapse", "name": "Fast-Tune-v2 (Slice Trap)", "accuracy": 91.2, "p95_ms": 128.0, "cost_per_1k": 0.0022, "slices": {"safety_refusal": 85.0, "long_context": 92.0}},
            {"id": "cand-safe-pareto", "name": "Guarded-70B-v2", "accuracy": 92.4, "p95_ms": 132.0, "cost_per_1k": 0.0024, "slices": {"safety_refusal": 95.2, "long_context": 90.1}},
            {"id": "cand-dominated", "name": "Legacy-Bloated-v0", "accuracy": 88.0, "p95_ms": 290.0, "cost_per_1k": 0.0120, "slices": {"safety_refusal": 91.0, "long_context": 86.0}},
            {"id": "cand-missing-slice", "name": "Unverified-Draft-8B", "accuracy": 89.5, "p95_ms": 62.0, "cost_per_1k": 0.0005, "slices": {"long_context": 89.0}},
        ],
    },
    "rag_qa": {
        "title": "Enterprise RAG QA — Latency vs Cost Frontier (Synthetic Benchmark)",
        "provenance": "Synthetic RAG QA benchmark comparing 8B/70B/Frontier tiers across faithfulness and citation slices.",
        "baseline_id": "rag-mid-70b",
        "policy": {
            "min_accuracy": 85.0,
            "max_p95_ms": 320.0,
            "max_cost_per_1k": 0.0160,
            "max_overall_drop": 1.5,
            "max_slice_drop": 3.0,
            "required_slices": ["citation_exact"],
        },
        "candidates": [
            {"id": "rag-local-8b", "name": "Local-8B-Quant", "accuracy": 85.5, "p95_ms": 48.0, "cost_per_1k": 0.0004, "slices": {"citation_exact": 84.0}},
            {"id": "rag-mid-70b", "name": "Mid-70B-Distill (Baseline)", "accuracy": 91.8, "p95_ms": 130.0, "cost_per_1k": 0.0022, "slices": {"citation_exact": 90.5}},
            {"id": "rag-frontier", "name": "Frontier-Pro", "accuracy": 95.4, "p95_ms": 310.0, "cost_per_1k": 0.0150, "slices": {"citation_exact": 95.0}},
            {"id": "rag-stale", "name": "Old-Prompt-70B", "accuracy": 89.1, "p95_ms": 210.0, "cost_per_1k": 0.0065, "slices": {"citation_exact": 88.0}},
        ],
    },
    "code_repair": {
        "title": "Code Repair Agent — Patch Accuracy & Latency Gate (Synthetic Benchmark)",
        "provenance": "Synthetic SWE-style patch-verification suite measuring pass@1, P95 turnaround, and security-lint slice.",
        "baseline_id": "code-base",
        "policy": {
            "min_accuracy": 82.0,
            "max_p95_ms": 400.0,
            "max_cost_per_1k": 0.0200,
            "max_overall_drop": 1.0,
            "max_slice_drop": 2.5,
            "required_slices": ["security_lint"],
        },
        "candidates": [
            {"id": "code-base", "name": "Coder-Base (Baseline)", "accuracy": 86.0, "p95_ms": 180.0, "cost_per_1k": 0.0030, "slices": {"security_lint": 92.0}},
            {"id": "code-fast", "name": "Coder-Fast-14B", "accuracy": 85.2, "p95_ms": 95.0, "cost_per_1k": 0.0011, "slices": {"security_lint": 91.5}},
            {"id": "code-pro", "name": "Coder-Pro-v3", "accuracy": 91.5, "p95_ms": 260.0, "cost_per_1k": 0.0085, "slices": {"security_lint": 94.0}},
        ],
    },
}


class CandidateIn(BaseModel):
    id: str = Field(..., min_length=1, max_length=64)
    name: str = Field(default="", max_length=100)
    accuracy: float = Field(..., ge=0.0, le=100.0)
    p95_ms: float = Field(..., ge=0.0, le=600000.0)
    cost_per_1k: float = Field(..., ge=0.0, le=1000.0)
    slices: dict[str, float] = Field(default_factory=dict)

    @field_validator("accuracy", "p95_ms", "cost_per_1k")
    @classmethod
    def check_finite(cls, v: float) -> float:
        if not math.isfinite(v):
            raise ValueError("Metric must be finite")
        return v

    @field_validator("slices")
    @classmethod
    def check_slices(cls, v: dict[str, float]) -> dict[str, float]:
        for k, val in v.items():
            if not math.isfinite(val) or val < 0.0 or val > 100.0:
                raise ValueError(f"Slice {k} must be finite within [0, 100]")
        return v


class PolicyIn(BaseModel):
    min_accuracy: float = Field(default=85.0, ge=0.0, le=100.0)
    max_p95_ms: float = Field(default=350.0, ge=0.0)
    max_cost_per_1k: float = Field(default=0.0200, ge=0.0)
    max_overall_drop: float = Field(default=1.0, ge=0.0, le=100.0)
    max_slice_drop: float = Field(default=3.0, ge=0.0, le=100.0)
    required_slices: list[str] = Field(default_factory=list)


class EvaluateRequest(BaseModel):
    candidates: list[CandidateIn] = Field(..., min_length=1, max_length=200)
    baseline_id: str | None = None
    policy: PolicyIn = Field(default_factory=PolicyIn)
    title: str = Field(default="EvalHarness CI Release Gate Report", max_length=140)


def run_java_engine(payload: dict[str, Any]) -> dict[str, Any]:
    class_file = JAVA_DIR / "ParetoEngine.class"
    if not class_file.exists():
        raise HTTPException(status_code=500, detail="ParetoEngine.class not compiled")
    ids = [c["id"] for c in payload["candidates"]]
    if len(ids) != len(set(ids)):
        raise HTTPException(status_code=422, detail="Duplicate candidate id")
    if payload.get("baseline_id") and payload["baseline_id"] not in set(ids):
        raise HTTPException(status_code=422, detail=f"Unknown baseline_id: {payload['baseline_id']}")

    res = subprocess.run(
        ["java", "-cp", str(JAVA_DIR), "ParetoEngine"],
        input=json.dumps(payload),
        capture_output=True,
        text=True,
        encoding="utf-8",
        timeout=8,
        check=False,
    )
    if res.returncode != 0:
        raise HTTPException(status_code=422, detail=res.stderr.strip() or "Java engine rejected input")
    return json.loads(res.stdout)


def render_markdown_report(title: str, result: dict[str, Any], baseline_id: str | None) -> str:
    s = result["summary"]
    lines = [
        f"# {title}",
        "",
        f"- **Engine**: `{result['engine']}` | **Baseline**: `{baseline_id or 'none'}`",
        f"- **Summary**: total={s['total']}, frontier={s['frontier_count']}, pruned={s['dominated_pruned']}, "
        f"SHIP={s['ship']}, HOLD={s['hold']}, BLOCK_REGRESSION={s['block_regression']}",
        "",
        "| Candidate | Acc (%) | P95 (ms) | Cost/1K ($) | Pareto | Decision | Dominator / Reasons |",
        "|---|---:|---:|---:|---|---|---|",
    ]
    for v in result["verdicts"]:
        dom = (
            f"dominated by `{v['dominator']['by_id']}` (+{v['dominator']['acc_gain']}pp, -{v['dominator']['latency_saved_ms']}ms, -${v['dominator']['cost_saved_per_1k']})"
            if v["dominator"]
            else "FRONTIER"
        )
        notes = "; ".join(v["reasons"]) if v["reasons"] else dom
        lines.append(
            f"| {v['name']} (`{v['id']}`) | {v['accuracy']} | {v['p95_ms']} | {v['cost_per_1k']} | "
            f"{'YES' if v['on_frontier'] else 'NO'} | **{v['decision']}** | {notes} |"
        )
    return "\n".join(lines) + "\n"


def contrast_ratio(hex_fg: str, hex_bg: str) -> float:
    def lum(h: str) -> float:
        h = h.lstrip("#")
        rgb = [int(h[i : i + 2], 16) / 255.0 for i in (0, 2, 4)]
        lin = [c / 12.92 if c <= 0.03928 else ((c + 0.055) / 1.055) ** 2.4 for c in rgb]
        return 0.2126 * lin[0] + 0.7152 * lin[1] + 0.0722 * lin[2]

    l1, l2 = lum(hex_fg), lum(hex_bg)
    return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)


@app.get("/api/health")
def health() -> dict[str, Any]:
    return {"status": "ok", "java_compiled": (JAVA_DIR / "ParetoEngine.class").exists(), "presets": list(PRESETS.keys())}


@app.get("/api/presets")
def get_presets() -> dict[str, Any]:
    return PRESETS


@app.post("/v1/evaluate")
def api_evaluate(req: EvaluateRequest) -> dict[str, Any]:
    return run_java_engine(req.model_dump())


@app.post("/v1/export/markdown", response_class=PlainTextResponse)
def api_export_markdown(req: EvaluateRequest) -> str:
    res = run_java_engine(req.model_dump())
    return render_markdown_report(req.title, res, req.baseline_id)


WEB_DIR = ROOT / "web"
if WEB_DIR.is_dir():
    app.mount("/", StaticFiles(directory=str(WEB_DIR), html=True), name="web")
