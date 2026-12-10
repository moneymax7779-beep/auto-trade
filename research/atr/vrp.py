"""One day of a short straddle, delta-hedged with the forward (A-867): the short position's P&L in index points.

pnl = -[(V1 - V0) - delta0 * (F1 - F0)], where V is the straddle price at the same strike and expiry, F the forward and
delta0 the straddle delta at the start of the day. On the expiry day V1 = |S - K| and F1 = S (the settlement price).
"""


def hedged_pnl_short(v0, v1, f0, f1, delta0):
    return -((v1 - v0) - delta0 * (f1 - f0))
