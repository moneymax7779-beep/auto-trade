# X0: per position-minute hold value = (what the position actually earned after minute m) - (sell what is held at the bid at m)
import csv, collections, datetime as dt
def ts(s):
    s=s.replace('+00','')
    if '.' in s: a,b=s.split('.'); s=a+'.'+(b+'000000')[:6]
    else: s=s+'.000000'
    return dt.datetime.strptime(s,'%Y-%m-%d %H:%M:%S.%f')
pos = {r['pos']: r for r in csv.DictReader(open('pos.csv'))}
fills = collections.defaultdict(list)
for r in csv.DictReader(open('fills.csv')):
    fills[r['pos']].append((ts(r['at']), 1 if r['order_side']=='BUY' else -1, int(r['qty']), float(r['px'])))
out = csv.writer(open('labels.csv','w'))
out.writerow(['pos','day','strategy','m','held','bid','ask','avg_cost','peak_bid','min_held','hold_value','iv','delta','theta','gamma','vega','ltp'])
for r in csv.DictReader(open('minutes.csv')):
    p = r['pos']; m = ts(r['m']); F = fills[p]
    held = sum(s*q for t,s,q,px in F if t <= m)
    if held <= 0: continue
    fut = sum(-s*q*px for t,s,q,px in F if t > m)       # sells add, buys subtract
    bid = float(r['bid'])
    cost = sum(q*px for t,s,q,px in F if t <= m and s==1) / sum(q for t,s,q,px in F if t <= m and s==1)
    first = min(t for t,s,q,px in F if s==1)
    out.writerow([p, pos[p]['d'], pos[p]['strategy_id'].split('@')[0], r['m'], held, bid, r['ask'], round(cost,4), '', round((m-first).total_seconds()/60,1),
                  round(fut - held*bid, 2), r['iv'], r['delta'], r['theta'], r['gamma'], r['vega'], r['ltp']])
