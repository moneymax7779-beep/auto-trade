package com.autotrade.lab;

import com.autotrade.core.event.MarketEvent;
import com.autotrade.core.event.OptionTick.OptionType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The PAPER strategy lab (Phase 3 design, 9 Dec 2026). Consumes the session feed on its own thread, evaluates every arm
 * once a minute (09:16–15:30), fills legs at the bid/ask of the captured book, settles expiring options at intrinsic on
 * the exchange's final settlement price ({@link Lab#settlementFrom}; a structure waits as SETTLEMENT_PENDING until that
 * price is known), and applies the arm and pool guards. It never sends an order to any broker.
 */
public final class LabEngine implements Consumer<MarketEvent> {

    private static final Logger log = LoggerFactory.getLogger(LabEngine.class);
    static final LocalTime FIRST = LocalTime.of(9, 16);
    static final LocalTime LAST = LocalTime.of(15, 30);
    static final LocalTime DAY_END = LocalTime.of(15, 31);
    /** CAS 2.0 (SEBI, effective 7 Dec 2026): from this expiry the settlement is the index from its constituents'
     *  15:00–15:30 VWAP, published by the exchange; before it, the official closing price. */
    public static final LocalDate CAS2 = LocalDate.of(2026, 12, 7);

    private final MarketState state = new MarketState();
    private final LabCalendar calendar;
    private final List<Arm> arms;
    private final Map<String, Arm> armById = new LinkedHashMap<>();
    private final Map<String, ArmGuard> guards;
    private final PoolGuard pool;
    private final LabSink sink;
    private final Function<LocalDate, Double> fiiOi;
    private final java.util.Set<String> deferredLogged = new java.util.HashSet<>();
    /** (underlying, expiry) → the exchange's final settlement price, or null while it is not known. */
    private java.util.function.BiFunction<String, LocalDate, Double> settlementSource = (u, d) -> null;
    private final double perTradeCap;
    private final List<Structure> open = new ArrayList<>();
    private final Ctx ctx = new Ctx();
    private final DefenceMonitor defence;

    private LocalDate session;
    private LocalTime minute;
    private Instant now;
    private boolean dayEnded = true;
    private boolean endOfDay;
    private boolean dirty;

    public LabEngine(LabCalendar calendar, List<Arm> arms, Map<String, ArmGuard> guards, PoolGuard pool, LabSink sink,
                     Function<LocalDate, Double> fiiOi, boolean restore) {
        this.calendar = calendar;
        this.arms = arms;
        this.guards = guards;
        this.pool = pool;
        this.sink = sink;
        this.fiiOi = fiiOi == null ? d -> null : fiiOi;
        this.perTradeCap = pool.perTradeMaxLoss;
        this.defence = new DefenceMonitor(sink, pool.capital, null);
        arms.forEach(a -> armById.put(a.id(), a));
        if (restore) {
            open.addAll(sink.openStructures());
            pool.restore(sink.loadState("pool"));
            for (Arm a : arms) {
                a.restore(sink.loadState("mem:" + a.id()));
                ArmGuard g = guards.get(a.id());
                if (g != null) {
                    g.restore(sink.loadState("guard:" + a.id()));
                }
            }
            log.info("lab restored: {} open structures, {} arms", open.size(), arms.size());
        }
    }

    public List<Structure> open() {
        return open;
    }

    public MarketState state() {
        return state;
    }

    /** The defence monitor (VIRTUAL: records risk and alerts; blocks account entries only when enforcing). */
    public DefenceMonitor defence() {
        return defence;
    }

    @Override
    public void accept(MarketEvent e) {
        Instant t = MarketState.time(e);
        if (t == null) {
            return;
        }
        LocalDate d = MarketState.istDate(t);
        if (session == null || d.isAfter(session)) {
            if (session != null && !dayEnded) {
                endDay();
            }
            startDay(d, t);
        } else if (d.isBefore(session)) {
            return;
        }
        LocalTime lt = MarketState.ist(t).truncatedTo(ChronoUnit.MINUTES);
        if (!dayEnded && !lt.isBefore(DAY_END)) {
            now = t;
            endDay();
            return;
        }
        if (!dayEnded && !lt.isBefore(FIRST) && !lt.isAfter(LAST) && (minute == null || lt.isAfter(minute))) {
            now = t;
            minute = lt;
            runMinute();
        }
        if (!dayEnded) {
            state.accept(e);
            now = t;
        }
    }

    /**
     * The feed ended. {@code dayOver}: the session is over (a replay's last day). Live, the feed also ends on a restart
     * or a stop mid-day: then nothing is settled or closed (a restart restores the open structures); the day is ended
     * only when the clock has passed 15:30.
     */
    public void finish(boolean dayOver) {
        if (session != null && !dayEnded && (dayOver || (minute != null && !minute.isBefore(LAST)))) {
            endDay();
        } else if (session != null) {
            saveStates();
        }
        sink.flush();
        sink.runEnded(session);
    }

    public void settlementSource(java.util.function.BiFunction<String, LocalDate, Double> source) {
        settlementSource = source == null ? (u, d) -> null : source;
    }

    /** Replay: the stream ended with its session. */
    public void finish() {
        finish(true);
    }

    private void startDay(LocalDate d, Instant t) {
        now = t;
        // expiries not settled yet: the lab missed the expiry day, ended it before the official price was known, or the
        // CAS 2.0 settlement price was recorded since (lab-fsp); without a price they keep waiting, never guessed
        for (Structure s : new ArrayList<>(open)) {
            if (s.legs.stream().anyMatch(l -> l.open() && l.kind == Structure.Kind.OPTION && l.expiry.isBefore(d))) {
                trySettle(s);
            }
        }
        refreshPoolMarks();                                   // a settlement above moved its P&L into realised
        applyUnpauseRequests(t);
        session = d;
        now = t;
        minute = null;
        dayEnded = false;
        endOfDay = false;
        state.newSession(d);
        deferredLogged.clear();
        pool.newDay(d);
    }

    static boolean account(Structure s) {
        return s.book == Structure.Book.PAPER_SELL || s.book == Structure.Book.PAPER_FUT;
    }

    /** Open mark net of entry costs; without a fresh quote, the structure's last mark (never silently 0). */
    private double mark(Structure s) {
        double p = s.openPnl(state.und(s.und), now);
        if (!Double.isNaN(p)) {
            s.meta.put("lastMark", Math.round((p - entryCosts(s)) * 100) / 100.0);
            return p - entryCosts(s);
        }
        Object last = s.meta.get("lastMark");
        return last instanceof Number n ? n.doubleValue() : -entryCosts(s);
    }

    /** Account open marks by engine: {SELL, FUT}. */
    private double[] accountMarks() {
        double openSell = 0, openFut = 0;
        for (Structure s : open) {
            if (account(s)) {
                double m = mark(s);
                if (s.book == Structure.Book.PAPER_SELL) {
                    openSell += m;
                } else {
                    openFut += m;
                }
            }
        }
        return new double[]{openSell, openFut};
    }

    private void refreshPoolMarks() {
        double[] m = accountMarks();
        pool.marks(m[0], m[1]);
    }

    /** lab-unpause requests (written by the CLI) take effect here, at the next session start, never mid-day. */
    private void applyUnpauseRequests(Instant t) {
        for (Map.Entry<String, ArmGuard> e : guards.entrySet()) {
            if (!e.getValue().paused()) {
                continue;
            }
            Map<String, Object> req = sink.loadState("unpause:" + e.getKey());
            if (req == null || req.isEmpty() || Boolean.TRUE.equals(req.get("done"))) {
                continue;
            }
            String was = e.getValue().reason();
            e.getValue().unpause();
            Map<String, Object> done = new LinkedHashMap<>(req);
            done.put("done", true);
            sink.saveState("unpause:" + e.getKey(), done);
            sink.saveState("guard:" + e.getKey(), e.getValue().state());
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("was", String.valueOf(was));
            d.put("requested", String.valueOf(req.get("requested")));
            sink.event(t, e.getKey(), "-", "ARM_UNPAUSED", d);
        }
    }

    private void runMinute() {
        double[] marks = accountMarks();
        String scope = pool.check(marks[0], marks[1]);
        if (scope != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("scope", scope);
            d.put("state", pool.state());
            sink.event(now, "POOL", "-", "POOL_KILL", d);
            dirty = true;
        }
        for (Structure s : new ArrayList<>(open)) {           // every minute until flat (a stale quote defers a close)
            if (account(s) && !pending(s) && pool.mustBeFlat(PoolGuard.engine(s))) {
                ctx.close(s, "POOL_KILL");
            }
        }
        for (Arm a : arms) {
            for (String u : a.underlyings()) {
                try {
                    a.onMinute(ctx, u);
                } catch (RuntimeException ex) {
                    log.warn("lab arm {} {} failed at {}: {}", a.id(), u, minute, ex.toString());
                    sink.event(now, a.id(), u, "ARM_ERROR", Map.of("error", String.valueOf(ex)));
                }
            }
        }
        List<Structure> watched = new ArrayList<>();
        for (Structure s : open) {
            if (!pending(s)) {
                watched.add(s);
            }
        }
        try {                                                 // after the arms: their registered exits come first
            defence.onMinute(now, session, minute, watched, state, LabEngine::account);
        } catch (RuntimeException ex) {
            log.warn("lab defence monitor failed at {}: {}", minute, ex.toString());
            sink.event(now, "DEFENCE", "-", "DEFENCE_ERROR", Map.of("error", String.valueOf(ex)));
        }
        if (dirty) {                                          // a restart mid-day must not re-enter a cycle or lose a close
            saveStates();
            dirty = false;
        }
    }

    private void saveStates() {
        for (Arm a : arms) {
            sink.saveState("mem:" + a.id(), a.memory());
            ArmGuard g = guards.get(a.id());
            if (g != null) {
                sink.saveState("guard:" + a.id(), g.state());
            }
        }
        sink.saveState("pool", pool.state());
        sink.flush();
    }

    private static double entryCosts(Structure s) {
        double c = 0;
        for (Structure.Leg l : s.legs) {
            c += l.entryCost;
        }
        return c;
    }

    private void endDay() {
        endOfDay = true;
        for (Structure s : new ArrayList<>(open)) {
            MarketState.Und u = state.und(s.und);
            boolean expiring = s.legs.stream().anyMatch(l -> l.open() && l.kind == Structure.Kind.OPTION
                    && l.expiry.equals(session));
            if (expiring) {
                trySettle(s);                                 // or SETTLEMENT_PENDING until the official price is known
            } else if (!armSelling(s) && !Boolean.TRUE.equals(s.meta.get("overnight"))) {
                ctx.close(s, "DAY_END");
            } else {
                settleExpiringFutures(s, u);
            }
        }
        refreshPoolMarks();                                   // after the day's closes and settlements
        for (Structure s : open) {
            // persists each structure's closing mark (meta.lastMark): a live lab restarts as a new engine with no
            // quotes, and its pool's day start must use these marks, not −entry costs (audit D-05, 9 Dec 2026)
            sink.updated(s);
        }
        for (Arm a : arms) {
            for (String u : a.underlyings()) {
                try {
                    a.onDayEnd(ctx, u);
                } catch (RuntimeException ex) {
                    sink.event(now, a.id(), u, "ARM_ERROR", Map.of("error", String.valueOf(ex)));
                }
            }
        }
        saveStates();
        dirty = false;
        sink.flush();
        dayEnded = true;
    }

    /** A futures hedge whose own contract expires today (before its options): closed at the index settlement. */
    private void settleExpiringFutures(Structure s, MarketState.Und u) {
        for (Structure.Leg l : s.legs) {
            if (l.open() && l.kind == Structure.Kind.FUTURE && !l.expiry.isAfter(session)) {
                Double official = null;
                try {
                    official = settlementSource.apply(s.und, l.expiry);
                } catch (RuntimeException ex) {
                    log.warn("lab settlement lookup {} {} failed: {}", s.und, l.expiry, ex.toString());
                }
                double sp = official != null ? official : u.spot();     // the last index price only as a flagged stand-in
                if (Double.isNaN(sp)) {
                    continue;
                }
                if (official == null) {
                    s.meta.put("futureSettlementApprox", true);
                }
                l.exitPx = sp;
                l.exitCost = 0;
                s.adjustments.add(now + " FUTURE_EXPIRY close " + l + "@" + sp);
                sink.updated(s);
                sink.event(now, s.arm, s.und, "ADJUST", Map.of("id", s.id, "adjustment", "FUTURE_EXPIRY",
                        "leg", "close " + l + "@" + sp));
            }
        }
        if (s.legs.stream().noneMatch(Structure.Leg::open)) {
            finishClose(s, "FUTURE_EXPIRY");                  // a futures-only structure: nothing left open
        }
    }

    private boolean armSelling(Structure s) {
        Arm a = armById.get(s.arm);
        return a == null || a.selling();
    }

    /**
     * Settles an expired option structure at intrinsic on the official settlement price ({@link Lab#settlementFrom}, or
     * a price set by hand for this structure with lab-settle). Without one it stays open as SETTLEMENT_PENDING (logged
     * once): its loss is fixed, so it takes no arm or pool slot ({@link #pending}), and it is retried at every session
     * start. Returns true when settled.
     */
    private boolean trySettle(Structure s) {
        Double sp = null;
        String how;
        if (s.meta.get("settlementManual") instanceof Number n) {
            sp = n.doubleValue();
            how = "set by hand (lab-settle)";
        } else {
            try {
                sp = settlementSource.apply(s.und, s.expiry);
            } catch (RuntimeException ex) {
                log.warn("lab settlement lookup {} {} failed: {}", s.und, s.expiry, ex.toString());
            }
            how = s.expiry.isBefore(CAS2) ? "official close (own capture)" : "exchange final settlement price";
        }
        if (sp == null || !(sp > 0)) {
            if (!Boolean.TRUE.equals(s.meta.get("settlementPending"))) {
                s.meta.put("settlementPending", true);
                sink.updated(s);
                sink.event(now, s.arm, s.und, "SETTLEMENT_PENDING", Map.of("id", s.id, "expiry", s.expiry.toString(),
                        "why", s.expiry.isBefore(CAS2)
                                ? "no official close in the capture yet (read from a print at 15:35 or later)"
                                : "CAS 2.0: record the exchange's final settlement price with --mode=lab-fsp --und="
                                        + s.und + " --expiry=" + s.expiry + " --price=<FSP>"));
                dirty = true;
            }
            return false;
        }
        for (Structure.Leg l : s.legs) {
            if (!l.open()) {
                continue;
            }
            if (l.kind == Structure.Kind.OPTION) {
                double intr = Structure.intrinsic(l, sp);
                l.exitPx = intr;
                l.exitCost = l.sign > 0 && intr > 0 ? LabCosts.exercise(intr, s.qty()) : 0;
            } else {
                l.exitPx = sp;                                // a futures leg settles on the same index price
                l.exitCost = 0;
            }
        }
        s.meta.remove("settlementPending");
        s.meta.put("settlement", Math.round(sp * 100) / 100.0);
        s.meta.put("settlementSource", how);
        finishClose(s, "EXPIRY");
        return true;
    }

    /** An expired structure waiting for its settlement price: no stop, no slot, no pool kill can act on it. */
    boolean pending(Structure s) {
        if (Boolean.TRUE.equals(s.meta.get("settlementPending"))) {
            return true;
        }
        return session != null && s.legs.stream().anyMatch(l -> l.open() && l.kind == Structure.Kind.OPTION
                && l.expiry.isBefore(session));
    }

    /** Max loss and margin of an adjusted option structure, on its open legs (the pool's margin reads these). */
    private void reprice(Structure s) {
        List<Structure.Leg> openOpts = new ArrayList<>();
        for (Structure.Leg l : s.legs) {
            if (l.open() && l.kind == Structure.Kind.OPTION) {
                openOpts.add(l);
            }
        }
        if (openOpts.isEmpty()) {
            return;
        }
        double ml = maxLossPts(openOpts);
        if (Double.isInfinite(ml)) {
            return;                                           // cannot happen: addLeg/closeLeg refuse a naked short
        }
        double maxLossRs = ml * s.qty() + entryCosts(s) * 2;
        s.maxLossPts = ml;
        s.meta.put("maxLossRs", Math.round(maxLossRs));
        s.meta.put("marginRs", Math.round(1.5 * maxLossRs));
    }

    /**
     * True when an open short option has no open long option of the same type to cover it (a naked short call or put).
     * Prohibited everywhere, shadow books included (master prompt).
     */
    static boolean nakedShort(List<Structure.Leg> legs) {
        int ce = 0, pe = 0;
        for (Structure.Leg l : legs) {
            if (l.kind == Structure.Kind.OPTION && (l.open() || Double.isNaN(l.entryPx))) {
                if (l.type == OptionType.CE) {
                    ce += l.sign;
                } else {
                    pe += l.sign;
                }
            }
        }
        return ce < 0 || pe < 0;
    }

    /** Worst loss per unit at expiry of the option legs; +inf if unbounded (naked). */
    static double maxLossPts(List<Structure.Leg> legs) {
        TreeSet<Double> pts = new TreeSet<>();
        pts.add(0.0);
        double hi = 0;
        for (Structure.Leg l : legs) {
            if (l.kind == Structure.Kind.OPTION) {
                pts.add((double) l.strike);
                hi = Math.max(hi, l.strike);
            }
        }
        double worst = Double.POSITIVE_INFINITY;
        for (double sp : pts) {
            worst = Math.min(worst, payoff(legs, sp));
        }
        double far = payoff(legs, hi * 10 + 1);
        if (far < payoff(legs, hi) - 1e-9) {
            return Double.POSITIVE_INFINITY;
        }
        return Math.max(0, -worst);
    }

    private static double payoff(List<Structure.Leg> legs, double sp) {
        double p = 0;
        for (Structure.Leg l : legs) {
            if (l.kind != Structure.Kind.OPTION) {
                continue;
            }
            double intr = Math.max(0, l.type == OptionType.CE ? sp - l.strike : l.strike - sp);
            p += l.sign * (intr - (Double.isNaN(l.entryPx) ? 0 : l.entryPx));
        }
        return p;
    }

    private boolean fillClose(Structure s, Structure.Leg l, MarketState.Und u, boolean allowStale) {
        MarketState.Quote q = allowStale ? l.quote(u) : Structure.fresh(l.quote(u), now);
        if (q == null) {
            return false;
        }
        double px = l.sign > 0 ? q.bid() : q.ask();
        l.exitPx = px;
        boolean sell = l.sign > 0;
        l.exitCost = l.kind == Structure.Kind.OPTION ? LabCosts.option(s.und, px, s.qty(), sell)
                : LabCosts.future(s.und, px, s.qty(), sell);
        return true;
    }

    private void finishClose(Structure s, String reason) {
        s.closedAt = now;
        s.reason = reason;
        dirty = true;
        open.remove(s);
        defence.forget(s);
        sink.updated(s);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", s.id);
        d.put("reason", reason);
        d.put("book", s.book.name());
        d.put("gross", Math.round(s.gross()));
        d.put("costs", Math.round(s.costs()));
        d.put("net", Math.round(s.net()));
        sink.event(now, s.arm, s.und, "CLOSE", d);
        ArmGuard g = guards.get(s.arm);
        if (g != null) {
            String why = g.onClosed(s.net());
            if (why != null) {
                sink.event(now, s.arm, s.und, "ARM_PAUSED", Map.of("reason", why));
                log.warn("lab arm {} PAUSED: {}", s.arm, why);
            }
        }
        if (s.book == Structure.Book.PAPER_SELL || s.book == Structure.Book.PAPER_FUT) {
            pool.onClosed(s);
        }
    }

    private final class Ctx implements LabContext {

        @Override
        public Instant now() {
            return now;
        }

        @Override
        public LocalTime time() {
            return minute;
        }

        @Override
        public LocalDate session() {
            return session;
        }

        @Override
        public MarketState.Und und(String name) {
            return state.und(name);
        }

        @Override
        public LabCalendar calendar() {
            return calendar;
        }

        @Override
        public List<Structure> openStructures(String arm, String und) {
            List<Structure> out = new ArrayList<>();
            for (Structure s : open) {
                if (s.arm.equals(arm) && s.und.equals(und) && !pending(s)) {
                    out.add(s);
                }
            }
            return out;
        }

        @Override
        public boolean open(Structure s) {
            MarketState.Und u = state.und(s.und);
            for (Structure.Leg l : s.legs) {
                MarketState.Quote q = Structure.fresh(l.quote(u), now);
                if (q == null) {
                    sink.event(now, s.arm, s.und, "OPEN_REFUSED", Map.of("why", "no fresh quote for " + l));
                    return false;
                }
                l.entryPx = l.sign > 0 ? q.ask() : q.bid();
                boolean sell = l.sign < 0;
                l.entryCost = l.kind == Structure.Kind.OPTION ? LabCosts.option(s.und, l.entryPx, s.qty(), sell)
                        : LabCosts.future(s.und, l.entryPx, s.qty(), sell);
            }
            boolean hasOptions = s.legs.stream().anyMatch(l -> l.kind == Structure.Kind.OPTION);
            double maxLossRs;
            double marginRs;
            if (hasOptions) {
                double ml = maxLossPts(s.legs);
                if (Double.isInfinite(ml) || nakedShort(s.legs)) {
                    s.legs.forEach(l -> {
                        l.entryPx = Double.NaN;
                        l.entryCost = 0;
                    });
                    sink.event(now, s.arm, s.und, "OPEN_REFUSED", Map.of("why", "unbounded loss (naked short): prohibited"));
                    return false;
                }
                s.maxLossPts = ml;
                maxLossRs = ml * s.qty() + entryCosts(s) * 2;
                marginRs = 1.5 * maxLossRs;
            } else {
                Object stop = s.meta.get("stopPts");
                double stopPts = stop instanceof Number n ? n.doubleValue() : Double.POSITIVE_INFINITY;
                maxLossRs = stopPts * s.qty() + entryCosts(s) * 2;
                MarketState.Quote f = u.fut;
                marginRs = 0.12 * (f == null ? 0 : f.ltp()) * s.qty();
            }
            s.meta.put("maxLossRs", Math.round(maxLossRs));
            s.meta.put("marginRs", Math.round(marginRs));
            Arm a = armById.get(s.arm);
            ArmGuard g = guards.get(s.arm);
            String wouldBlock = null;
            if (s.label != Structure.Label.CANDIDATE) {
                // COMPARISON and RESEARCH_FAILED arms are measured virtually: on the pool they would take the §1a
                // structure slots (max 3) and crowd out the candidate they are compared with (lab-replay 9 Dec: the
                // candidate reached the account in 5 of 8 cycles)
                s.book = Structure.Book.SHADOW_LAB;
            } else if (g != null && g.paused()) {
                s.book = Structure.Book.VIRTUAL;
                s.bookReason = "arm paused: " + g.reason();
            } else {
                s.book = a != null && !a.selling() ? Structure.Book.PAPER_FUT : Structure.Book.PAPER_SELL;
                List<Structure> account = new ArrayList<>();
                double openPnl = 0;
                for (Structure o : open) {
                    if (account(o)) {
                        openPnl += mark(o);                   // same marks as the minute check (last mark, net of costs)
                        if (!pending(o)) {
                            account.add(o);                   // an expired fly awaiting its price takes no slot or margin
                        }
                    }
                }
                String refuse = pool.refuse(s, maxLossRs, marginRs, account, openPnl);
                String block = refuse == null ? defence.blockReason(s.und, now) : null;
                if (refuse != null) {
                    s.book = Structure.Book.VIRTUAL;
                    s.bookReason = refuse;
                } else if (block != null && defence.enforcing()) {
                    s.book = Structure.Book.VIRTUAL;      // measured, but kept off the account (defence §1)
                    s.bookReason = "defence: " + block;
                } else if (block != null) {
                    wouldBlock = block;
                }
            }
            s.openedAt = now;
            s.id = sink.opened(s);
            dirty = true;
            open.add(s);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("id", s.id);
            d.put("legs", s.legs.stream().map(l -> l + "@" + l.entryPx).toList());
            d.put("credit", Math.round(s.creditPts() * 100) / 100.0);
            d.put("maxLossRs", s.meta.get("maxLossRs"));
            d.put("book", s.book.name());
            if (s.bookReason != null) {
                d.put("bookReason", s.bookReason);
            }
            sink.event(now, s.arm, s.und, "OPEN", d);
            if (wouldBlock != null) {
                sink.event(now, s.arm, s.und, "DEFENCE_WOULD_BLOCK", Map.of("id", s.id, "why", wouldBlock));
            }
            return true;
        }

        @Override
        public boolean close(Structure s, String reason) {
            MarketState.Und u = state.und(s.und);
            List<Structure.Leg> leftAtZero = new ArrayList<>();
            for (Structure.Leg l : s.legs) {
                if (l.open() && Structure.fresh(l.quote(u), now) == null && !(endOfDay && l.quote(u) != null)
                        && s.unquotedOtmLong(l, u, now)) {
                    // a far wing the capture band lost: out of the money, so worth about 0; left at 0 (we give up its
                    // last few paise) instead of blocking the stop (audit D-03, 9 Dec 2026). Never a short: no naked leg
                    leftAtZero.add(l);
                    continue;
                }
                if (l.open() && Structure.fresh(l.quote(u), now) == null && !(endOfDay && l.quote(u) != null)) {
                    // retried every minute; logged once a day per structure and reason (a wing outside the capture
                    // band can defer a close all day: 1,405 identical events in the 9 Dec replay)
                    if (deferredLogged.add(s.id + "|" + reason + "|" + session)) {
                        sink.event(now, s.arm, s.und, "CLOSE_DEFERRED", Map.of("why", "no fresh quote for " + l,
                                "reason", reason, "note", "retried every minute, logged once a day"));
                    }
                    return false;
                }
            }
            for (Structure.Leg l : s.legs) {
                if (!l.open()) {
                    continue;
                }
                if (leftAtZero.contains(l)) {
                    l.exitPx = 0;
                    l.exitCost = 0;
                    s.adjustments.add(now + " " + reason + " left " + l + " at 0 (no quote, out of the money)");
                    sink.event(now, s.arm, s.und, "LEG_LEFT_AT_ZERO", Map.of("id", s.id, "leg", l.toString(),
                            "reason", reason));
                } else {
                    fillClose(s, l, u, endOfDay);
                }
            }
            finishClose(s, reason);
            return true;
        }

        @Override
        public boolean addLeg(Structure s, Structure.Leg l, String adjustment) {
            MarketState.Quote q = Structure.fresh(l.quote(state.und(s.und)), now);
            if (q == null) {
                sink.event(now, s.arm, s.und, "ADJUST_REFUSED", Map.of("adjustment", adjustment, "why", "no quote for " + l));
                return false;
            }
            if (l.kind == Structure.Kind.FUTURE && s.legs.stream().anyMatch(o -> o.kind == Structure.Kind.OPTION)) {
                // a futures leg on an option structure makes one side's loss unbounded (a short future above a
                // fly): the master prompt's defined-risk rule; A3 hedges with a long option instead
                sink.event(now, s.arm, s.und, "ADJUST_REFUSED", Map.of("adjustment", adjustment,
                        "why", "a futures leg would make the structure's loss unbounded: prohibited"));
                return false;
            }
            if (l.kind == Structure.Kind.OPTION) {
                List<Structure.Leg> after = new ArrayList<>();
                for (Structure.Leg o : s.legs) {
                    if (o.open() && o.kind == Structure.Kind.OPTION) {
                        after.add(o);
                    }
                }
                after.add(l);
                if (nakedShort(after)) {
                    sink.event(now, s.arm, s.und, "ADJUST_REFUSED", Map.of("adjustment", adjustment,
                            "why", "would leave an unbounded (naked) short: prohibited"));
                    return false;
                }
            }
            l.entryPx = l.sign > 0 ? q.ask() : q.bid();
            boolean sell = l.sign < 0;
            l.entryCost = l.kind == Structure.Kind.OPTION ? LabCosts.option(s.und, l.entryPx, s.qty(), sell)
                    : LabCosts.future(s.und, l.entryPx, s.qty(), sell);
            s.legs.add(l);
            s.adjustments.add(now + " " + adjustment + " add " + l + "@" + l.entryPx);
            reprice(s);
            sink.updated(s);
            sink.event(now, s.arm, s.und, "ADJUST", Map.of("id", s.id, "adjustment", adjustment, "leg", l + "@" + l.entryPx));
            return true;
        }

        @Override
        public boolean closeLeg(Structure s, Structure.Leg l, String adjustment) {
            if (l.kind == Structure.Kind.OPTION && l.sign > 0) {
                List<Structure.Leg> after = new ArrayList<>();
                for (Structure.Leg o : s.legs) {
                    if (o != l && o.open() && o.kind == Structure.Kind.OPTION) {
                        after.add(o);
                    }
                }
                if (nakedShort(after)) {
                    sink.event(now, s.arm, s.und, "ADJUST_REFUSED", Map.of("adjustment", adjustment,
                            "why", "closing " + l + " would leave an unbounded (naked) short: prohibited"));
                    return false;
                }
            }
            if (!fillClose(s, l, state.und(s.und), false)) {
                sink.event(now, s.arm, s.und, "ADJUST_REFUSED", Map.of("adjustment", adjustment, "why", "no quote for " + l));
                return false;
            }
            s.adjustments.add(now + " " + adjustment + " close " + l + "@" + l.exitPx);
            reprice(s);
            sink.updated(s);
            sink.event(now, s.arm, s.und, "ADJUST", Map.of("id", s.id, "adjustment", adjustment, "leg", "close " + l + "@" + l.exitPx));
            return true;
        }

        @Override
        public void event(String arm, String und, String kind, Map<String, Object> detail) {
            sink.event(now, arm, und, kind, detail);
        }

        @Override
        public Double fiiNetChange(LocalDate day) {
            return fiiOi.apply(day);
        }

        @Override
        public double perTradeCap() {
            return perTradeCap;
        }
    }
}
