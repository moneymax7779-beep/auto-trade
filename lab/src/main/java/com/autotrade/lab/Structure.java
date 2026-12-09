package com.autotrade.lab;

import com.autotrade.core.event.OptionTick.OptionType;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One position of one arm: 1–4 option legs and/or futures legs, opened and closed together at executable prices (buy at
 * the ask, sell at the bid). Prices are per unit; rupees = points × lot × lots.
 */
public final class Structure {

    /** Evidence label of the arm (design §0). */
    public enum Label { CANDIDATE, COMPARISON, RESEARCH_FAILED }

    /** Where a structure is counted (design §1). VIRTUAL: computed only (arm paused or the pool refused). */
    public enum Book { PAPER_SELL, PAPER_FUT, SHADOW_LAB, VIRTUAL }

    public enum Kind { OPTION, FUTURE }

    public static final Duration MAX_QUOTE_AGE = Duration.ofSeconds(120);

    /** One leg. sign +1 long, −1 short. strike/type only for options. */
    public static final class Leg {
        public final Kind kind;
        public final LocalDate expiry;
        public final int strike;
        public final OptionType type;
        public final int sign;
        double entryPx = Double.NaN;
        double exitPx = Double.NaN;
        double entryCost;
        double exitCost;
        boolean hedge;                                    // an A3 hedge: kept out of the credit the exits compare with

        public Leg(Kind kind, LocalDate expiry, int strike, OptionType type, int sign) {
            this.kind = kind;
            this.expiry = expiry;
            this.strike = strike;
            this.type = type;
            this.sign = sign;
        }

        public static Leg option(LocalDate expiry, int strike, OptionType type, int sign) {
            return new Leg(Kind.OPTION, expiry, strike, type, sign);
        }

        public static Leg future(LocalDate expiry, int sign) {
            return new Leg(Kind.FUTURE, expiry, 0, null, sign);
        }

        public double entryPx() {
            return entryPx;
        }

        public double exitPx() {
            return exitPx;
        }

        /** Marks this leg as an A3 delta hedge (its premium is not part of the credit the stop and target use). */
        public Leg asHedge() {
            hedge = true;
            return this;
        }

        public boolean hedge() {
            return hedge;
        }

        public boolean open() {
            return !Double.isNaN(entryPx) && Double.isNaN(exitPx);
        }

        MarketState.Quote quote(MarketState.Und u) {
            if (kind == Kind.FUTURE) {                    // only this contract's book, never the next one's
                return expiry.equals(u.futExpiry) ? u.fut : null;
            }
            return u.option(expiry, strike, type);
        }

        @Override
        public String toString() {
            return (sign > 0 ? "+" : "-") + (kind == Kind.FUTURE ? "FUT" : strike + "" + type);
        }
    }

    long id;
    public final String arm;
    public final Label label;
    Book book;
    public final String und;
    public final LocalDate expiry;
    public final int lot;
    public final int lots;
    final List<Leg> legs = new ArrayList<>();
    Instant openedAt;
    Instant closedAt;
    String reason;
    String bookReason;
    Long parentId;
    final List<String> adjustments = new ArrayList<>();
    final Map<String, Object> meta = new LinkedHashMap<>();
    double maxLossPts = Double.NaN;            // options: the structure's loss at expiry in the worst case, per unit

    public Structure(String arm, Label label, String und, LocalDate expiry, int lot, int lots) {
        this.arm = arm;
        this.label = label;
        this.und = und;
        this.expiry = expiry;
        this.lot = lot;
        this.lots = lots;
    }

    public long id() {
        return id;
    }

    public Book book() {
        return book;
    }

    public List<Leg> legs() {
        return legs;
    }

    public Instant openedAt() {
        return openedAt;
    }

    public Instant closedAt() {
        return closedAt;
    }

    public String reason() {
        return reason;
    }

    public Map<String, Object> meta() {
        return meta;
    }

    public List<String> adjustments() {
        return adjustments;
    }

    public boolean isOpen() {
        return openedAt != null && closedAt == null;
    }

    public double qty() {
        return (double) lot * lots;
    }

    /** Entry credit per unit (option legs: sold premium minus bought premium; negative = debit). */
    public double creditPts() {
        double c = 0;
        for (Leg l : legs) {
            if (l.kind == Kind.OPTION) {
                c += -l.sign * l.entryPx;
            }
        }
        return c;
    }

    /**
     * The credit the stop and take-profit compare against: the open option legs' entry credit plus what closed option
     * legs (an adjustment) realised. Equal to {@link #creditPts()} until a leg is rolled. A3 hedge legs are left out
     * (audit D-06, 9 Dec 2026): a hedge's debit is not a smaller credit, it is its own position, valued in
     * {@link #optionPnlPts}.
     */
    public double creditForExits() {
        double c = 0;
        for (Leg l : legs) {
            if (l.kind != Kind.OPTION || l.hedge) {
                continue;
            }
            c += l.open() ? -l.sign * l.entryPx : l.sign * (l.exitPx - l.entryPx);
        }
        return c;
    }

    /** Points per unit to close the option legs now (shorts at the ask, longs at the bid); NaN if a quote is missing or stale. */
    public double optionValueToClose(MarketState.Und u, Instant now) {
        double v = 0;
        for (Leg l : legs) {
            if (l.kind != Kind.OPTION || !l.open()) {
                continue;
            }
            MarketState.Quote q = fresh(l.quote(u), now);
            if (q == null) {
                return Double.NaN;
            }
            v += l.sign > 0 ? -q.bid() : q.ask();
        }
        return v;
    }

    /**
     * Profit per unit of all option legs, hedges included, if they closed now: realised on closed legs, the executable
     * price (or its estimate, {@link #closePx}) on open ones. Without a hedge this is {@code creditForExits() −
     * optionValueToClose()}, so "value ≥ m × credit" is the same rule as "profit ≤ −(m − 1) × credit". NaN when not
     * markable.
     */
    public double optionPnlPts(MarketState.Und u, Instant now) {
        if (!marketLive(u, now)) {
            return Double.NaN;
        }
        double p = 0;
        for (Leg l : legs) {
            if (l.kind != Kind.OPTION) {
                continue;
            }
            if (!l.open()) {
                p += l.sign * (l.exitPx - l.entryPx);
                continue;
            }
            double px = closePx(l, u, now);
            if (Double.isNaN(px)) {
                return Double.NaN;
            }
            p += l.sign * (px - l.entryPx);
        }
        return p;
    }

    /**
     * Open profit in rupees if everything closed now at executable prices (estimates for option legs without a fresh
     * quote, {@link #closePx}), before exit costs; NaN if not markable: no fresh option quote at all (the market is not
     * live for this structure, e.g. before the session's first tick) or a futures leg without a fresh quote.
     */
    public double openPnl(MarketState.Und u, Instant now) {
        if (!marketLive(u, now)) {
            return Double.NaN;
        }
        double p = 0;
        for (Leg l : legs) {
            if (!l.open()) {
                p += l.sign * (l.exitPx - l.entryPx) * qty();
                continue;
            }
            double px = closePx(l, u, now);
            if (Double.isNaN(px)) {
                return Double.NaN;
            }
            p += l.sign * (px - l.entryPx) * qty();
        }
        return p;
    }

    /**
     * The price an open leg closes at now: the bid (long) or ask (short) when fresh. Without a fresh quote (the
     * capture's ±20-strike band follows the index, so a far wing drops out exactly when the market runs; audit D-03,
     * 9 Dec 2026) an option leg is estimated so that exits are never blind:
     * <ul>
     *   <li>long: its intrinsic value on the index (≥ 0) — a lower bound of what it sells for, so the structure looks
     *       no better than it is;</li>
     *   <li>short: the larger of its intrinsic value and its last ask seen this session — an estimate.</li>
     * </ul>
     * Futures legs are never estimated. NaN when nothing can be said (no index price).
     */
    double closePx(Leg l, MarketState.Und u, Instant now) {
        MarketState.Quote q = fresh(l.quote(u), now);
        if (q != null) {
            return l.sign > 0 ? q.bid() : q.ask();
        }
        if (l.kind != Kind.OPTION || Double.isNaN(u.spot())) {
            return Double.NaN;
        }
        double intr = intrinsic(l, u.spot());
        if (l.sign > 0) {
            return intr;
        }
        MarketState.Quote stale = l.quote(u);
        return stale == null ? intr : Math.max(intr, stale.ask());
    }

    /** True when this leg has no fresh quote and is an out-of-the-money long option (worth ≈ 0: may be left at 0). */
    boolean unquotedOtmLong(Leg l, MarketState.Und u, Instant now) {
        return l.open() && l.kind == Kind.OPTION && l.sign > 0 && fresh(l.quote(u), now) == null
                && !Double.isNaN(u.spot()) && intrinsic(l, u.spot()) == 0;
    }

    static double intrinsic(Leg l, double spot) {
        return Math.max(0, l.type == OptionType.CE ? spot - l.strike : l.strike - spot);
    }

    /** At least one open option leg has a fresh quote (estimates are used only while the market is live for it). */
    private boolean marketLive(MarketState.Und u, Instant now) {
        boolean anyOption = false;
        for (Leg l : legs) {
            if (l.open() && l.kind == Kind.OPTION) {
                anyOption = true;
                if (fresh(l.quote(u), now) != null) {
                    return true;
                }
            }
        }
        if (anyOption) {
            return false;
        }
        for (Leg l : legs) {                               // a futures-only structure: its own fresh quote decides
            if (l.open() && fresh(l.quote(u), now) == null) {
                return false;
            }
        }
        return true;
    }

    public double costs() {
        double c = 0;
        for (Leg l : legs) {
            c += l.entryCost + l.exitCost;
        }
        return c;
    }

    public double gross() {
        double g = 0;
        for (Leg l : legs) {
            if (!Double.isNaN(l.exitPx)) {
                g += l.sign * (l.exitPx - l.entryPx) * qty();
            }
        }
        return g;
    }

    public double net() {
        return gross() - costs();
    }

    /** Net position delta in units (options: the feed's delta; futures: 1). NaN when a delta is missing. */
    public double delta(MarketState.Und u) {
        double d = 0;
        for (Leg l : legs) {
            if (!l.open()) {
                continue;
            }
            if (l.kind == Kind.FUTURE) {
                d += l.sign * qty();
                continue;
            }
            MarketState.Quote q = l.quote(u);
            if (q == null || q.delta() == null) {
                return Double.NaN;
            }
            d += l.sign * q.delta() * qty();
        }
        return d;
    }

    static MarketState.Quote fresh(MarketState.Quote q, Instant now) {
        if (q == null) {
            return null;
        }
        return Duration.between(q.at(), now).compareTo(MAX_QUOTE_AGE) > 0 ? null : q;
    }
}
