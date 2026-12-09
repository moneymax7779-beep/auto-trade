package com.autotrade.lab;

import com.autotrade.core.event.FutureTick;
import com.autotrade.core.event.IndexTick;
import com.autotrade.core.event.MarketEvent;
import com.autotrade.core.event.OptionTick;
import com.autotrade.core.time.MarketTime;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * The lab's view of the market, built only from the session feed: index spot, the nearest future's top of book, and
 * every captured option's top of book (nearest expiry, the capture's strike band). Quotes before 09:15 IST are ignored
 * (pre-open quotes in the capture are crossed). A quote is usable only when bid > 0 and ask >= bid.
 */
public final class MarketState {

    public static final LocalTime OPEN = LocalTime.of(9, 15);

    /** Top of book. {@code delta} is the feed's own greek (Upstox), when sent. */
    public record Quote(double bid, double ask, double ltp, Double oi, Double delta, Instant at) {
        public double mid() {
            return (bid + ask) / 2;
        }
    }

    public record OptKey(LocalDate expiry, int strike, OptionTick.OptionType type) {
    }

    /** The captured depth of one option (up to 5 levels a side, best first) and the feed's own IV, for the defence
     *  monitor's liquidation value and liquidity checks. Prices and quantities are as sent (quantity in units). */
    public record Book(double[] bidPx, long[] bidQty, double[] askPx, long[] askQty, Double brokerIv, Instant at) {
        public long bidQty1() {
            return bidQty.length == 0 ? 0 : bidQty[0];
        }

        public long askQty1() {
            return askQty.length == 0 ? 0 : askQty[0];
        }
    }

    /** One underlying. */
    public static final class Und {
        public final String name;
        double spot = Double.NaN;
        Instant spotAt;
        Double prevClose;
        Integer lot;
        LocalDate futExpiry;
        Quote fut;
        Double futVwap;
        Double futOi;
        final Map<OptKey, Quote> opts = new HashMap<>();
        final Map<OptKey, Book> books = new HashMap<>();
        final NavigableMap<LocalTime, Double> spotMinute = new TreeMap<>();
        final NavigableMap<LocalTime, Double> futMinute = new TreeMap<>();

        Und(String name) {
            this.name = name;
        }

        public double spot() {
            return spot;
        }

        public Instant spotAt() {
            return spotAt;
        }

        public Double prevClose() {
            return prevClose;
        }

        public Integer lot() {
            return lot;
        }

        public Quote fut() {
            return fut;
        }

        public LocalDate futExpiry() {
            return futExpiry;
        }

        public Double futVwap() {
            return futVwap;
        }

        public Double futOi() {
            return futOi;
        }

        public Quote option(LocalDate expiry, int strike, OptionTick.OptionType type) {
            return opts.get(new OptKey(expiry, strike, type));
        }

        public Map<OptKey, Quote> options() {
            return opts;
        }

        public Book book(LocalDate expiry, int strike, OptionTick.OptionType type) {
            return books.get(new OptKey(expiry, strike, type));
        }

        /** Last index price of each minute (IST minute start). */
        public NavigableMap<LocalTime, Double> spotMinutes() {
            return spotMinute;
        }

        /** Last futures trade price of each minute. */
        public NavigableMap<LocalTime, Double> futMinutes() {
            return futMinute;
        }

        /** The nearest option expiry on or after {@code day} in the captured chain, or null. */
        public LocalDate nearestExpiry(LocalDate day) {
            LocalDate best = null;
            for (OptKey k : opts.keySet()) {
                if (!k.expiry().isBefore(day) && (best == null || k.expiry().isBefore(best))) {
                    best = k.expiry();
                }
            }
            return best;
        }
    }

    private final Map<String, Und> unds = new HashMap<>();
    private LocalDate session;

    public Und und(String name) {
        return unds.computeIfAbsent(name, Und::new);
    }

    public LocalDate session() {
        return session;
    }

    /** Underlyings seen so far. */
    public java.util.Set<String> underlyings() {
        return unds.keySet();
    }

    /** A new trading day: quotes and minute series start empty; lot sizes are kept. */
    public void newSession(LocalDate day) {
        session = day;
        for (Und u : unds.values()) {
            u.spot = Double.NaN;
            u.spotAt = null;
            u.fut = null;
            u.futExpiry = null;                               // the nearest future rolls at its expiry
            u.futVwap = null;
            u.futOi = null;
            u.opts.clear();
            u.books.clear();
            u.spotMinute.clear();
            u.futMinute.clear();
        }
    }

    /** The platform's clock for an event: when it was received (features act only on receivedAt). */
    public static Instant time(MarketEvent e) {
        return e.receivedAt();
    }

    public static LocalTime ist(Instant t) {
        return t.atZone(MarketTime.IST).toLocalTime();
    }

    public static LocalDate istDate(Instant t) {
        return t.atZone(MarketTime.IST).toLocalDate();
    }

    public void accept(MarketEvent e) {
        Instant t = time(e);
        if (t == null) {
            return;
        }
        LocalTime clock = ist(t);
        if (clock.isBefore(OPEN)) {
            return;
        }
        LocalTime minute = clock.truncatedTo(ChronoUnit.MINUTES);
        switch (e) {
            case IndexTick i -> {
                Und u = und(i.underlying());
                if (i.price() > 0) {
                    u.spot = i.price();
                    u.spotAt = t;
                    u.spotMinute.put(minute, i.price());
                }
                if (i.previousClose() != null && i.previousClose() > 0) {
                    u.prevClose = i.previousClose();
                }
            }
            case FutureTick f -> {
                Und u = und(f.underlying());
                if (f.expiry() == null || (session != null && f.expiry().isBefore(session))
                        || (u.futExpiry != null && f.expiry().isAfter(u.futExpiry))) {
                    return;                                   // keep the nearest live future only
                }
                if (u.futExpiry != null && f.expiry().isBefore(u.futExpiry)) {
                    u.fut = null;                             // a nearer contract appeared: start its book afresh
                    u.futMinute.clear();
                }
                u.futExpiry = f.expiry();
                if (f.price() > 0) {
                    u.futMinute.put(minute, f.price());
                }
                u.futVwap = f.sessionVwap();
                u.futOi = f.openInterest();
                if (!f.bids().isEmpty() && !f.asks().isEmpty()) {
                    double b = f.bids().price(0), a = f.asks().price(0);
                    if (b > 0 && a >= b) {
                        u.fut = new Quote(b, a, f.price(), f.openInterest(), 1.0, t);
                    }
                }
            }
            case OptionTick o -> {
                Und u = und(o.underlying());
                if (o.lotSize() != null && o.lotSize() > 0) {
                    u.lot = o.lotSize();
                }
                if (o.bids().isEmpty() || o.asks().isEmpty()) {
                    return;
                }
                double b = o.bids().price(0), a = o.asks().price(0);
                if (b > 0 && a >= b) {
                    OptKey key = new OptKey(o.expiry(), (int) Math.round(o.strike()), o.optionType());
                    u.opts.put(key, new Quote(b, a, o.lastPrice(), o.openInterest(), delta(o), t));
                    Double iv = o.impliedVolatility();
                    u.books.put(key, new Book(o.bids().prices(), o.bids().quantities(), o.asks().prices(),
                            o.asks().quantities(), iv == null || iv <= 0 || !o.analyticsComplete() ? null : iv, t));
                }
            }
            default -> {
            }
        }
    }

    /** The feed's delta; a 0.0 without complete analytics is the proto default for "not sent", kept as missing. */
    static Double delta(com.autotrade.core.event.OptionTick o) {
        Double d = o.delta();
        return d == null || (d == 0.0 && !o.analyticsComplete()) ? null : d;
    }
}
