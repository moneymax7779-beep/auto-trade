import duckdb, csv, statistics as st
R='/Volumes/T7/autotrade-research/min1/option'
c=duckdb.connect(); c.execute("SET TimeZone='Asia/Kolkata'")
rows=[r for r in csv.DictReader(open('/Users/satyasiripuram/Desktop/Dev/Code/auto-trade/.local/a777/trades.csv')) if r['arm']=='a732-CTL']
out=[]
for r in rows:
    f=f"{R}/{r['session_date']}.parquet"
    def q(ts):
        x=c.execute(f"""select bid,ask from read_parquet('{f}') where symbol=? and bar_start<=?::timestamptz and bid>0 and ask>0
                        order by bar_start desc limit 1""",[r['symbol'],ts]).fetchone()
        return x
    e=q(r['opened_at']); x=q(r['closed_at'])
    if not e or not x: continue
    if not r['quantity'] or not r['average_cost'] or not r['net']: continue
    qty=float(r['quantity'])
    he=(e[1]-e[0])/2; hx=(x[1]-x[0])/2
    out.append(dict(sym=r['symbol'],net=float(r['net']),he_pct=he/((e[0]+e[1])/2)*100,hx_pct=hx/((x[0]+x[1])/2)*100,
                    rs=(he+hx)*qty, prem=float(r['average_cost'])*qty, under=r['underlying']))
print('trades with quotes',len(out),'of',len(rows))
for u in ('NIFTY','SENSEX'):
    s=[o for o in out if o['under']==u]
    if s: print(u,len(s),'median half-spread entry %.3f%% exit %.3f%%'%(st.median(o['he_pct'] for o in s),st.median(o['hx_pct'] for o in s)),
               'crossing cost Rs %.0f total, median Rs %.0f/trade'%(sum(o['rs'] for o in s),st.median(o['rs'] for o in s)))
tot=sum(o['rs'] for o in out); net=sum(o['net'] for o in out)
print('ALL: crossing cost (half-spread both sides) Rs %.0f = %.2f%% of net Rs %.0f; median premium/trade Rs %.0f'%(tot,tot/net*100,net,st.median(o['prem'] for o in out)))
print('mean round-trip half-spreads as % of premium: %.3f%%'%(st.mean((o['rs']/o['prem'])*100 for o in out)))
