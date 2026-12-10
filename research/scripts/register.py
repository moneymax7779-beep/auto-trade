"""Registers the trials of research/trials.py in research.trial (refuses a changed spec under an existing id)."""
import sys
sys.path.insert(0, '/work')
from atr import db, registry  # noqa: E402
import trials  # noqa: E402

conn = db.connect()
for t in trials.ALL:
    print(t['id'], 'registered' if registry.register(conn, t) else 'already registered, same spec')
