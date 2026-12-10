"""D-01 settlement for research: the price an expiring index option settles on.

From the exchange F&O bhavcopy (ref.fo_bhavcopy): on its expiry day every expiring contract of the index carries the
final settlement price in `settle` (SttlmPric). Before CAS 2.0 (7 Dec 2026) that price is the official index close;
from 7 Dec 2026 it is the exchange's 15:00-15:30 constituent VWAP, which no capture of ours reproduces. The value must
be identical across all expiring rows; otherwise the expiry is not settled (None) and the caller must skip it.
"""
import datetime as dt

CAS2 = dt.date(2026, 12, 7)


def from_rows(settles):
    """settles: the settle values of every expiring row (options and futures) of one index on its expiry day."""
    vals = {round(float(s), 2) for s in settles if s is not None and float(s) > 0}
    if len(vals) != 1:
        return None
    return vals.pop()


def settlement_price(conn, underlying, expiry):
    with conn.cursor() as cur:
        cur.execute('select settle from ref.fo_bhavcopy where underlying = %s and trade_date = %s and expiry = %s',
                    (underlying, expiry, expiry))
        return from_rows([r[0] for r in cur.fetchall()])


def intrinsic(cp, strike, s):
    return max(s - strike, 0.0) if cp == 'CE' else max(strike - s, 0.0)
