import csv, collections, datetime as dt
L = collections.defaultdict(list)
for r in csv.DictReader(open('labels.csv')): L[r['pos']].append(r)
pos = {r['pos']: r for r in csv.DictReader(open('pos.csv'))}
dayR0 = {l.split('|')[0]: float(l.split('|')[2]) for l in open('../ee-replays/by-day.txt') if l.split('|')[1]=='R0'}
MON = {m:i+1 for i,m in enumerate('JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC'.split())}
def expiry(sym):
    a = sym.split(); return dt.date(2000+int(a[5]), MON[a[4]], int(a[3]))
rows = []      # one per position
for p, ms in L.items():
    P = pos[p]; peak = 0
    best = max(ms, key=lambda r: -float(r['hold_value']))
    gain = max(0.0, -float(best['hold_value']))
    dte = (expiry(P['symbol']) - dt.date.fromisoformat(P['d'])).days
    # time of best exit (IST)
    t = dt.datetime.strptime(best['m'][:16], '%Y-%m-%d %H:%M') + dt.timedelta(hours=5, minutes=30)
    rows.append(dict(pos=p, day=P['d'], strat=ms[0]['strategy'], net=float(P['net']), gain=gain, dte=dte,
                     minutes=len(ms), exit=P['exit_reason'], best_t=t.strftime('%H:%M') if gain>0 else '',
                     share_exit_better=sum(float(r['hold_value'])<0 for r in ms)/len(ms)))
T = sum(r['gain'] for r in rows)
print(f"positions {len(rows)}  position-minutes {sum(len(v) for v in L.values())}")
print(f"actual net {sum(r['net'] for r in rows):,.0f}   perfect-exit ceiling (1 exit/position, minute bid, before charges) +{T:,.0f}")
print(f"minutes where selling now beat holding: {sum(r['share_exit_better']*r['minutes'] for r in rows)/sum(r['minutes'] for r in rows):.1%}")
def grp(key, title):
    g = collections.defaultdict(lambda: [0,0.0,0.0])
    for r in rows: k=key(r); g[k][0]+=1; g[k][1]+=r['net']; g[k][2]+=r['gain']
    print(f"\n{title:<26}{'n':>5}{'net':>13}{'ceiling':>13}{'ceil/n':>10}")
    for k in sorted(g, key=lambda k: -g[k][2]): n,net,c=g[k]; print(f"{str(k):<26}{n:>5}{net:>13,.0f}{c:>13,.0f}{c/n:>10,.0f}")
grp(lambda r: 'winner' if r['net']>0 else 'loser', 'position outcome')
grp(lambda r: r['strat'], 'strategy')
grp(lambda r: '0DTE' if r['dte']==0 else ('1-2DTE' if r['dte']<=2 else '3+DTE'), 'days to expiry')
grp(lambda r: 'R0 win day' if dayR0[r['day']]>=0 else 'R0 loss day', 'day outcome')
grp(lambda r: r['exit'], 'strategy exit reason')
grp(lambda r: 'H1' if r['day'] <= sorted(dayR0)[22] else 'H2', 'half')
grp(lambda r: (r['best_t'][:2]+':00') if r['best_t'] else 'none', 'best exit hour (IST)')
by = collections.defaultdict(float)
for r in rows: by[r['day']] += r['gain']
top = sorted(by.items(), key=lambda x:-x[1])
print("\ntop ceiling days:", ', '.join(f"{d} {v/1e5:.2f}L (R0 {dayR0[d]/1e5:.2f}L)" for d,v in top[:8]))
s=sorted((r['gain'] for r in rows), reverse=True); print("top 10 positions share of ceiling", f"{sum(s[:10])/T:.0%}", " top 20", f"{sum(s[:20])/T:.0%}")
csv.DictWriter(open('positions.csv','w'), fieldnames=list(rows[0])).writeheader() or None
w=csv.DictWriter(open('positions.csv','w'), fieldnames=list(rows[0])); w.writeheader(); w.writerows(rows)
