"""Loads research/data/market-events.csv into ref.market_event (replaces the table's rows)."""
import csv
import sys
sys.path.insert(0, '/work')
from atr import db  # noqa: E402

rows = list(csv.DictReader(open('/work/data/market-events.csv')))
conn = db.connect()
with conn.cursor() as cur:
    cur.execute('delete from ref.market_event')
    for r in rows:
        cur.execute('insert into ref.market_event (event_date, event_time_ist, kind, name, source_url, note) '
                    'values (%s, %s, %s, %s, %s, %s)',
                    (r['event_date'], r['event_time_ist'] or None, r['kind'], r['name'], r['source_url'],
                     r['note'] or None))
conn.commit()
print('loaded', len(rows), 'events')
