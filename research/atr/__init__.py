"""atr: the auto-trade research harness (R1 of the 10 Dec 2026 quant research assessment).

Every research test uses these modules instead of its own copies:
  black76   option prices, greeks and implied volatility on a forward
  costs     one cost model (exchange, statutory, brokerage) per leg, dated rate sets
  settle    the D-01 settlement rule for an expiry (bhavcopy settlement price; official close before CAS 2.0)
  stats     bootstrap (day-clustered, block), Newey-West t, Diebold-Mariano, deflated Sharpe ratio
  power     minimum detectable effect before a test is registered
  registry  research.trial: registration, the hold-out read-once guard, verdicts
  db        connection to autotrade-postgres (research writes only to ref.* backfill and research.* tables)
"""
