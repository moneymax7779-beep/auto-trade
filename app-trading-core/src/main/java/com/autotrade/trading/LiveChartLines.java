package com.autotrade.trading;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.autotrade.core.time.MarketTime;
import com.autotrade.execution.ChartLineStore;
import com.autotrade.execution.ChartLineStore.Leg;
import com.autotrade.execution.ChartLineStore.Line;
import com.autotrade.execution.ChartLines;
import com.autotrade.execution.ChartLines.Event;
import com.autotrade.oms.ManagedPosition;

/**
 * The live set's chart lines in one live session (plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L1): PAPER-1
 * and SIGNAL-1 each hold one, over the same day's {@code exec.chart_line} rows, and trade them on their own paper account
 * as strategy {@value ChartLineStore#STRATEGY} on the index ticks that cross the lines (rules in {@link ChartLines}, as the
 * replay's {@link ReplayChartOrders}). The owner's API writes the lines; every session reads them about once a second and
 * at once when the API pokes it ({@link #apply}).
 * <ul>
 *   <li>A session takes only a line it saw ARMED: a restarted session never enters a line fired before it started.</li>
 *   <li>Each session's outcome is its own leg row; the line is FIRED by the first session that enters and DONE once no
 *       leg holds a position.</li>
 *   <li>Exit now (the owner) is a flag on the line: each session sells what it holds at its next look.</li>
 * </ul>
 * Not thread-safe: {@link TradingSession} calls {@link #apply}, {@link #onIndexTick} and {@link #refresh} under its lock;
 * {@link #load} reads the database and is called outside it.
 */
final class LiveChartLines {

    private static final Logger log = LoggerFactory.getLogger(LiveChartLines.class);

    /** What the session lends the lines: its clock, prices, paper account and V35 switch. */
    interface Desk {

        Instant now();

        /** The session's latest index print, NaN before the first. */
        double spot(String underlying);

        /**
         * Buys the session's ATM for the line (and, on SIGNAL-1, publishes the entry to the followers); the position (null
         * when refused), the refusal, the published decision's key (null when none).
         */
        Bought buy(Line line);

        /** Sells the session's chart-line position in {@code underlying}. */
        void exit(String underlying, String reason);

        /**
         * The owner moved the stop line of a line this session holds (SIGNAL-1: a RESTOP decision moves the followers'
         * broker stops); the key published, null when none.
         */
        String restop(Line line, ManagedPosition position);

        /** True when the owner turned chart-line OFF (V35): no new entry, waiting lines are cancelled. */
        boolean switchedOff();
    }

    record Bought(ManagedPosition position, String refused, String decisionKey) {
    }

    /** A line this session watches: waiting for its entry (no position yet) or holding a position from it. */
    private static final class Watch {
        Line line;
        ManagedPosition position;
        String legStatus;            // null while waiting
        boolean selling;
        /** The stop line moved before this session's buy filled: published (RESTOP) once it fills. */
        boolean restopPending;

        Watch(Line line) {
            this.line = line;
        }
    }

    private final Desk desk;
    private final ChartLineStore store;
    private final String label;
    private final LocalDate day;
    private final Map<Long, Watch> watches = new LinkedHashMap<>();
    /**
     * Lines this session is done with (review 28 Nov 2026): a read that started before the drop and is applied after it
     * must not bring the line back (a refused session would otherwise watch, and buy, it again).
     */
    private final java.util.Set<Long> dropped = new java.util.HashSet<>();
    private volatile long sessionId;
    private volatile Instant lastLoad;
    /** The owner's tenant, whose chart-line STRATEGY kill (V46) stops the lines; null: none known. */
    private final Long ownerTenant;
    /** The engaged kill's reason as last read with the lines (outside the session lock), null when none. */
    private volatile String killed;

    /** D7: from this time the lines are checked on the synthetic K + C - P, not the index (frozen in the closing auction). */
    private final LocalTime syntheticFrom;

    LiveChartLines(Desk desk, ChartLineStore store, String label, LocalDate day) {
        this(desk, store, label, day, null, LocalTime.of(15, 15));
    }

    LiveChartLines(Desk desk, ChartLineStore store, String label, LocalDate day, Long ownerTenant) {
        this(desk, store, label, day, ownerTenant, LocalTime.of(15, 15));
    }

    LiveChartLines(Desk desk, ChartLineStore store, String label, LocalDate day, Long ownerTenant, LocalTime syntheticFrom) {
        this.desk = desk;
        this.store = store;
        this.label = label;
        this.day = day;
        this.ownerTenant = ownerTenant;
        this.syntheticFrom = syntheticFrom;
    }

    /** Why no line may enter now (V35 OFF, or the strategy's kill switch), null when they may. */
    private String stopped() {
        if (desk.switchedOff()) {
            return "chart-line is turned OFF by the owner";
        }
        String kill = killed;
        return kill == null ? null : "chart-line's kill switch is engaged: " + kill;
    }

    /** The session has its id: its earlier sessions' working legs are LOST, earlier days' lines closed. */
    void start(long sessionId) {
        this.sessionId = sessionId;
        try {
            store.closePastDays(day);
            int lost = store.startSession(label, sessionId);
            if (lost > 0) {
                log.warn("{}: {} chart-line leg(s) of an earlier session marked LOST (positions are not restored)", label,
                        lost);
            }
        } catch (RuntimeException e) {
            log.warn("{}: chart lines not tidied at start: {}", label, e.getMessage());
        }
    }

    /** The day's lines from the database (outside the session lock); null when the read failed. */
    List<Line> load() {
        if (sessionId == 0) {
            return null;
        }
        try {
            List<Line> lines = store.day(day);
            killed = store.strategyKill(ownerTenant, ChartLineStore.STRATEGY);
            lastLoad = Instant.now();
            return lines;
        } catch (RuntimeException e) {
            log.warn("{}: chart lines not read: {}", label, e.getMessage());
            return null;
        }
    }

    /** When the lines were last read (the API's "engine watching" check), null before the first. */
    Instant lastLoad() {
        return lastLoad;
    }

    /** Brings the watched lines up to the database's rows (moved lines, cancels, exit requests, OFF, expiry). */
    void apply(List<Line> rows) {
        if (rows == null) {
            return;
        }
        LocalTime time = clock();
        String off = stopped();
        for (Line row : rows) {
            if (dropped.contains(row.id())) {
                continue;
            }
            Watch w = watches.get(row.id());
            if (w != null && row.version() < w.line.version()) {
                continue;                 // review 28 Nov 2026: a read older than one already applied (a stale reload)
            }
            if (w == null) {
                if ("ARMED".equals(row.status())) {
                    watches.put(row.id(), w = new Watch(row));
                } else {
                    continue;                                 // fired, or ended, before this session saw it waiting
                }
            }
            boolean stopMoved = w.position != null && !w.selling && row.stop() != w.line.stop();
            w.line = row;
            if (stopMoved && row.exitRequestedAt() == null) {
                if (w.position.boughtQuantity() == 0) {
                    w.restopPending = true;      // review 28 Nov 2026: published once the buy fills, not lost
                } else {
                    restop(w);
                }
            }
            if (w.position == null) {
                if (!row.working()) {
                    drop(row.id());                  // cancelled, void, expired, or done by the other session
                } else if ("ARMED".equals(row.status()) && off != null) {
                    store.end(row.id(), "CANCELLED", off, label, Double.NaN);
                    drop(row.id());
                } else if ("ARMED".equals(row.status()) && time.isAfter(row.validUntil())) {
                    store.end(row.id(), "EXPIRED", "not triggered by " + row.validUntil(), label, Double.NaN);
                    drop(row.id());
                }
            } else if (row.exitRequestedAt() != null && !w.selling) {
                sell(w, "CHART_EXIT", desk.spot(row.underlying()), "");
            }
        }
        refresh();
    }

    private void restop(Watch w) {
        w.restopPending = false;
        String key = desk.restop(w.line, w.position);
        store.event(w.line.id(), "RESTOP", label, desk.spot(w.line.underlying()), "stop " + w.line.stop()
                + (key == null ? "" : " (published " + key + ")"));
    }

    private void drop(long id) {
        watches.remove(id);
        dropped.add(id);
    }

    /** Every watched line on {@code underlying} against this index print (until {@link #syntheticFrom}). */
    void onIndexTick(String underlying, double price) {
        LocalTime time = clock();
        if (!(price > 0) || !ChartLines.checked(time) || !time.isBefore(syntheticFrom)) {
            return;                // the pre-open auction's index (ChartLines#FIRST_CHECK); after 15:15 the frozen index
        }
        check(underlying, price, "");
    }

    /**
     * D7: from {@link #syntheticFrom} the lines are checked on the synthetic index K + C - P of the session's options (the
     * features' syntheticSpot: the index stops moving in the closing auction, the options do not). Entries cannot fire
     * then (valid until 15:05 at the latest): only the held positions' stop and target lines count.
     */
    void onSynthetic(String underlying, double synthetic) {
        if (!(synthetic > 0) || clock().isBefore(syntheticFrom)) {
            return;
        }
        check(underlying, synthetic, "synthetic K+C-P");
    }

    private void check(String underlying, double price, String reference) {
        for (Watch w : List.copyOf(watches.values())) {
            if (!w.line.underlying().equals(underlying)) {
                continue;
            }
            if (w.position == null) {
                waiting(w, price);
            } else if (!follow(w) && !w.selling) {
                Event event = ChartLines.onOpen(w.line.lines(), price);
                if (event == Event.STOP || event == Event.TARGET) {
                    sell(w, "CHART_" + event.name(), price, reference);
                }
            }
        }
    }

    /** Follows every held position between ticks (a square-off, kill switch, safety stop or the session's end). */
    void refresh() {
        for (Watch w : List.copyOf(watches.values())) {
            if (w.position != null) {
                follow(w);
            }
        }
    }

    /** The positions this session holds from lines, by line id (the API's view of the model's legs). */
    Map<Long, ManagedPosition> positions() {
        Map<Long, ManagedPosition> out = new LinkedHashMap<>();
        watches.forEach((id, w) -> {
            if (w.position != null) {
                out.put(id, w.position);
            }
        });
        return out;
    }

    String label() {
        return label;
    }

    private void waiting(Watch w, double price) {
        Line line = w.line;
        if (!line.working() || line.exitRequestedAt() != null) {
            drop(line.id());
            return;
        }
        if (clock().isAfter(line.validUntil())) {
            store.end(line.id(), "EXPIRED", "not triggered by " + line.validUntil(), label, price);
            drop(line.id());
            return;
        }
        Event event = ChartLines.onArmed(line.lines(), line.kind(), price);
        switch (event) {
            case VOID_CHASE -> {
                store.end(line.id(), "VOID", "the first tick past the entry was more than " + line.noChase()
                        + " pts beyond it, at the target, or already at the stop (not chased)", label, price);
                drop(line.id());
            }
            case ENTER -> enter(w, price);
            default -> { }
        }
    }

    private void enter(Watch w, double price) {
        Line line = w.line;
        String off = stopped();
        if (off != null) {
            store.end(line.id(), "CANCELLED", off, label, price);
            drop(line.id());
            return;
        }
        // review 28 Nov 2026: the line is FIRED and this session's leg TRIGGERED in one statement, before anything is
        // bought; refused when the owner ended it since the last read, Exit now was asked, or this session has a leg
        String claimed = store.claim(line.id(), sessionId, label, price);
        if (ChartLineStore.BLOCKED.equals(claimed)) {
            return;                        // another line of the index is in a trade (V62): this one keeps waiting
        }
        if (claimed == null) {
            drop(line.id());
            return;
        }
        Bought bought;
        try {
            bought = desk.buy(w.line);
        } catch (RuntimeException e) {             // never a TRIGGERED leg with nothing behind it (the line stuck FIRED)
            bought = new Bought(null, "the buy failed: " + e.getMessage(), null);
        }
        if (bought.position() == null) {
            store.leg(new Leg(line.id(), sessionId, label, "REFUSED", bought.refused(), null, null, null, null, null,
                    bought.decisionKey(), null));
            store.event(line.id(), "REFUSED", label, price, bought.refused());
            drop(line.id());
            return;
        }
        w.position = bought.position();
        w.legStatus = "TRIGGERED";
        store.leg(new Leg(line.id(), sessionId, label, "TRIGGERED", null, bought.position().contract().symbol(),
                bought.position().lots(), null, null, null, bought.decisionKey(), null));
        store.event(line.id(), "BUY_SENT", label, price, bought.position().lots() + " lot(s) "
                + bought.position().contract().symbol());
        follow(w);
    }

    /** Moves the leg on with its position; true when the position is gone (the watch is dropped). */
    private boolean follow(Watch w) {
        ManagedPosition p = w.position;
        if (!p.isLive()) {
            boolean filled = p.boughtQuantity() > 0;
            String status = filled ? "CLOSED" : "CANCELLED";
            store.leg(new Leg(w.line.id(), sessionId, label, status, filled ? null : "the buy did not fill", null, null,
                    filled ? p.averageCost() : null, p.exitReason(), filled ? p.net() : null, null, null));
            store.event(w.line.id(), filled ? "CLOSED" : "NOT_FILLED", label, desk.spot(w.line.underlying()),
                    (p.exitReason() == null ? "" : p.exitReason()) + (filled ? String.format(java.util.Locale.ROOT,
                            " net %.0f", p.net()) : ""));
            drop(w.line.id());
            return true;
        }
        if ("TRIGGERED".equals(w.legStatus) && p.quantity() > 0 && p.state() == ManagedPosition.State.OPEN) {
            w.legStatus = "OPEN";
            store.leg(new Leg(w.line.id(), sessionId, label, "OPEN", null, null, null, p.averageCost(), null, null, null,
                    null));
            store.event(w.line.id(), "FILLED", label, desk.spot(w.line.underlying()), p.quantity() + " @ "
                    + String.format(java.util.Locale.ROOT, "%.2f", p.averageCost()));
            try {                    // the bracket (29 Nov 2026): the first fill cancels the index's other waiting lines
                store.cancelSiblings(w.line.id(), label, desk.spot(w.line.underlying()));
            } catch (RuntimeException e) {   // never fatal: until cancelled they cannot fire (one FIRED line per index)
                log.warn("{}: other waiting lines of chart line #{} not cancelled: {}", label, w.line.id(), e.getMessage());
            }
        }
        if (w.restopPending && p.boughtQuantity() > 0 && !w.selling) {
            restop(w);
        }
        return false;
    }

    private void sell(Watch w, String reason, double price, String reference) {
        desk.exit(w.line.underlying(), reason);
        w.selling = true;
        w.legStatus = "EXITING";
        store.leg(new Leg(w.line.id(), sessionId, label, "EXITING", reason, null, null, null, null, null, null, null));
        store.event(w.line.id(), reason, label, price, reference);
        follow(w);                                            // a buy cancelled before any fill ends here at once
    }

    private LocalTime clock() {
        return desk.now().atZone(MarketTime.IST).toLocalTime();
    }

    /** For tests: the line ids watched now. */
    List<Long> watched() {
        return new ArrayList<>(watches.keySet());
    }
}
