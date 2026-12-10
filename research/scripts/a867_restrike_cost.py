"""A-867 review (10 Dec 2026, DESCRIPTIVE, after the verdict): the registered cost amortises one straddle sale over
the cycle, but the panel re-picks the ATM strike every day (it changes on ~85 % of days), i.e. it measures a straddle
sold at t and bought back at t+1. This recomputes net with that daily round trip (sale + buy-back fees and half-spreads;
the expiry settles free). It cannot change the recorded verdict; it shows whether the verdict depends on the cost model.
usage: python scripts/a867_restrike_cost.py  (reads /out/a867-holdout-panel.csv written by r2_vrp.py --holdout)"""
import sys, json; sys.path.insert(0,'/work')
import pandas as pd, numpy as np
from atr import costs, stats
p=pd.read_csv('/out/a867-holdout-panel.csv', parse_dates=['session_date','expiry'])
p=p[p.expiry_rank==1].copy()
sp=json.load(open('/work/config/a867-spreads.v1.json'))
p['c']=(p.straddle+(p.forward-p.strike))/2; p['p']=(p.straddle-(p.forward-p.strike))/2
def leg(r, sell):
    q=r.lot_size*10; d=r.session_date.date()
    return (costs.option_leg(r.symbol,d,max(r.c,0.05),q,sell)+costs.option_leg(r.symbol,d,max(r.p,0.05),q,sell))/q
hs={u: sp['options'][f'{u}:1']['straddle_halfspread_frac_median'] for u in ('NIFTY','SENSEX')}
p['entry']=[leg(r,True)+hs[r.symbol]*r.straddle for r in p.itertuples()]
p['exitc']=[leg(r,False)+hs[r.symbol]*r.next_straddle if r.next_date!=r.expiry else 0.0 for r in p.itertuples()]
p['hedge']=p.cost_points-p.entry/p.sessions_to_expiry
p['cost_rt']=p.entry+p.exitc+p.hedge          # sell at t, buy back at t+1 (re-strike every day), expiry settles free
p['u_rt']=(p.hedged_pnl_short-p.cost_rt)/p.straddle
p['per']=np.where(p.session_date<'2025-07-01','design',np.where(p.session_date<'2026-01-01','validation','holdout'))
p['cl']=p.symbol+':'+p.expiry.astype(str)
for (s,per),x in p.groupby(['symbol','per'],sort=False):
    b=stats.cluster_bootstrap_mean(x.u_rt,x.cl)
    print(f"{s:6s} {per:10s} cost amortised {x.cost_points.mean()/x.straddle.mean()*100:.2f}% vs daily round trip {x.cost_rt.mean()/x.straddle.mean()*100:.2f}% of premium | "
          f"net u: registered {((x.hedged_pnl_short-x.cost_points)/x.straddle).mean()*100:+.2f}% -> round trip {b['mean']*100:+.2f}% [{b['lo']*100:+.2f},{b['hi']*100:+.2f}] | Rs/lot/day {((x.hedged_pnl_short-x.cost_rt)*x.lot_size).mean():+.0f}")
