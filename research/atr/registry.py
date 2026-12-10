"""Trial registry (R1): research.trial rows are written before any hold-out data is read, and a hold-out is read once.

register(): inserts a trial; refuses to change the spec of a trial that already exists (a changed design is a new id).
open_holdout(): the only way to get the hold-out window; records the first read and raises on a second one, unless
force=True with a reason (logged). Days of the global hold-out set (research.session_split HELD_OUT) inside the window
are also written to research.held_out_use with the trial id.
record_result(): stores the verdict once.
"""
import datetime as dt
import json


class HoldoutAlreadyRead(RuntimeError):
    pass


def split_of(day, trial):
    """'design', 'validation', 'holdout' or None, from a trial dict (dates as datetime.date)."""
    for name in ('design', 'validation', 'holdout'):
        a, b = trial.get(f'{name}_from'), trial.get(f'{name}_to')
        if a and b and a <= day <= b:
            return name
    return None


def check_holdout(holdout_read_at, force=False):
    """Pure rule used by open_holdout (and tested): a second read needs force."""
    if holdout_read_at is not None and not force:
        raise HoldoutAlreadyRead(f'hold-out already read at {holdout_read_at}; a second read needs force=True and a reason')


FROZEN = ['family', 'hypothesis', 'kind', 'design_from', 'design_to', 'validation_from', 'validation_to', 'holdout_from',
          'holdout_to', 'family_trials']


def differences(stored, trial):
    """Fields of a registered trial (stored: column -> value, spec as parsed JSON) that a new definition changes.
    Forced re-read notes (spec keys forced_reread_*) are the registry's own and are ignored."""
    out = [k for k in FROZEN if k in trial and str(stored.get(k)) != str(trial[k])]
    spec_a = {k: v for k, v in (stored.get('spec') or {}).items() if not k.startswith('forced_reread_')}
    if json.dumps(spec_a, sort_keys=True, default=str) != json.dumps(trial.get('spec', {}), sort_keys=True, default=str):
        out.append('spec')
    return out


def register(conn, trial):
    keys = ['id'] + FROZEN + ['planned_n', 'pilot_sd', 'mde', 'plausible_effect']
    with conn.cursor() as cur:
        cur.execute(f"select {', '.join(FROZEN)}, spec from research.trial where id = %s", (trial['id'],))
        row = cur.fetchone()
        spec = json.dumps(trial.get('spec', {}), sort_keys=True, default=str)
        if row is not None:
            diff = differences(dict(zip(FROZEN + ['spec'], row)), trial)
            if diff:
                raise RuntimeError(f"trial {trial['id']} is registered with other {diff}; register a new id")
            return False
        cols = [k for k in keys if k in trial]
        cur.execute(f"insert into research.trial ({', '.join(cols)}, spec) values ({', '.join(['%s'] * len(cols))}, %s)",
                    [trial[k] for k in cols] + [spec])
    conn.commit()
    return True


def update_power(conn, trial_id, planned_n, pilot_sd, mde, plausible_effect, status=None):
    with conn.cursor() as cur:
        cur.execute('update research.trial set planned_n = %s, pilot_sd = %s, mde = %s, plausible_effect = %s, '
                    'status = coalesce(%s, status) where id = %s and holdout_read_at is null',
                    (planned_n, pilot_sd, mde, plausible_effect, status, trial_id))
        if cur.rowcount != 1:
            raise RuntimeError(f'{trial_id}: power can only be set before the hold-out is read')
    conn.commit()


def open_holdout(conn, trial_id, force=False, reason=None):
    with conn.cursor() as cur:
        cur.execute('select holdout_from, holdout_to, holdout_read_at from research.trial where id = %s for update',
                    (trial_id,))
        row = cur.fetchone()
        if row is None:
            raise RuntimeError(f'{trial_id} is not registered')
        a, b, read_at = row
        check_holdout(read_at, force)
        if read_at is None:
            cur.execute('update research.trial set holdout_read_at = now() where id = %s', (trial_id,))
        else:
            cur.execute("update research.trial set spec = spec || jsonb_build_object('forced_reread_' || "
                        "to_char(now(), 'YYYYMMDDHH24MISS'), %s::text) where id = %s", (reason or 'no reason', trial_id))
        # the global hold-out guard (research.held_out_use) needs a research.run row for this read
        cur.execute("select array_agg(session_date order by session_date) from research.session_split "
                    "where split = 'HELD_OUT' and session_date between %s and %s", (a, b))
        days = cur.fetchone()[0] or []
        if days:
            cur.execute("insert into research.run (kind, status, finished_at, code_version, source, sessions, underlyings, "
                        "config, notes) values ('RESEARCH_HOLDOUT', 'DONE', now(), 'research-harness', 'bhavcopy+bars', "
                        "%s, %s, %s, %s) returning id",
                        (days, ['NIFTY', 'SENSEX'], json.dumps({'trial': trial_id}),
                         json.dumps({'holdout': [str(a), str(b)], 'forced': bool(force), 'reason': reason})))
            run_id = cur.fetchone()[0]
            cur.execute("insert into research.held_out_use (strategy_id, session_date, strategy_hash, run_id, used_at) "
                        "select %s, d, 'research.trial', %s, now() from unnest(%s::date[]) d "
                        "on conflict (strategy_id, session_date) do nothing", (trial_id, run_id, days))
    conn.commit()
    return a, b


def record_result(conn, trial_id, status, result):
    with conn.cursor() as cur:
        cur.execute('update research.trial set status = %s, result = %s where id = %s and result is null',
                    (status, json.dumps(result, default=str), trial_id))
        if cur.rowcount != 1:
            raise RuntimeError(f'{trial_id}: a verdict is recorded once')
    conn.commit()


def as_date(x):
    return x if isinstance(x, dt.date) else dt.date.fromisoformat(str(x))
