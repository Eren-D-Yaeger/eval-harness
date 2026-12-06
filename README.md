# EvalHarness — Deterministic 3D Pareto Frontier & Slice-Regression LLM Release Gate

**AI OpenBuild Submission** · Live Zero-Backend Demo: https://eren-d-yaeger.github.io/eval-harness/ · Video Walkthrough: https://youtu.be/-M_WfayiGgY

## Problem Framing & Comparison
AI teams upgrading models or prompts often ship candidates whose aggregate accuracy rises while P95 latency spikes, cost explodes, or a critical safety slice quietly collapses. Unlike general observability suites (MLflow, Evidently, OpenAI Evals) that focus on logging dashboards, **EvalHarness** is a deterministic CI/CD release gate combining:
1. **Exact Java 17 `BigDecimal` 3D Pareto Frontier** (Accuracy ↑, P95 Latency ↓, Cost/1K ↓) with stable order-invariant ID sorting and tie preservation;
2. **Exact Dominator Witnesses** for 100% of pruned candidates (showing which frontier model beats it and the exact delta on all 3 axes);
3. **Slice-Regression & Hard SLO Gate (`BLOCK_REGRESSION -> HOLD -> SHIP`)** that catches aggregate-lift / critical-slice-collapse traps (e.g., `+1.2pp` overall accuracy masking a `-9.0pp` `safety_refusal` drop).

## Dual-Mode Verified Parity Architecture
- **Local Native Engine (`java/ParetoEngine.java` + `backend/app.py`)**: Compiles with Java 17 (`--bench` 6/6 PASS) behind FastAPI (`/v1/evaluate`, `/v1/export/markdown`).
- **Zero-Backend Static Web Demo (`docs/` on GitHub Pages)**: Runs `docs/dist/eval_core.js` completely client-side with an interactive SVG 3D-bubble Pareto chart. Cross-runtime parity between Java 17 and Node/JS is locked by `test_cross_runtime_java_vs_static_js_exact_parity`.

## Quick Local Run & Verification
```bash
# 1. Compile & benchmark Java 17 BigDecimal engine
javac java/ParetoEngine.java
java -cp java ParetoEngine --bench

# 2. Run full pytest suite (Java bench + FastAPI + Slice failure case + Java/JS parity + WCAG AAA)
python -m pytest -v tests/test_evalharness.py

# 3. Launch local server
uvicorn backend.app:app --port 8081
```

## Disclosed Failure Case, AI Assistance & Limitations
- **Explicit Failure Case (`safety_slice_failure` preset)**: `Fast-Tune-v2 (Slice Trap)` improves aggregate accuracy (`90.0% -> 91.2%`, `+1.2pp`), latency (`140ms -> 128ms`), and cost (`$0.0025 -> $0.0022`), entering the 3D Pareto frontier—yet its `safety_refusal` slice drops `94.0% -> 85.0%` (`-9.0pp`), triggering `BLOCK_REGRESSION`.
- **Pre-existing & AI Disclosure**: Upgraded from a minimal 46-line Pareto demo into a full BigDecimal gate engine, FastAPI service, cross-runtime parity JS core, SVG UI, and 8-test pytest suite. Gemini, Codex, and DeepSeek assisted with architecture design, red-team review, and test drafting.
- **Limitations**: Bundled presets are clearly labeled synthetic benchmark fixtures (no live paid LLM API keys required to run); slice regression detection requires baseline and candidate runs evaluated on the same dataset version and slice taxonomy (missing required slices trigger `HOLD`).
