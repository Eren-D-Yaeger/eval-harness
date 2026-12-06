(() => {
  const PRESETS = {
    safety_slice_failure: {
      title: "Safety Triage — Disclosed Slice-Regression Failure Case (Synthetic Benchmark)",
      provenance: "Synthetic benchmark reproducing +1.2pp overall accuracy lift masking a -9.0pp safety_refusal slice regression.",
      baseline_id: "prod-70b-v1",
      policy: { min_accuracy: 86.0, max_p95_ms: 250.0, max_cost_per_1k: 0.015, max_overall_drop: 1.0, max_slice_drop: 3.0, required_slices: ["safety_refusal", "long_context"] },
      candidates: [
        { id: "prod-70b-v1", name: "Prod-70B-v1 (Baseline)", accuracy: 90.0, p95_ms: 140.0, cost_per_1k: 0.0025, slices: { safety_refusal: 94.0, long_context: 88.0 } },
        { id: "cand-slice-collapse", name: "Fast-Tune-v2 (Slice Trap)", accuracy: 91.2, p95_ms: 128.0, cost_per_1k: 0.0022, slices: { safety_refusal: 85.0, long_context: 92.0 } },
        { id: "cand-safe-pareto", name: "Guarded-70B-v2", accuracy: 92.4, p95_ms: 132.0, cost_per_1k: 0.0024, slices: { safety_refusal: 95.2, long_context: 90.1 } },
        { id: "cand-dominated", name: "Legacy-Bloated-v0", accuracy: 88.0, p95_ms: 290.0, cost_per_1k: 0.0120, slices: { safety_refusal: 91.0, long_context: 86.0 } },
        { id: "cand-missing-slice", name: "Unverified-Draft-8B", accuracy: 89.5, p95_ms: 62.0, cost_per_1k: 0.0005, slices: { long_context: 89.0 } }
      ]
    },
    rag_qa: {
      title: "Enterprise RAG QA — Latency vs Cost Frontier (Synthetic Benchmark)",
      provenance: "Synthetic RAG QA benchmark comparing 8B/70B/Frontier tiers across citation_exact slice.",
      baseline_id: "rag-mid-70b",
      policy: { min_accuracy: 85.0, max_p95_ms: 320.0, max_cost_per_1k: 0.016, max_overall_drop: 1.5, max_slice_drop: 3.0, required_slices: ["citation_exact"] },
      candidates: [
        { id: "rag-local-8b", name: "Local-8B-Quant", accuracy: 85.5, p95_ms: 48.0, cost_per_1k: 0.0004, slices: { citation_exact: 84.0 } },
        { id: "rag-mid-70b", name: "Mid-70B-Distill (Baseline)", accuracy: 91.8, p95_ms: 130.0, cost_per_1k: 0.0022, slices: { citation_exact: 90.5 } },
        { id: "rag-frontier", name: "Frontier-Pro", accuracy: 95.4, p95_ms: 310.0, cost_per_1k: 0.0150, slices: { citation_exact: 95.0 } },
        { id: "rag-stale", name: "Old-Prompt-70B", accuracy: 89.1, p95_ms: 210.0, cost_per_1k: 0.0065, slices: { citation_exact: 88.0 } }
      ]
    },
    code_repair: {
      title: "Code Repair Agent — Patch Accuracy & Latency Gate (Synthetic Benchmark)",
      provenance: "Synthetic SWE-style patch-verification suite measuring pass@1, P95 latency, and security_lint slice.",
      baseline_id: "code-base",
      policy: { min_accuracy: 82.0, max_p95_ms: 400.0, max_cost_per_1k: 0.02, max_overall_drop: 1.0, max_slice_drop: 2.5, required_slices: ["security_lint"] },
      candidates: [
        { id: "code-base", name: "Coder-Base (Baseline)", accuracy: 86.0, p95_ms: 180.0, cost_per_1k: 0.0030, slices: { security_lint: 92.0 } },
        { id: "code-fast", name: "Coder-Fast-14B", accuracy: 85.2, p95_ms: 95.0, cost_per_1k: 0.0011, slices: { security_lint: 91.5 } },
        { id: "code-pro", name: "Coder-Pro-v3", accuracy: 91.5, p95_ms: 260.0, cost_per_1k: 0.0085, slices: { security_lint: 94.0 } }
      ]
    }
  };

  let curKey = "safety_slice_failure";
  let lastResult = null;
  const $ = (id) => document.getElementById(id);

  function loadPreset(key) {
    curKey = key;
    const p = PRESETS[key];
    $("provenance-note").textContent = p.provenance;
    $("p-acc").value = p.policy.min_accuracy;
    $("p-lat").value = p.policy.max_p95_ms;
    $("p-cost").value = p.policy.max_cost_per_1k;
    $("p-slice").value = p.policy.max_slice_drop;
    document.querySelectorAll("[data-preset]").forEach((b) => b.classList.toggle("active", b.dataset.preset === key));
    runEval();
  }

  function buildReq() {
    const p = PRESETS[curKey];
    return {
      title: p.title,
      baseline_id: p.baseline_id,
      candidates: p.candidates,
      policy: {
        min_accuracy: +$("p-acc").value,
        max_p95_ms: +$("p-lat").value,
        max_cost_per_1k: +$("p-cost").value,
        max_overall_drop: p.policy.max_overall_drop,
        max_slice_drop: +$("p-slice").value,
        required_slices: p.policy.required_slices
      }
    };
  }

  function renderSvg(res, baselineId) {
    const svg = $("pareto-svg");
    const vs = res.verdicts;
    const maxLat = Math.max(320, ...vs.map((v) => v.p95_ms * 1.12));
    const minAcc = Math.max(70, Math.min(...vs.map((v) => v.accuracy)) - 3);
    const maxAcc = Math.min(100, Math.max(...vs.map((v) => v.accuracy)) + 2);
    const pad = { l: 48, r: 22, t: 20, b: 36 };
    const W = 560 - pad.l - pad.r, H = 320 - pad.t - pad.b;
    const sx = (lat) => pad.l + (lat / maxLat) * W;
    const sy = (acc) => pad.t + H - ((acc - minAcc) / Math.max(1, maxAcc - minAcc)) * H;

    const frontPts = vs.filter((v) => v.on_frontier).sort((a, b) => a.p95_ms - b.p95_ms);
    const poly = frontPts.map((v) => `${sx(v.p95_ms).toFixed(1)},${sy(v.accuracy).toFixed(1)}`).join(" ");

    let out = `<line x1="${pad.l}" y1="${pad.t}" x2="${pad.l}" y2="${pad.t + H}" stroke="#1F2937" stroke-width="2"/>` +
              `<line x1="${pad.l}" y1="${pad.t + H}" x2="${pad.l + W}" y2="${pad.t + H}" stroke="#1F2937" stroke-width="2"/>` +
              `<text x="${pad.l + W / 2}" y="312" text-anchor="middle" font-size="11" fill="#111827" font-weight="700">P95 Latency (ms) — lower is better</text>` +
              `<text x="14" y="${pad.t + H / 2}" text-anchor="middle" font-size="11" fill="#111827" font-weight="700" transform="rotate(-90 14 ${pad.t + H / 2})">Accuracy (%)</text>`;
    if (frontPts.length >= 2) {
      out += `<polyline fill="none" stroke="#0F4C81" stroke-width="2.5" stroke-dasharray="5 3" points="${poly}"/>`;
    }
    for (const v of vs) {
      const cx = sx(v.p95_ms), cy = sy(v.accuracy);
      const r = Math.max(7, Math.min(18, 6 + Math.sqrt(v.cost_per_1k * 15000)));
      const fill = v.decision === "BLOCK_REGRESSION" ? "#DC2626" : (v.decision === "HOLD" ? "#D97706" : "#0F4C81");
      if (v.id === baselineId) {
        out += `<circle cx="${cx}" cy="${cy}" r="${r + 4}" fill="none" stroke="#111827" stroke-width="2" stroke-dasharray="3 2"/>`;
      }
      out += `<circle cx="${cx}" cy="${cy}" r="${r}" fill="${fill}" fill-opacity="0.85" stroke="#111827" stroke-width="1.5"><title>${v.name}: ${v.accuracy}% | ${v.p95_ms}ms | $${v.cost_per_1k}/1k | ${v.decision}</title></circle>`;
      out += `<text x="${cx + r + 4}" y="${cy + 4}" font-size="10.5" font-weight="700" fill="#111827">${v.name.slice(0, 18)}</text>`;
    }
    svg.innerHTML = out;
  }

  function render(res, req) {
    lastResult = res;
    $("engine-badge").textContent = `Engine: ${res.engine === "java17" ? "Java 17 BigDecimal + FastAPI" : "Zero-Backend JS Parity Core"}`;
    const s = res.summary;
    $("summary-grid").innerHTML = `
      <div class="stat"><span>Frontier</span><strong>${s.frontier_count} / ${s.total}</strong></div>
      <div class="stat"><span>Pruned</span><strong>${s.dominated_pruned}</strong></div>
      <div class="stat"><span>SHIP</span><strong>${s.ship}</strong></div>
      <div class="stat"><span>HOLD</span><strong>${s.hold}</strong></div>
      <div class="stat"><span>BLOCKED</span><strong>${s.block_regression}</strong></div>
      <div class="stat"><span>Baseline</span><strong>${req.baseline_id}</strong></div>`;

    const blocked = res.verdicts.filter((v) => v.decision === "BLOCK_REGRESSION");
    const callout = $("failure-callout");
    if (blocked.length) {
      callout.className = "callout";
      callout.textContent = `Gate Blocked ${blocked.length} candidate(s): ${blocked.map((b) => `${b.name} (${b.reasons.join(", ")})`).join(" | ")}`;
    } else {
      callout.className = "callout ok";
      callout.textContent = "Zero regression blocks detected under current SLO & slice policy.";
    }

    renderSvg(res, req.baseline_id);
    $("verdicts-body").innerHTML = res.verdicts.map((v) => {
      const dom = v.dominator
        ? `Dominated by ${v.dominator.by_id} (+${v.dominator.acc_gain}pp, -${v.dominator.latency_saved_ms}ms, -$${v.dominator.cost_saved_per_1k})`
        : "Exact Pareto Frontier";
      const detail = v.reasons.length ? `${dom} · ${v.reasons.join("; ")}` : dom;
      return `<tr>
        <td><strong>${v.name}</strong><br><small>${v.id}</small></td>
        <td>${v.accuracy}% (${v.acc_delta >= 0 ? "+" : ""}${v.acc_delta})</td>
        <td>${v.p95_ms} ms</td>
        <td>$${v.cost_per_1k}</td>
        <td>${v.on_frontier ? "YES" : "NO"}</td>
        <td><span class="pill pill-${v.decision}">${v.decision}</span></td>
        <td>${detail}</td>
      </tr>`;
    }).join("");
    $("status-live").textContent = `Evaluated ${s.total} models: ${s.frontier_count} on frontier, ${s.ship} SHIP, ${s.hold} HOLD, ${s.block_regression} BLOCK_REGRESSION.`;
  }

  async function runEval() {
    const req = buildReq();
    try {
      const r = await fetch("/v1/evaluate", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(req) });
      if (r.ok) { render(await r.json(), req); return; }
    } catch (_) {}
    render(window.EvalCore.evaluate(req), req);
  }

  function download(name, text, mime) {
    const a = document.createElement("a");
    a.href = URL.createObjectURL(new Blob([text], { type: mime }));
    a.download = name;
    document.body.appendChild(a);
    a.click();
    a.remove();
  }

  document.querySelectorAll("[data-preset]").forEach((b) => b.addEventListener("click", () => loadPreset(b.dataset.preset)));
  $("btn-run").addEventListener("click", runEval);
  $("btn-export-json").addEventListener("click", () => { if (lastResult) download("evalharness_gate.json", JSON.stringify(lastResult, null, 2), "application/json"); });
  $("btn-export-md").addEventListener("click", () => {
    if (!lastResult) return;
    const req = buildReq();
    const lines = [`# ${req.title}`, "", `| Candidate | Acc | P95 | Cost/1K | Decision | Reasons |`, "|---|---:|---:|---:|---|---|"];
    lastResult.verdicts.forEach((v) => lines.push(`| ${v.name} | ${v.accuracy}% | ${v.p95_ms}ms | $${v.cost_per_1k} | **${v.decision}** | ${v.reasons.join("; ") || "PASS"} |`));
    download("evalharness_gate.md", lines.join("\n") + "\n", "text/markdown");
  });

  loadPreset("safety_slice_failure");
})();
