"""Inference for research tests: dependence-aware, because trading days are not independent observations.

- cluster_bootstrap_mean: resample whole clusters (a day, an expiry cycle) with replacement. Its p_mean_le_0 is the
  share of bootstrap means <= 0 (percentile bootstrap), an approximation of a one-sided p-value, not an exact null
  test; clusters are treated as independent, so serial dependence between adjacent cycles is not covered.
- block_bootstrap_mean: circular moving-block bootstrap for a serially dependent series.
- newey_west_t: t statistic of a mean with HAC (Bartlett) standard error.
- diebold_mariano: equal predictive accuracy of two forecasts from their loss series (HAC variance).
- deflated_sharpe: probability that the true Sharpe exceeds the best of N trials by luck alone
  (Bailey and Lopez de Prado 2014), with the registered family trial count.
"""
import math

import numpy as np
from scipy import stats as st

EULER = 0.5772156649015329


def cluster_bootstrap_mean(values, clusters, reps=10000, seed=7, alpha=0.05):
    v = np.asarray(values, dtype=float)
    c = np.asarray(clusters)
    keys, inv = np.unique(c, return_inverse=True)
    sums = np.bincount(inv, weights=v, minlength=len(keys))
    counts = np.bincount(inv, minlength=len(keys)).astype(float)
    rng = np.random.default_rng(seed)
    idx = rng.integers(0, len(keys), size=(reps, len(keys)))
    means = sums[idx].sum(axis=1) / counts[idx].sum(axis=1)
    lo, hi = np.quantile(means, [alpha / 2, 1 - alpha / 2])
    p_le_0 = float((means <= 0).mean())
    return {'mean': float(v.mean()), 'lo': float(lo), 'hi': float(hi), 'p_mean_le_0': p_le_0,
            'clusters': int(len(keys)), 'n': int(len(v))}


def block_bootstrap_mean(values, block=10, reps=10000, seed=7, alpha=0.05):
    v = np.asarray(values, dtype=float)
    n = len(v)
    rng = np.random.default_rng(seed)
    nb = int(math.ceil(n / block))
    starts = rng.integers(0, n, size=(reps, nb))
    offs = np.arange(block)
    idx = (starts[:, :, None] + offs[None, None, :]) % n
    means = v[idx.reshape(reps, -1)[:, :n]].mean(axis=1)
    lo, hi = np.quantile(means, [alpha / 2, 1 - alpha / 2])
    return {'mean': float(v.mean()), 'lo': float(lo), 'hi': float(hi), 'p_mean_le_0': float((means <= 0).mean()),
            'n': n, 'block': block}


def _hac_var_of_mean(x, lags):
    x = np.asarray(x, dtype=float)
    n = len(x)
    e = x - x.mean()
    s = float(e @ e) / n
    for k in range(1, min(lags, n - 1) + 1):
        w = 1.0 - k / (lags + 1.0)
        s += 2.0 * w * float(e[k:] @ e[:-k]) / n
    return s / n


def newey_west_t(x, lags=None):
    x = np.asarray(x, dtype=float)
    n = len(x)
    if lags is None:
        lags = int(math.floor(4 * (n / 100.0) ** (2.0 / 9.0)))
    var = _hac_var_of_mean(x, lags)
    t = float(x.mean() / math.sqrt(var)) if var > 0 else float('nan')
    return {'mean': float(x.mean()), 't': t, 'p_one_sided': float(1 - st.norm.cdf(t)) if math.isfinite(t) else None,
            'lags': lags, 'n': n}


def diebold_mariano(loss_a, loss_b, lags=None):
    """d = loss_a - loss_b; negative mean means forecast a is better. Returns the HAC t of mean(d)."""
    d = np.asarray(loss_a, dtype=float) - np.asarray(loss_b, dtype=float)
    r = newey_west_t(d, lags)
    r['p_a_better'] = float(st.norm.cdf(r['t'])) if math.isfinite(r['t']) else None
    return r


def expected_max_sharpe(n_trials, var_sr):
    """Expected maximum of n_trials Sharpe estimates under the null of zero skill (variance var_sr across trials)."""
    if n_trials <= 1:
        return 0.0
    z1 = st.norm.ppf(1 - 1.0 / n_trials)
    z2 = st.norm.ppf(1 - 1.0 / (n_trials * math.e))
    return math.sqrt(var_sr) * ((1 - EULER) * z1 + EULER * z2)


def deflated_sharpe(returns, n_trials, var_sr_trials=None):
    """returns: per-period returns of the chosen strategy. var_sr_trials: variance of the per-period Sharpe across the
    family's trials; when unknown, 1/T (the sampling variance of a zero Sharpe) is used, which is the lenient case."""
    r = np.asarray(returns, dtype=float)
    t = len(r)
    sd = r.std(ddof=1)
    if t < 3 or sd == 0:
        return {'sr': None, 'dsr': None, 'n': t}
    sr = r.mean() / sd
    skew = float(st.skew(r))
    kurt = float(st.kurtosis(r, fisher=False))
    v = var_sr_trials if var_sr_trials is not None else 1.0 / t
    sr0 = expected_max_sharpe(n_trials, v)
    denom = math.sqrt(max(1e-12, 1 - skew * sr + (kurt - 1) / 4.0 * sr * sr))
    z = (sr - sr0) * math.sqrt(t - 1) / denom
    return {'sr': float(sr), 'sr0': float(sr0), 'dsr': float(st.norm.cdf(z)), 'n': t, 'trials': n_trials,
            'skew': skew, 'kurtosis': kurt}
