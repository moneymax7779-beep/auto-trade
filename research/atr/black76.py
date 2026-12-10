"""Black-76 on a forward, undiscounted (weekly index options: the discount over <= 2 weeks is < 0.3 % of premium and
the same on both legs of a put-call pair, so the forward from parity absorbs it). Time is in years of trading time
(sessions / 252), the convention every R2 / R3 variance uses."""
import math

SQ2 = math.sqrt(2.0)
SESSIONS_PER_YEAR = 252.0


def _ncdf(x):
    return 0.5 * (1.0 + math.erf(x / SQ2))


def _npdf(x):
    return math.exp(-0.5 * x * x) / math.sqrt(2.0 * math.pi)


def price(f, k, t, vol, cp):
    """cp: 'CE' or 'PE'. Intrinsic when t or vol is not positive."""
    if t <= 0 or vol <= 0:
        return max(f - k, 0.0) if cp == 'CE' else max(k - f, 0.0)
    s = vol * math.sqrt(t)
    d1 = (math.log(f / k) + 0.5 * s * s) / s
    d2 = d1 - s
    if cp == 'CE':
        return f * _ncdf(d1) - k * _ncdf(d2)
    return k * _ncdf(-d2) - f * _ncdf(-d1)


def delta(f, k, t, vol, cp):
    if t <= 0 or vol <= 0:
        if cp == 'CE':
            return 1.0 if f > k else 0.0
        return -1.0 if f < k else 0.0
    s = vol * math.sqrt(t)
    d1 = (math.log(f / k) + 0.5 * s * s) / s
    return _ncdf(d1) if cp == 'CE' else _ncdf(d1) - 1.0


def vega(f, k, t, vol):
    """dPrice/dVol per 1.00 of volatility (divide by 100 for one vol point); same for calls and puts."""
    if t <= 0 or vol <= 0:
        return 0.0
    s = vol * math.sqrt(t)
    d1 = (math.log(f / k) + 0.5 * s * s) / s
    return f * _npdf(d1) * math.sqrt(t)


def straddle(f, k, t, vol):
    return price(f, k, t, vol, 'CE') + price(f, k, t, vol, 'PE')


def straddle_delta(f, k, t, vol):
    return delta(f, k, t, vol, 'CE') + delta(f, k, t, vol, 'PE')


def implied_vol_straddle(target, f, k, t, lo=1e-4, hi=5.0, tol=1e-10):
    """The one volatility that prices the straddle at target; None when target is below intrinsic or above the hi
    bound, or t <= 0. Bisection: the straddle price is monotone in vol, so this always converges."""
    if t <= 0 or target is None or not math.isfinite(target):
        return None
    intrinsic = abs(f - k)
    if target <= intrinsic + 1e-12:
        return None
    if straddle(f, k, t, hi) < target:
        return None
    a, b = lo, hi
    for _ in range(200):
        m = 0.5 * (a + b)
        if straddle(f, k, t, m) < target:
            a = m
        else:
            b = m
        if b - a < tol:
            break
    return 0.5 * (a + b)
