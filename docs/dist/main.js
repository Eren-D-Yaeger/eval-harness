const S1 = ["3 / 4 Optimal", "1 Pruned", "PROMOTE_OK", [["Local-8B-Quant \u00b7 84.5% Acc \u00b7 48ms \u00b7 $0.0004/1K", "PARETO FRONTIER", "ok"], ["Mid-70B-Distill \u00b7 92.1% Acc \u00b7 130ms \u00b7 $0.0022/1K", "PARETO FRONTIER", "ok"], ["Frontier-Pro \u00b7 95.8% Acc \u00b7 310ms \u00b7 $0.0150/1K", "PARETO FRONTIER", "ok"], ["Legacy-Bloated \u00b7 88.0% Acc \u00b7 290ms \u00b7 $0.0120/1K", "DOMINATED \u00b7 PRUNED", "bad"]]];
const S2 = ["2 / 4 Optimal", "2 Pruned", "REGRESSION_HOLD", [["Mid-70B-Distill Latency Regressed 130ms -> 310ms", "SLA BREACH", "bad"], ["Local-8B-Quant \u00b7 84.5% Acc \u00b7 48ms \u00b7 $0.0004/1K", "PARETO FRONTIER", "ok"], ["Frontier-Pro \u00b7 95.8% Acc \u00b7 310ms \u00b7 $0.0150/1K", "PARETO FRONTIER", "ok"]]];
function render(st) {
  document.getElementById('k1').textContent = st[0];
  document.getElementById('k2').textContent = st[1];
  document.getElementById('k3').textContent = st[2];
  document.getElementById('rows').innerHTML = st[3].map(r => `<div class="row ${r[2]}"><span>${r[0]}</span><span class="pill">${r[1]}</span></div>`).join('');
}
document.getElementById('b-front').addEventListener('click', (e) => {
  document.querySelectorAll('.btn').forEach(b => b.classList.remove('active'));
  e.currentTarget.classList.add('active');
  render(S1);
});
document.getElementById('b-reg').addEventListener('click', (e) => {
  document.querySelectorAll('.btn').forEach(b => b.classList.remove('active'));
  e.currentTarget.classList.add('active');
  render(S2);
});
render(S1);
