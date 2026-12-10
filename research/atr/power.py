"""Power rule (R1): before a test is registered as a strategy test, its minimum detectable effect must not exceed a
plausible effect. MDE = (z_{1-alpha} + z_{1-beta}) * sd / sqrt(n_eff), one-sided, with n_eff = n / design_effect
(design_effect > 1 when observations are clustered or serially dependent)."""
import math

from scipy import stats as st


def mde(sd, n, alpha=0.05, power=0.80, design_effect=1.0):
    if n <= 0 or sd <= 0:
        return float('inf')
    n_eff = n / max(1.0, design_effect)
    return (st.norm.ppf(1 - alpha) + st.norm.ppf(power)) * sd / math.sqrt(n_eff)


def n_required(sd, effect, alpha=0.05, power=0.80, design_effect=1.0):
    if effect <= 0:
        return math.inf
    z = st.norm.ppf(1 - alpha) + st.norm.ppf(power)
    return int(math.ceil((z * sd / effect) ** 2 * max(1.0, design_effect)))


def design_effect_ar1(rho, n):
    """Variance inflation of a mean for an AR(1)-like series: 1 + 2 * sum_k (1 - k/n) rho^k."""
    if rho <= 0:
        return 1.0
    return 1.0 + 2.0 * sum((1.0 - k / n) * rho ** k for k in range(1, n))


def verdict(sd, n, plausible_effect, **kw):
    m = mde(sd, n, **kw)
    return {'mde': m, 'plausible_effect': plausible_effect, 'registrable_as_strategy_test': m <= plausible_effect}
