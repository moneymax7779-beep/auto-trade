"""Harness unit tests (R1): settlement, costs, as-of, the hold-out guard, IV inversion, power, statistics."""
import datetime as dt
import math

import numpy as np
import pandas as pd
import pytest

from atr import black76, costs, har, power, registry, settle, stats


# ---- black76 ------------------------------------------------------------------------------------------------------
def test_straddle_iv_round_trip():
    f, k, t = 24000.0, 24050.0, 3 / 252
    for vol in (0.06, 0.12, 0.25, 0.6):
        p = black76.straddle(f, k, t, vol)
        assert black76.implied_vol_straddle(p, f, k, t) == pytest.approx(vol, abs=1e-7)


def test_iv_none_below_intrinsic_and_at_zero_time():
    assert black76.implied_vol_straddle(40.0, 24000, 24050, 3 / 252) is None   # intrinsic is 50
    assert black76.implied_vol_straddle(200.0, 24000, 24000, 0.0) is None


def test_put_call_parity_and_atm_delta():
    f, k, t, v = 24000.0, 23900.0, 5 / 252, 0.14
    c, p = black76.price(f, k, t, v, 'CE'), black76.price(f, k, t, v, 'PE')
    assert c - p == pytest.approx(f - k, abs=1e-9)
    assert black76.straddle_delta(f, f, t, v) == pytest.approx(2 * black76._ncdf(0.5 * v * math.sqrt(t)) - 1, abs=1e-12)


# ---- settlement (D-01) -----------------------------------------------------------------------------------------------
def test_settlement_needs_one_price_across_expiring_rows():
    assert settle.from_rows([25930.51] * 268) == 25930.51
    assert settle.from_rows([25930.51, 25930.52]) is None
    assert settle.from_rows([]) is None
    assert settle.from_rows([None, 0, 25930.51]) == 25930.51          # missing or zero values are ignored


# ---- costs ------------------------------------------------------------------------------------------------------------
def lab_option(und, px, qty, sell, brok):                            # LabCosts.option (2026 rates) with brokerage brok
    turn = px * qty
    exch = (0.000325 if und == 'SENSEX' else 0.0003553) * turn
    sebi = 1e-6 * turn
    gst = 0.18 * (brok + exch + sebi)
    return brok + exch + sebi + gst + (0.0015 * turn if sell else 0.00003 * turn)


def test_option_costs_match_the_lab_rules_in_2026():
    for und in ('NIFTY', 'SENSEX'):
        for sell in (True, False):
            got = costs.option_leg(und, dt.date(2026, 11, 2), 180.0, 75, sell)
            assert got == pytest.approx(lab_option(und, 180.0, 75, sell, 20.0), rel=1e-12)


def test_option_cost_rate_sets_are_dated():
    early = costs.option_leg('NIFTY', dt.date(2024, 3, 1), 100.0, 50, True)
    mid = costs.option_leg('NIFTY', dt.date(2025, 3, 3), 100.0, 50, True)
    late = costs.option_leg('NIFTY', dt.date(2026, 4, 1), 100.0, 50, True)
    turn = 5000.0
    assert early == pytest.approx(20 + 0.0005 * turn + 1e-6 * turn + 0.18 * (20 + 0.0005 * turn + 1e-6 * turn)
                                  + 0.000625 * turn)
    assert mid > early - 1 and late > mid                              # STT 0.1 % from Oct 2024, 0.15 % from Apr 2026
    with pytest.raises(ValueError):
        costs.option_leg('NIFTY', dt.date(2023, 12, 29), 100.0, 50, True)


def test_future_costs_sell_side_stt():
    buy = costs.future_leg('NIFTY', dt.date(2026, 5, 4), 24000.0, 75, False)
    sell = costs.future_leg('NIFTY', dt.date(2026, 5, 4), 24000.0, 75, True)
    assert sell - buy == pytest.approx((0.0005 - 0.00002) * 24000 * 75)


# ---- hold-out guard ---------------------------------------------------------------------------------------------------
def test_holdout_is_read_once():
    registry.check_holdout(None)                                       # first read is allowed
    with pytest.raises(registry.HoldoutAlreadyRead):
        registry.check_holdout(dt.datetime(2026, 12, 10, 18, 0))
    registry.check_holdout(dt.datetime(2026, 12, 10, 18, 0), force=True)


def test_split_of():
    t = {'design_from': dt.date(2024, 1, 1), 'design_to': dt.date(2025, 6, 30),
         'validation_from': dt.date(2025, 7, 1), 'validation_to': dt.date(2025, 12, 31),
         'holdout_from': dt.date(2026, 1, 1), 'holdout_to': dt.date(2026, 12, 9)}
    assert registry.split_of(dt.date(2025, 6, 30), t) == 'design'
    assert registry.split_of(dt.date(2025, 7, 1), t) == 'validation'
    assert registry.split_of(dt.date(2026, 12, 9), t) == 'holdout'
    assert registry.split_of(dt.date(2026, 12, 10), t) is None


# ---- as-of: a forecast at t never reads a row after t -----------------------------------------------------------------
def synthetic(n, seed=3):
    rng = np.random.default_rng(seed)
    v = np.empty(n)
    v[0] = 1e-4
    for i in range(1, n):
        v[i] = 2e-5 + 0.75 * v[i - 1] + 1e-5 * rng.standard_normal()
    rv = np.abs(v) * rng.chisquare(4, n) / 4
    dates = pd.bdate_range('2024-01-01', periods=n).date
    return pd.DataFrame({'date': dates, 'rv_total': rv, 'vix': 100 * np.sqrt(np.abs(v) * 252),
                         'gap_before': False})


def test_har_forecast_is_as_of():
    full = synthetic(420)
    short = full.iloc[:330].copy()
    a = har.forecast_series(short)
    b = har.forecast_series(full)
    # every forecast made at a date present in the short series is identical when later rows exist
    for i in range(len(short) - 1):
        fa, fb = a.forecast.iloc[i], b.forecast.iloc[i]
        assert (pd.isna(fa) and pd.isna(fb)) or fa == pytest.approx(fb, rel=1e-12)
        assert a.state.iloc[i] == b.state.iloc[i]
    assert not pd.isna(a.forecast.iloc[300])


def test_har_unknown_on_warm_up_and_gap():
    x = synthetic(300)
    x.loc[280, 'gap_before'] = True
    fc = har.forecast_series(x)
    assert (fc.state.iloc[:250] == 'UNKNOWN').all()
    assert fc.state.iloc[280] == 'UNKNOWN' and 'gap' in fc.state_reason.iloc[280]


def test_qlike_is_zero_for_a_perfect_forecast_and_asymmetric():
    assert har.qlike([2.0], [2.0])[0] == pytest.approx(0.0)
    assert har.qlike([2.0], [1.0])[0] > har.qlike([1.0], [2.0])[0]    # under-forecasting costs more


# ---- power -----------------------------------------------------------------------------------------------------------
def test_mde_formula():
    z = 1.6448536269514722 + 0.8416212335729143
    assert power.mde(1.0, 100) == pytest.approx(z / 10.0)
    assert power.mde(1.0, 100, design_effect=4.0) == pytest.approx(z / 5.0)
    assert power.n_required(1.0, z / 10.0) == 100


# ---- statistics ------------------------------------------------------------------------------------------------------
def test_cluster_bootstrap_centres_on_the_mean_and_respects_clusters():
    rng = np.random.default_rng(1)
    clusters = np.repeat(np.arange(40), 5)
    shocks = rng.normal(0, 1, 40)[clusters]                           # strongly clustered noise
    v = 0.1 + shocks + rng.normal(0, 0.1, 200)
    r = stats.cluster_bootstrap_mean(v, clusters, reps=4000)
    naive_se = v.std(ddof=1) / math.sqrt(200)
    assert r['lo'] < r['mean'] < r['hi']
    assert (r['hi'] - r['lo']) / 3.92 > 1.8 * naive_se                # wider than the iid interval


def test_deflated_sharpe_falls_with_more_trials():
    rng = np.random.default_rng(5)
    x = rng.normal(0.05, 1.0, 500)
    one = stats.deflated_sharpe(x, 1)['dsr']
    many = stats.deflated_sharpe(x, 400)['dsr']
    assert many < one


def test_newey_west_matches_iid_without_autocorrelation():
    rng = np.random.default_rng(9)
    x = rng.normal(0.0, 1.0, 5000)
    r = stats.newey_west_t(x, lags=0)
    assert r['t'] == pytest.approx(x.mean() / (x.std(ddof=0) / math.sqrt(5000)), rel=1e-9)


# ---- review fixes (10 Dec 2026) ----------------------------------------------------------------------------------------
def test_hedged_pnl_short():
    from atr import vrp
    # straddle 100 -> 130 while the forward rises 50 with delta 0.2: the hedge earns 10, the short loses 30
    assert vrp.hedged_pnl_short(100, 130, 24000, 24050, 0.2) == pytest.approx(-20.0)
    # no move, one day of decay: the short earns the decay
    f, k = 24000.0, 24000.0
    v0, v1 = black76.straddle(f, k, 3 / 252, 0.13), black76.straddle(f, k, 2 / 252, 0.13)
    assert vrp.hedged_pnl_short(v0, v1, f, f, black76.straddle_delta(f, k, 3 / 252, 0.13)) == pytest.approx(v0 - v1)


def test_registry_differences_cover_dates_and_spec():
    stored = {'family': 'R2-vrp', 'hypothesis': 'h', 'kind': 'MEASUREMENT', 'design_from': dt.date(2024, 1, 1),
              'design_to': dt.date(2025, 6, 30), 'validation_from': dt.date(2025, 7, 1),
              'validation_to': dt.date(2025, 12, 31), 'holdout_from': dt.date(2026, 1, 1),
              'holdout_to': dt.date(2026, 12, 9), 'family_trials': 1,
              'spec': {'a': 1, 'forced_reread_20261210': 'reason'}}
    same = {k: v for k, v in stored.items() if k != 'spec'} | {'spec': {'a': 1}}
    assert registry.differences(stored, same) == []
    assert registry.differences(stored, same | {'holdout_from': dt.date(2025, 12, 1)}) == ['holdout_from']
    assert registry.differences(stored, same | {'spec': {'a': 2}}) == ['spec']


UDIFF_HEAD = ('TradDt,BizDt,Sgmt,Src,FinInstrmTp,FinInstrmId,ISIN,TckrSymb,SctySrs,XpryDt,FininstrmActlXpryDt,StrkPric,'
              'OptnTp,FinInstrmNm,OpnPric,HghPric,LwPric,ClsPric,LastPric,PrvsClsgPric,UndrlygPric,SttlmPric,OpnIntrst,'
              'ChngInOpnIntrst,TtlTradgVol,TtlTrfVal,TtlNbOfTxsExctd,SsnId,NewBrdLotQty,Rmks,Rsvd1,Rsvd2,Rsvd3,Rsvd4\n')


def udiff_row(tp, sym, exp, strike, cp, close, settle_px):
    return (f'2026-02-03,2026-02-03,FO,NSE,{tp},1,,{sym},,{exp},{exp},{strike},{cp},x,1,1,1,{close},{close},1,25727.55,'
            f'{settle_px},10,0,5,100,3,F1,65,,,,,\n')


def test_bhavcopy_rows_parse_and_check(tmp_path):
    import sys
    sys.path.insert(0, '/work/scripts')
    import load_bhavcopy as lb
    body = (UDIFF_HEAD
            + udiff_row('IDO', 'NIFTY', '2026-02-03', '25100', 'CE', 628.05, 25727.55)
            + udiff_row('IDO', 'NIFTY', '2026-02-03', '25100', 'PE', 0.25, 25727.55)
            + udiff_row('IDF', 'NIFTY', '2026-02-24', '', '', 25800, 25790)
            + udiff_row('IDO', 'BANKNIFTY', '2026-02-24', '60000', 'CE', 10, 10))
    p = tmp_path / 'f.csv'
    p.write_text(body)
    rows, problems = lb.rows_of(str(p), 'NSE')
    assert len(rows) == 3 and problems == []                   # BANKNIFTY dropped, settlement agrees
    fut = [r for r in rows if r[3] == 'IDF'][0]
    assert fut[5] == 0.0 and fut[6] == 'FUT' and fut[20] == 65
    p.write_text(body.replace('0.25,0.25,1,25727.55,25727.55', '0.25,0.25,1,25727.55,25727.60'))
    _, problems = lb.rows_of(str(p), 'NSE')
    assert problems                                            # two settlement prices on one expiry are reported
    p.write_text(body + udiff_row('IDO', 'NIFTY', '2026-02-03', '25100', 'CE', 1, 25727.55))
    with pytest.raises(ValueError):
        lb.rows_of(str(p), 'NSE')                              # duplicate key
