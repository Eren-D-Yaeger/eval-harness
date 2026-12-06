import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * EvalHarness Java 17 Exact BigDecimal 3D Pareto Frontier & Slice-Regression Gate Engine.
 * Supports stdin JSON gate requests and --bench self-test suite.
 */
public class ParetoEngine {

    public static class Candidate {
        public final String id;
        public final String name;
        public final BigDecimal accuracy;   // 0..100
        public final BigDecimal p95Ms;      // >= 0
        public final BigDecimal costPer1K;  // >= 0 USD per 1k requests
        public final Map<String, BigDecimal> slices;

        public Candidate(String id, String name, BigDecimal accuracy, BigDecimal p95Ms,
                         BigDecimal costPer1K, Map<String, BigDecimal> slices) {
            if (id == null || id.isBlank()) throw new IllegalArgumentException("Missing candidate id");
            if (accuracy == null || accuracy.compareTo(BigDecimal.ZERO) < 0 || accuracy.compareTo(new BigDecimal("100")) > 0)
                throw new IllegalArgumentException("Accuracy out of [0,100] for " + id);
            if (p95Ms == null || p95Ms.compareTo(BigDecimal.ZERO) < 0)
                throw new IllegalArgumentException("Negative p95Ms for " + id);
            if (costPer1K == null || costPer1K.compareTo(BigDecimal.ZERO) < 0)
                throw new IllegalArgumentException("Negative costPer1K for " + id);
            this.id = id;
            this.name = (name == null || name.isBlank()) ? id : name;
            this.accuracy = accuracy;
            this.p95Ms = p95Ms;
            this.costPer1K = costPer1K;
            this.slices = slices != null ? new TreeMap<>(slices) : new TreeMap<>();
            for (Map.Entry<String, BigDecimal> e : this.slices.entrySet()) {
                BigDecimal v = e.getValue();
                if (v == null || v.compareTo(BigDecimal.ZERO) < 0 || v.compareTo(new BigDecimal("100")) > 0) {
                    throw new IllegalArgumentException("Slice score out of [0,100]: " + e.getKey());
                }
            }
        }
    }

    public static class Policy {
        public BigDecimal minAccuracy = new BigDecimal("85.0");
        public BigDecimal maxP95Ms = new BigDecimal("350.0");
        public BigDecimal maxCostPer1K = new BigDecimal("0.0200");
        public BigDecimal maxOverallDrop = new BigDecimal("1.0");
        public BigDecimal maxSliceDrop = new BigDecimal("3.0");
        public List<String> requiredSlices = new ArrayList<>();
    }

    public static class DominatorWitness {
        public final String byId;
        public final boolean strictAllThree;
        public final BigDecimal accGain;
        public final BigDecimal latencySavedMs;
        public final BigDecimal costSavedPer1K;

        public DominatorWitness(String byId, boolean strictAllThree, BigDecimal accGain,
                                BigDecimal latencySavedMs, BigDecimal costSavedPer1K) {
            this.byId = byId;
            this.strictAllThree = strictAllThree;
            this.accGain = accGain;
            this.latencySavedMs = latencySavedMs;
            this.costSavedPer1K = costSavedPer1K;
        }
    }

    public static class Verdict {
        public final Candidate candidate;
        public final boolean onFrontier;
        public final DominatorWitness dominator;
        public final String decision; // BLOCK_REGRESSION -> HOLD -> SHIP
        public final List<String> reasons;
        public final BigDecimal accDelta;
        public final BigDecimal latencyDeltaMs;
        public final BigDecimal costDeltaPer1K;

        public Verdict(Candidate candidate, boolean onFrontier, DominatorWitness dominator,
                       String decision, List<String> reasons, BigDecimal accDelta,
                       BigDecimal latencyDeltaMs, BigDecimal costDeltaPer1K) {
            this.candidate = candidate;
            this.onFrontier = onFrontier;
            this.dominator = dominator;
            this.decision = decision;
            this.reasons = reasons;
            this.accDelta = accDelta;
            this.latencyDeltaMs = latencyDeltaMs;
            this.costDeltaPer1K = costDeltaPer1K;
        }
    }

    public static boolean dominates(Candidate b, Candidate a) {
        boolean betterEq = b.accuracy.compareTo(a.accuracy) >= 0
                && b.p95Ms.compareTo(a.p95Ms) <= 0
                && b.costPer1K.compareTo(a.costPer1K) <= 0;
        boolean strictly = b.accuracy.compareTo(a.accuracy) > 0
                || b.p95Ms.compareTo(a.p95Ms) < 0
                || b.costPer1K.compareTo(a.costPer1K) < 0;
        return betterEq && strictly;
    }

    public static boolean strictlyDominatesAll3(Candidate b, Candidate a) {
        return b.accuracy.compareTo(a.accuracy) > 0
                && b.p95Ms.compareTo(a.p95Ms) < 0
                && b.costPer1K.compareTo(a.costPer1K) < 0;
    }

    public static List<Verdict> evaluate(List<Candidate> input, String baselineId, Policy policy) {
        if (input == null || input.isEmpty()) throw new IllegalArgumentException("Candidate list is empty");
        Set<String> seen = new HashSet<>();
        List<Candidate> sorted = new ArrayList<>();
        for (Candidate c : input) {
            if (!seen.add(c.id)) throw new IllegalArgumentException("Duplicate candidate id: " + c.id);
            sorted.add(c);
        }
        sorted.sort(Comparator.comparing(c -> c.id));

        Candidate baseline = null;
        if (baselineId != null && !baselineId.isBlank()) {
            for (Candidate c : sorted) {
                if (c.id.equals(baselineId)) { baseline = c; break; }
            }
            if (baseline == null) throw new IllegalArgumentException("Unknown baselineId: " + baselineId);
        }

        // 1. Identify exact Pareto frontier (order-invariant due to stable ID sort)
        List<Candidate> frontier = new ArrayList<>();
        Set<String> frontierIds = new HashSet<>();
        for (Candidate a : sorted) {
            boolean dominated = false;
            for (Candidate b : sorted) {
                if (a.id.equals(b.id)) continue;
                if (dominates(b, a)) { dominated = true; break; }
            }
            if (!dominated) {
                frontier.add(a);
                frontierIds.add(a.id);
            }
        }

        // 2. Build dominator witness + deterministic gate verdicts
        List<Verdict> verdicts = new ArrayList<>();
        for (Candidate a : sorted) {
            boolean onFront = frontierIds.contains(a.id);
            DominatorWitness witness = null;
            if (!onFront) {
                Candidate bestStrict = null;
                Candidate bestAny = null;
                for (Candidate f : frontier) {
                    if (dominates(f, a)) {
                        if (bestAny == null) bestAny = f;
                        if (strictlyDominatesAll3(f, a) && bestStrict == null) bestStrict = f;
                    }
                }
                Candidate chosen = bestStrict != null ? bestStrict : bestAny;
                if (chosen != null) {
                    witness = new DominatorWitness(
                            chosen.id,
                            strictlyDominatesAll3(chosen, a),
                            chosen.accuracy.subtract(a.accuracy).setScale(2, RoundingMode.HALF_UP),
                            a.p95Ms.subtract(chosen.p95Ms).setScale(2, RoundingMode.HALF_UP),
                            a.costPer1K.subtract(chosen.costPer1K).setScale(4, RoundingMode.HALF_UP)
                    );
                }
            }

            List<String> blockReasons = new ArrayList<>();
            List<String> holdReasons = new ArrayList<>();

            // Absolute SLO checks (threshold equality passes)
            if (a.accuracy.compareTo(policy.minAccuracy) < 0)
                holdReasons.add("SLO_ACC_BELOW_FLOOR:" + a.accuracy + "<" + policy.minAccuracy);
            if (a.p95Ms.compareTo(policy.maxP95Ms) > 0)
                holdReasons.add("SLO_P95_ABOVE_CEILING:" + a.p95Ms + ">" + policy.maxP95Ms);
            if (a.costPer1K.compareTo(policy.maxCostPer1K) > 0)
                holdReasons.add("SLO_COST_ABOVE_CEILING:" + a.costPer1K + ">" + policy.maxCostPer1K);

            // Required slice presence checks (on both candidate AND baseline when baseline is set)
            for (String reqSlice : policy.requiredSlices) {
                if (!a.slices.containsKey(reqSlice)) {
                    holdReasons.add("MISSING_REQUIRED_SLICE:" + reqSlice);
                } else if (baseline != null && !baseline.slices.containsKey(reqSlice)) {
                    holdReasons.add("MISSING_BASELINE_REQUIRED_SLICE:" + reqSlice);
                }
            }

            BigDecimal accDelta = BigDecimal.ZERO;
            BigDecimal latDelta = BigDecimal.ZERO;
            BigDecimal costDelta = BigDecimal.ZERO;

            if (baseline != null) {
                accDelta = a.accuracy.subtract(baseline.accuracy).setScale(2, RoundingMode.HALF_UP);
                latDelta = a.p95Ms.subtract(baseline.p95Ms).setScale(2, RoundingMode.HALF_UP);
                costDelta = a.costPer1K.subtract(baseline.costPer1K).setScale(4, RoundingMode.HALF_UP);

                if (!a.id.equals(baseline.id)) {
                    BigDecimal overallDrop = baseline.accuracy.subtract(a.accuracy);
                    if (overallDrop.compareTo(policy.maxOverallDrop) > 0) {
                        blockReasons.add("OVERALL_ACC_REGRESSION:-" + overallDrop.setScale(2, RoundingMode.HALF_UP) + "pp");
                    }
                    for (Map.Entry<String, BigDecimal> be : baseline.slices.entrySet()) {
                        String sName = be.getKey();
                        if (a.slices.containsKey(sName)) {
                            BigDecimal sDrop = be.getValue().subtract(a.slices.get(sName));
                            if (sDrop.compareTo(policy.maxSliceDrop) > 0) {
                                blockReasons.add("SLICE_REGRESSION:" + sName + ":-" + sDrop.setScale(2, RoundingMode.HALF_UP) + "pp");
                            }
                        }
                    }
                }
            }

            String decision;
            List<String> allReasons = new ArrayList<>();
            allReasons.addAll(blockReasons);
            allReasons.addAll(holdReasons);
            if (!blockReasons.isEmpty()) {
                decision = "BLOCK_REGRESSION";
            } else if (!holdReasons.isEmpty()) {
                decision = "HOLD";
            } else {
                decision = "SHIP";
            }
            verdicts.add(new Verdict(a, onFront, witness, decision, allReasons, accDelta, latDelta, costDelta));
        }
        return verdicts;
    }

    // Minimal zero-dependency JSON parser for strict stdin contract
    private static class JsonParser {
        private final String s;
        private int pos = 0;

        JsonParser(String s) { this.s = s; }

        void skipWs() { while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++; }

        Object parseValue() {
            skipWs();
            if (pos >= s.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = s.charAt(pos);
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' && s.startsWith("true", pos)) { pos += 4; return Boolean.TRUE; }
            if (c == 'f' && s.startsWith("false", pos)) { pos += 5; return Boolean.FALSE; }
            if (c == 'n' && s.startsWith("null", pos)) { pos += 4; return null; }
            return parseNumber();
        }

        Map<String, Object> parseObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // {
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipWs();
                String k = parseString();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') throw new IllegalArgumentException("Expected :");
                pos++;
                Object v = parseValue();
                map.put(k, v);
                skipWs();
                if (pos >= s.length()) throw new IllegalArgumentException("Unclosed object");
                char c = s.charAt(pos++);
                if (c == '}') break;
                if (c != ',') throw new IllegalArgumentException("Expected , or }");
            }
            return map;
        }

        List<Object> parseArray() {
            List<Object> list = new ArrayList<>();
            pos++; // [
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos >= s.length()) throw new IllegalArgumentException("Unclosed array");
                char c = s.charAt(pos++);
                if (c == ']') break;
                if (c != ',') throw new IllegalArgumentException("Expected , or ]");
            }
            return list;
        }

        String parseString() {
            if (s.charAt(pos) != '"') throw new IllegalArgumentException("Expected string");
            pos++;
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) throw new IllegalArgumentException("Bad escape");
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            String hex = s.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                            break;
                        default: throw new IllegalArgumentException("Invalid escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        BigDecimal parseNumber() {
            int start = pos;
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++;
                else break;
            }
            String num = s.substring(start, pos);
            if (num.isEmpty()) throw new IllegalArgumentException("Invalid number token");
            return new BigDecimal(num);
        }
    }

    private static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String toJson(List<Verdict> verdicts) {
        List<String> frontIds = new ArrayList<>();
        int pruned = 0, blocked = 0, held = 0, shipped = 0;
        for (Verdict v : verdicts) {
            if (v.onFrontier) frontIds.add(v.candidate.id);
            else pruned++;
            if ("BLOCK_REGRESSION".equals(v.decision)) blocked++;
            else if ("HOLD".equals(v.decision)) held++;
            else shipped++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("{\"engine\":\"java17\",\"frontier_ids\":[");
        for (int i = 0; i < frontIds.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(esc(frontIds.get(i))).append('"');
        }
        sb.append("],\"summary\":{\"total\":").append(verdicts.size())
          .append(",\"frontier_count\":").append(frontIds.size())
          .append(",\"dominated_pruned\":").append(pruned)
          .append(",\"ship\":").append(shipped)
          .append(",\"hold\":").append(held)
          .append(",\"block_regression\":").append(blocked)
          .append("},\"verdicts\":[");
        for (int i = 0; i < verdicts.size(); i++) {
            Verdict v = verdicts.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"id\":\"").append(esc(v.candidate.id))
              .append("\",\"name\":\"").append(esc(v.candidate.name))
              .append("\",\"accuracy\":").append(v.candidate.accuracy.toPlainString())
              .append(",\"p95_ms\":").append(v.candidate.p95Ms.toPlainString())
              .append(",\"cost_per_1k\":").append(v.candidate.costPer1K.toPlainString())
              .append(",\"on_frontier\":").append(v.onFrontier)
              .append(",\"decision\":\"").append(v.decision)
              .append("\",\"acc_delta\":").append(v.accDelta.toPlainString())
              .append(",\"latency_delta_ms\":").append(v.latencyDeltaMs.toPlainString())
              .append(",\"cost_delta_per_1k\":").append(v.costDeltaPer1K.toPlainString())
              .append(",\"dominator\":");
            if (v.dominator == null) {
                sb.append("null");
            } else {
                sb.append("{\"by_id\":\"").append(esc(v.dominator.byId))
                  .append("\",\"strict_all_three\":").append(v.dominator.strictAllThree)
                  .append(",\"acc_gain\":").append(v.dominator.accGain.toPlainString())
                  .append(",\"latency_saved_ms\":").append(v.dominator.latencySavedMs.toPlainString())
                  .append(",\"cost_saved_per_1k\":").append(v.dominator.costSavedPer1K.toPlainString())
                  .append("}");
            }
            sb.append(",\"reasons\":[");
            for (int r = 0; r < v.reasons.size(); r++) {
                if (r > 0) sb.append(',');
                sb.append('"').append(esc(v.reasons.get(r))).append('"');
            }
            sb.append("]}");
        }
        sb.append("]}");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<Candidate> parseCandidates(List<Object> arr) {
        List<Candidate> out = new ArrayList<>();
        for (Object item : arr) {
            Map<String, Object> m = (Map<String, Object>) item;
            String id = (String) m.get("id");
            String name = (String) m.getOrDefault("name", id);
            BigDecimal acc = (BigDecimal) m.get("accuracy");
            BigDecimal p95 = (BigDecimal) m.get("p95_ms");
            BigDecimal cost = (BigDecimal) m.get("cost_per_1k");
            Map<String, BigDecimal> slices = new TreeMap<>();
            Object slObj = m.get("slices");
            if (slObj instanceof Map) {
                for (Map.Entry<String, Object> e : ((Map<String, Object>) slObj).entrySet()) {
                    if (e.getValue() instanceof BigDecimal) slices.put(e.getKey(), (BigDecimal) e.getValue());
                }
            }
            out.add(new Candidate(id, name, acc, p95, cost, slices));
        }
        return out;
    }

    private static int runBench() {
        Map<String, BigDecimal> baseSlices = Map.of("safety_refusal", new BigDecimal("94.0"), "long_context", new BigDecimal("88.0"));
        Map<String, BigDecimal> regSlices = Map.of("safety_refusal", new BigDecimal("85.0"), "long_context", new BigDecimal("90.0"));
        Map<String, BigDecimal> okSlices = Map.of("safety_refusal", new BigDecimal("95.0"), "long_context", new BigDecimal("89.0"));

        List<Candidate> cands = List.of(
                new Candidate("m-base", "Prod-Base-70B", new BigDecimal("90.0"), new BigDecimal("140.0"), new BigDecimal("0.0025"), baseSlices),
                new Candidate("m-simpson", "Candidate-SliceDrop", new BigDecimal("91.2"), new BigDecimal("135.0"), new BigDecimal("0.0024"), regSlices),
                new Candidate("m-dom", "Legacy-Dominated", new BigDecimal("88.0"), new BigDecimal("290.0"), new BigDecimal("0.0120"), okSlices),
                new Candidate("m-tie-a", "Tie-Alpha", new BigDecimal("92.0"), new BigDecimal("120.0"), new BigDecimal("0.0020"), okSlices),
                new Candidate("m-tie-b", "Tie-Beta", new BigDecimal("92.0"), new BigDecimal("120.0"), new BigDecimal("0.0020"), okSlices),
                new Candidate("m-missing", "Missing-Slice", new BigDecimal("93.0"), new BigDecimal("150.0"), new BigDecimal("0.0030"), Map.of("long_context", new BigDecimal("91.0")))
        );
        Policy pol = new Policy();
        pol.requiredSlices = List.of("safety_refusal");

        List<Verdict> vs = evaluate(cands, "m-base", pol);
        Map<String, Verdict> byId = new HashMap<>();
        for (Verdict v : vs) byId.put(v.candidate.id, v);

        boolean ok1 = byId.get("m-tie-a").onFrontier && byId.get("m-tie-b").onFrontier; // ties preserved
        boolean ok2 = !byId.get("m-dom").onFrontier && byId.get("m-dom").dominator != null && byId.get("m-dom").dominator.strictAllThree;
        boolean ok3 = "BLOCK_REGRESSION".equals(byId.get("m-simpson").decision); // +1.2% overall, -9.0% safety slice
        boolean ok4 = "HOLD".equals(byId.get("m-missing").decision); // missing required slice
        boolean ok5 = "SHIP".equals(byId.get("m-tie-a").decision);
        boolean ok6 = false;
        try {
            evaluate(List.of(cands.get(0), cands.get(0)), "m-base", pol);
        } catch (IllegalArgumentException expected) {
            ok6 = true;
        }
        int passed = (ok1 ? 1 : 0) + (ok2 ? 1 : 0) + (ok3 ? 1 : 0) + (ok4 ? 1 : 0) + (ok5 ? 1 : 0) + (ok6 ? 1 : 0);
        System.out.println("EVALHARNESS_JAVA17_BENCH: " + passed + "/6 PASS");
        return passed == 6 ? 0 : 1;
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--bench".equals(args[0])) {
            System.exit(runBench());
        }
        String raw = new String(System.in.readAllBytes(), StandardCharsets.UTF_8).trim();
        Object parsed = new JsonParser(raw).parseValue();
        Policy pol = new Policy();
        String baselineId = null;
        List<Candidate> cands;
        if (parsed instanceof List) {
            cands = parseCandidates((List<Object>) parsed);
        } else if (parsed instanceof Map) {
            Map<String, Object> root = (Map<String, Object>) parsed;
            cands = parseCandidates((List<Object>) root.get("candidates"));
            Object b = root.get("baseline_id");
            if (b instanceof String) baselineId = (String) b;
            Object pObj = root.get("policy");
            if (pObj instanceof Map) {
                Map<String, Object> pm = (Map<String, Object>) pObj;
                if (pm.get("min_accuracy") instanceof BigDecimal) pol.minAccuracy = (BigDecimal) pm.get("min_accuracy");
                if (pm.get("max_p95_ms") instanceof BigDecimal) pol.maxP95Ms = (BigDecimal) pm.get("max_p95_ms");
                if (pm.get("max_cost_per_1k") instanceof BigDecimal) pol.maxCostPer1K = (BigDecimal) pm.get("max_cost_per_1k");
                if (pm.get("max_overall_drop") instanceof BigDecimal) pol.maxOverallDrop = (BigDecimal) pm.get("max_overall_drop");
                if (pm.get("max_slice_drop") instanceof BigDecimal) pol.maxSliceDrop = (BigDecimal) pm.get("max_slice_drop");
                if (pm.get("required_slices") instanceof List) {
                    for (Object rs : (List<Object>) pm.get("required_slices")) {
                        if (rs instanceof String) pol.requiredSlices.add((String) rs);
                    }
                }
            }
        } else {
            throw new IllegalArgumentException("Expected JSON array or object");
        }
        System.out.println(toJson(evaluate(cands, baselineId, pol)));
    }
}
