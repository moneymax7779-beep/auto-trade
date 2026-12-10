"""Registered trials of R2 / R3 (10 Dec 2026). Written before any validation or hold-out number was computed; the
registry refuses a changed spec under the same id. Ledger rows A-866 (R3) and A-867 (R2)."""
import datetime as dt

D = dt.date.fromisoformat

A866 = {
    'id': 'A-866',
    'family': 'R3-vol-forecast',
    'kind': 'MEASUREMENT',
    'hypothesis': 'A HAR-RV model with India VIX forecasts the next session\'s total realised variance of NIFTY and '
                  'SENSEX better (QLIKE) than the 22-session mean of realised variance.',
    'design_from': D('2025-01-01'), 'design_to': D('2025-06-30'),
    'validation_from': D('2025-07-01'), 'validation_to': D('2025-12-31'),
    'holdout_from': D('2026-01-01'), 'holdout_to': D('2026-12-09'),
    'family_trials': 1,
    'spec': {
        'data': 'ref.index_daily (1-min bars: Upstox to 6 Oct 2026, own capture after); regular sessions = n_bars >= 300',
        'target': 'RV_total(t+1) = overnight_ret(t+1)^2 + rv_intraday(t+1)',
        'model': 'har-vix.v1: rolling OLS on the trailing 250 regular sessions, refit every session, per index: '
                 'RV(t+1) ~ 1 + RV_d + RV_w(5) + RV_m(22) + VIX_close(t)^2/252/1e4; forecast floored at 0.1 x RV_m',
        'benchmarks': {'N1': 'RV_d', 'N2': 'RV_m (22-session mean)', 'N3': 'VIX^2/252/1e4'},
        'loss': 'QLIKE = RV/F - ln(RV/F) - 1',
        'pass': 'Diebold-Mariano (Newey-West) t < -1.65 for har-vix vs N2 on BOTH indices in validation AND hold-out',
        'states': 'percentile of the forecast in its trailing 250 forecasts: LOW < 25th, NORMAL 25th-75th, HIGH > 75th; '
                  'EXPANDING overrides when forecast >= 1.3 x RV_m and above the previous forecast; UNKNOWN when fewer '
                  'than 250 prior regular sessions, the session is not regular, VIX is missing, or the previous regular '
                  'session is not the previous exchange session (gap)',
        'reported': 'QLIKE and MSE per split and index vs N1/N2/N3; state flicker rate; spells and effective '
                    'independent days per state; no state gates anything unless the hold-out passes',
    },
}

A867 = {
    'id': 'A-867',
    'family': 'R2-vrp',
    'kind': 'MEASUREMENT',
    'hypothesis': 'Short ATM weekly NIFTY / SENSEX straddles, delta-hedged daily with the synthetic forward, earn a '
                  'positive variance risk premium after costs (H2a), and the premium is larger when the forecast VRP '
                  'is larger (H2b).',
    'design_from': D('2024-01-01'), 'design_to': D('2025-06-30'),
    'validation_from': D('2025-07-01'), 'validation_to': D('2025-12-31'),
    'holdout_from': D('2026-01-01'), 'holdout_to': D('2026-12-09'),
    'family_trials': 1,
    'spec': {
        'data': 'ref.fo_bhavcopy (exchange UDiFF closes, NSE NIFTY / BSE SENSEX), ref.index_daily, research.vol_forecast',
        'panel': 'each regular session t, index, expiry rank 1 (nearest expiry with >= 1 session after t) and rank 2; '
                 'K = strike nearest UndrlygPric with CE and PE close > 0 and volume > 0; F = K + C - P; '
                 'tau = sessions after t up to and including expiry / 252; IV from the straddle (Black-76, '
                 'undiscounted); delta = straddle delta',
        'pnl': 'hedged_pnl_short = -[(V(t+1) - V(t)) - delta(t) * (F(t+1) - F(t))] at the same K and expiry; on the '
               'expiry day V = |settlement - K| and F = settlement (atr.settle: bhavcopy settlement price)',
        'costs': 'per day = (straddle sale at t: 2 legs fees + 2 half-spreads) / sessions_to_expiry(t) + hedge '
                 'rebalance (futures fees + half-spread on |delta(t) - delta(t-1)| lots); half-spreads measured on '
                 'own-capture minute bid/ask (ATM, 15:00-15:29) and applied to all dates (screen grade); x2 sensitivity',
        'unit': 'net hedged P&L / V(t) (return on premium), rank 1 primary',
        'H2a_pass': 'hold-out mean net > 0 with expiry-clustered bootstrap p(mean <= 0) < 0.05, per index',
        'H2b_signal': 's(t) = IV(t)^2/252 - har-vix forecast of RV(t+1) (A-866); quintile cut points from the design '
                      'period (2025-01..2025-06, where forecasts exist)',
        'H2b_pass': 'hold-out top-quintile mean net > 0 AND top minus bottom > 0, each with clustered bootstrap '
                    'p < 0.05, per index',
        'decision_rule': 'no predictable positive VRP after costs in the hold-out -> options selling as an alpha engine '
                         'stops; the selling capability stays shadow-only (assessment section 3, R2)',
        'power_rule': 'before the hold-out is read: MDE from the design-period sd of the unit, design effect from '
                      'expiry clustering; plausible effect 0.10 sd; if MDE > plausible the result is DESCRIPTIVE_ONLY',
    },
}

ALL = [A866, A867]
