-- RESTOP (plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L2, section 5): when the owner drags the stop line of
-- a fired chart line, the signal source publishes a RESTOP decision; each follower holding that strategy's position moves
-- its resting broker stop to the new premium stop (stop_pct of its own entry price): the broker's modify where it can,
-- else cancel and place again (BrokerVenue.protect). A follower holding nothing skips it. No entry, no exit.
alter table exec.signal_decision drop constraint signal_decision_action_check;
alter table exec.signal_decision add constraint signal_decision_action_check
    check (action in ('ENTER', 'ADD', 'EXIT', 'RESTOP'));
alter table exec.trade_intent drop constraint trade_intent_action_check;
alter table exec.trade_intent add constraint trade_intent_action_check
    check (action in ('ENTER', 'ADD', 'EXIT', 'RESTOP'));
