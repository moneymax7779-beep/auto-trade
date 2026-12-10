"""The one cost model of the research harness: statutory, exchange and brokerage costs of one order leg, from dated
rate sets (the newest set with effective_from on or before the trade date).

Options: config/costs/india-index-options-costs.v5.yaml (v4z's rates from Oct 2024 plus a Jan 2024 set).
Futures: research/config/index-futures-costs.v1.yaml.
Spread is not here: fills are priced by the caller (bid/ask on ticks, or close +- a measured half-spread on bars).
A short option held to settlement pays no exit cost (exercise STT falls on the long holder).
"""
import datetime as dt
import os

import yaml

ROOT = os.environ.get('AUTOTRADE_ROOT', os.path.abspath(os.path.join(os.path.dirname(__file__), '..', '..')))
OPTIONS_FILE = os.path.join(ROOT, 'config', 'costs', 'india-index-options-costs.v5.yaml')
FUTURES_FILE = os.path.join(ROOT, 'research', 'config', 'index-futures-costs.v1.yaml')
EXCHANGE_OF = {'NIFTY': 'NSE', 'BANKNIFTY': 'NSE', 'SENSEX': 'BSE', 'BANKEX': 'BSE'}


class RateSets:
    def __init__(self, path):
        with open(path) as f:
            doc = yaml.safe_load(f)
        self.version = doc['version']
        self.sets = sorted(((dt.date.fromisoformat(str(s['effective_from'])), s) for s in doc['rate_sets']),
                           key=lambda x: x[0])

    def at(self, day):
        chosen = None
        for eff, s in self.sets:
            if eff <= day:
                chosen = s
        if chosen is None:
            raise ValueError(f'no rate set on or before {day} in {self.version}')
        return chosen


_OPT = None
_FUT = None


def _opt():
    global _OPT
    if _OPT is None:
        _OPT = RateSets(OPTIONS_FILE)
    return _OPT


def _fut():
    global _FUT
    if _FUT is None:
        _FUT = RateSets(FUTURES_FILE)
    return _FUT


def _leg(rs, exchange, price, qty, sell):
    turn = abs(price) * qty
    brok = rs['brokerage_per_order']
    exch = rs['exchange_fraction'][exchange] * turn
    sebi = rs['sebi_fraction'] * turn
    gst = rs['gst_fraction'] * (brok + exch + sebi)
    tax = rs['stt_sell_fraction'] * turn if sell else rs['stamp_buy_fraction'] * turn
    return brok + exch + sebi + gst + tax


def option_leg(underlying, day, price, qty, sell):
    """Rupees for one option order leg of qty units at price."""
    return _leg(_opt().at(day), EXCHANGE_OF[underlying], price, qty, sell)


def future_leg(underlying, day, price, qty, sell):
    """Rupees for one futures order leg of qty units at price."""
    return _leg(_fut().at(day), EXCHANGE_OF[underlying], price, qty, sell)


def versions():
    return {'options': _opt().version, 'futures': _fut().version}
