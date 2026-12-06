(function (root, factory) {
  if (typeof module === "object" && module.exports) {
    module.exports = factory();
  } else {
    root.EvalCore = factory();
  }
})(typeof self !== "undefined" ? self : this, function () {
  function hasOwn(obj, key) {
    return !!obj && Object.prototype.hasOwnProperty.call(obj, key);
  }

  // Arbitrary-precision decimal { coeff: BigInt, scale: number } isomorphic to Java BigDecimal
  function parseDec(v) {
    let s = String(v).trim();
    const neg = s.startsWith("-");
    s = s.replace(/^[+-]/, "");
    let exp = 0;
    if (/e/i.test(s)) {
      const parts = s.split(/e/i);
      s = parts[0];
      exp = parseInt(parts[1], 10);
    }
    const [ip, fp = ""] = s.split(".");
    const digits = (ip + fp).replace(/^0+(?=\d)/, "") || "0";
    let scale = fp.length - exp;
    let coeff = BigInt(digits);
    if (scale < 0) {
      coeff *= 10n ** BigInt(-scale);
      scale = 0;
    }
    if (neg && coeff !== 0n) coeff = -coeff;
    return { coeff, scale };
  }

  function alignDec(a, b) {
    const maxS = Math.max(a.scale, b.scale);
    const ca = a.coeff * (10n ** BigInt(maxS - a.scale));
    const cb = b.coeff * (10n ** BigInt(maxS - b.scale));
    return [ca, cb, maxS];
  }

  function decCmp(a, b) {
    const [ca, cb] = alignDec(parseDec(a), parseDec(b));
    return ca < cb ? -1 : (ca > cb ? 1 : 0);
  }

  function decDropExceeds(baseVal, candVal, maxDrop) {
    const da = parseDec(baseVal), db = parseDec(candVal), dm = parseDec(maxDrop);
    const maxS = Math.max(da.scale, db.scale, dm.scale);
    const diff = da.coeff * (10n ** BigInt(maxS - da.scale)) - db.coeff * (10n ** BigInt(maxS - db.scale));
    const lim = dm.coeff * (10n ** BigInt(maxS - dm.scale));
    return diff > lim;
  }

  function round(v, d) {
    const f = Math.pow(10, d);
    return Math.round((v + Number.EPSILON) * f) / f;
  }

  function dominates(b, a) {
    const betterEq = decCmp(b.accuracy, a.accuracy) >= 0 && decCmp(b.p95_ms, a.p95_ms) <= 0 && decCmp(b.cost_per_1k, a.cost_per_1k) <= 0;
    const strictly = decCmp(b.accuracy, a.accuracy) > 0 || decCmp(b.p95_ms, a.p95_ms) < 0 || decCmp(b.cost_per_1k, a.cost_per_1k) < 0;
    return betterEq && strictly;
  }

  function strictlyAll3(b, a) {
    return decCmp(b.accuracy, a.accuracy) > 0 && decCmp(b.p95_ms, a.p95_ms) < 0 && decCmp(b.cost_per_1k, a.cost_per_1k) < 0;
  }

  function evaluate(req) {
    const rawCands = req.candidates || [];
    if (!rawCands.length) throw new Error("Candidate list is empty");
    const seen = new Set();
    const sorted = rawCands.map((c) => {
      if (!c.id || seen.has(c.id)) throw new Error("Invalid or duplicate id: " + c.id);
      seen.add(c.id);
      return {
        id: String(c.id),
        name: c.name || String(c.id),
        accuracy: Number(c.accuracy),
        p95_ms: Number(c.p95_ms),
        cost_per_1k: Number(c.cost_per_1k),
        slices: c.slices || {},
      };
    }).sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));

    const pol = Object.assign({
      min_accuracy: 85.0,
      max_p95_ms: 350.0,
      max_cost_per_1k: 0.02,
      max_overall_drop: 1.0,
      max_slice_drop: 3.0,
      required_slices: [],
    }, req.policy || {});

    const baseline = req.baseline_id ? sorted.find((c) => c.id === req.baseline_id) : null;
    if (req.baseline_id && !baseline) throw new Error("Unknown baseline_id: " + req.baseline_id);

    const frontier = [];
    const frontIds = new Set();
    for (const a of sorted) {
      let dom = false;
      for (const b of sorted) {
        if (a.id !== b.id && dominates(b, a)) { dom = true; break; }
      }
      if (!dom) { frontier.push(a); frontIds.add(a.id); }
    }

    let pruned = 0, ship = 0, hold = 0, block = 0;
    const verdicts = sorted.map((a) => {
      const onFrontier = frontIds.has(a.id);
      let dominator = null;
      if (!onFrontier) {
        pruned += 1;
        let bestStrict = null, bestAny = null;
        for (const f of frontier) {
          if (dominates(f, a)) {
            if (!bestAny) bestAny = f;
            if (strictlyAll3(f, a) && !bestStrict) bestStrict = f;
          }
        }
        const chosen = bestStrict || bestAny;
        if (chosen) {
          dominator = {
            by_id: chosen.id,
            strict_all_three: strictlyAll3(chosen, a),
            acc_gain: round(chosen.accuracy - a.accuracy, 2),
            latency_saved_ms: round(a.p95_ms - chosen.p95_ms, 2),
            cost_saved_per_1k: round(a.cost_per_1k - chosen.cost_per_1k, 4),
          };
        }
      }

      const blockReasons = [];
      const holdReasons = [];
      if (decCmp(a.accuracy, pol.min_accuracy) < 0) holdReasons.push(`SLO_ACC_BELOW_FLOOR:${a.accuracy}<${pol.min_accuracy}`);
      if (decCmp(a.p95_ms, pol.max_p95_ms) > 0) holdReasons.push(`SLO_P95_ABOVE_CEILING:${a.p95_ms}>${pol.max_p95_ms}`);
      if (decCmp(a.cost_per_1k, pol.max_cost_per_1k) > 0) holdReasons.push(`SLO_COST_ABOVE_CEILING:${a.cost_per_1k}>${pol.max_cost_per_1k}`);

      for (const rs of (pol.required_slices || [])) {
        if (!hasOwn(a.slices, rs)) holdReasons.push(`MISSING_REQUIRED_SLICE:${rs}`);
        else if (baseline && !hasOwn(baseline.slices, rs)) holdReasons.push(`MISSING_BASELINE_REQUIRED_SLICE:${rs}`);
      }

      let accDelta = 0, latDelta = 0, costDelta = 0;
      if (baseline) {
        accDelta = round(a.accuracy - baseline.accuracy, 2);
        latDelta = round(a.p95_ms - baseline.p95_ms, 2);
        costDelta = round(a.cost_per_1k - baseline.cost_per_1k, 4);
        if (a.id !== baseline.id) {
          if (decDropExceeds(baseline.accuracy, a.accuracy, pol.max_overall_drop)) {
            blockReasons.push(`OVERALL_ACC_REGRESSION:-${round(baseline.accuracy - a.accuracy, 2)}pp`);
          }
          for (const sName of Object.keys(baseline.slices).sort()) {
            if (hasOwn(a.slices, sName)) {
              if (decDropExceeds(baseline.slices[sName], a.slices[sName], pol.max_slice_drop)) {
                blockReasons.push(`SLICE_REGRESSION:${sName}:-${round(baseline.slices[sName] - a.slices[sName], 2)}pp`);
              }
            }
          }
        }
      }

      let decision = "SHIP";
      if (blockReasons.length) { decision = "BLOCK_REGRESSION"; block += 1; }
      else if (holdReasons.length) { decision = "HOLD"; hold += 1; }
      else { ship += 1; }

      return {
        id: a.id, name: a.name, accuracy: a.accuracy, p95_ms: a.p95_ms, cost_per_1k: a.cost_per_1k,
        on_frontier: onFrontier, decision, acc_delta: accDelta, latency_delta_ms: latDelta,
        cost_delta_per_1k: costDelta, dominator, reasons: blockReasons.concat(holdReasons),
      };
    });

    return {
      engine: "static_js_parity",
      frontier_ids: frontier.map((f) => f.id),
      summary: { total: verdicts.length, frontier_count: frontier.length, dominated_pruned: pruned, ship, hold, block_regression: block },
      verdicts,
    };
  }

  return { evaluate };
});
