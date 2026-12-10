"""Records A-866's verdict from design + validation only: the pass rule needs validation AND hold-out, and validation
already fails, so the hold-out is not read (kept unused for a later, separately registered forecaster)."""
import json, sys
sys.path.insert(0, '/work')
from atr import db, registry  # noqa: E402
rep = json.load(open('/out/a866-design-validation.json'))
rep['verdict'] = 'FAIL'
rep['why'] = ('har-vix.v1 is worse than RV_m on validation for both indices (DM t +2.21 NIFTY, +1.69 SENSEX); the pass '
              'rule needs t < -1.65 in validation AND hold-out. Hold-out not read.')
rep['diagnosis'] = ('median VIX coefficient ~0.9, HAR terms ~0: the model is VIX; in H2 2025 VIX^2/252 (5.06e-5) was ~75 % '
                    'above realised (2.90e-5), so the forecast ran high. Next-session RV is barely forecastable at all: '
                    'corr(forecast, realised) 0.02-0.17 for every forecast, the single overnight jump dominates.')
conn = db.connect()
registry.record_result(conn, 'A-866', 'FAIL', rep)
print('A-866 FAIL recorded; hold-out unread')
