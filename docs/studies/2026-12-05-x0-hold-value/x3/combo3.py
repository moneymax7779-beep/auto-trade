# exploratory: partial booking only when the day/structure says the run is unlikely to continue
import sys; sys.argv=['x','none']
exec(open('test3.py').read().split("if 'reg' in sys.argv")[0])
C = {
 'range_adr<=0.5 (quiet day)': lambda r: (v(r,'range_adr') or 9) <= 0.5,
 'range_adr<=0.7': lambda r: (v(r,'range_adr') or 9) <= 0.7,
 'range_adr>=1.2 (exhausted)': lambda r: (v(r,'range_adr') or 0) >= 1.2,
 'er60<=0.08 (choppy hour)': lambda r: (v(r,'er60') or 9) <= 0.08,
 'trendness<=0.3 (range day)': lambda r: (v(r,'trendness') or 9) <= 0.3,
 'breadth_with<=0.5': lambda r: (v(r,'breadth_with') or 9) <= 0.5,
 'level ahead <=0.5 sig': lambda r: (v(r,'lvl_ahead_sig') or 9) <= 0.5,
 'OI wall ahead <=1 sig': lambda r: (v(r,'wall_ahead_sig') or 99) <= 1,
 'sister lagging (rs_day>=1)': lambda r: (v(r,'rs_day') or -9) >= 1,
 'prev day quiet-range day (adr10<=0.8)': lambda r: (v(r,'adr10') or 9) <= 0.8,
 '0DTE after 13:15': lambda r: r['dte'] == '0' and float(r['tod']) >= 240,
 'vega_pct>=8 & iv falling': lambda r: (v(r,'vega_pct') or 0) >= 8 and (v(r,'iv_chg') or 0) < -1,
}
for lvl in (20, 30, 50):
    for name, cond in C.items():
        eff, n = half(lambda r, c=cond, l=lvl: (v(r,'pnl_pct') or -1e9) >= l and c(r))
        if n >= 15: report(f'half at +{lvl}% if {name}', eff, n, 0.5)
