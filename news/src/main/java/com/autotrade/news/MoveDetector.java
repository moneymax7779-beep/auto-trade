package com.autotrade.news;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Something just happened: the index future (or India VIX, or futures volume) moved more than it normally does at this
 * minute of the day. "Normally" is the 99th percentile of the same metric over the stored sessions, at minutes within
 * {@link #NEIGHBOURS} of this one (so the open's wide swings are judged against the open, lunch against lunch), with a
 * floor so a quiet history cannot make a small move look big. Fewer than {@link #MIN_DAYS} sessions: the floors x 1.5.
 * The detector says what moved and how much; it never says what happens next.
 */
public final class MoveDetector {

    /** One minute of an underlying: the future's last price, the contracts traded in the minute, India VIX (NaN: none). */
    public record Bar(LocalTime minute, double future, long volume, double vix) {
    }

    public enum Metric { RET1, RET5, VIX5, VOLUME }

    public enum Kind { PRICE, VIX, VOLUME }

    /**
     * What moved at {@code minute}. {@code window} is the change that fired (1 or 5 minutes; review 2 Dec 2026: the text
     * printed the 5-minute change even when the 1-minute one fired, sometimes with the opposite sign): {@code change} its
     * fraction, {@code points} its index points, {@code threshold} the usual at this minute; {@code future} the price now;
     * VIX before and now; volume as a multiple of this minute's median.
     */
    public record Move(Kind kind, LocalTime minute, int window, double change, double points, double threshold,
                       double future, double vixBefore, double vixNow, double vix5, double vix5Threshold, double volumeX) {
    }

    static final int NEIGHBOURS = 5;
    static final int MIN_DAYS = 5;
    static final double QUANTILE = 0.99;
    /** Floors: a 1-minute 0.12 %, a 5-minute 0.25 %, VIX 5-minute 4 %, volume 3x this minute's median. */
    static final Map<Metric, Double> FLOORS = Map.of(Metric.RET1, 0.0012, Metric.RET5, 0.0025, Metric.VIX5, 0.04,
            Metric.VOLUME, 0.0);

    /** Thresholds per metric and minute of day (built from past sessions' bars). */
    public static final class Baseline {

        private final Map<Metric, NavigableMap<LocalTime, Double>> thresholds;
        private final NavigableMap<LocalTime, Double> medianVolume;
        private final int days;

        private Baseline(Map<Metric, NavigableMap<LocalTime, Double>> thresholds, NavigableMap<LocalTime, Double> medianVolume,
                         int days) {
            this.thresholds = thresholds;
            this.medianVolume = medianVolume;
            this.days = days;
        }

        public int days() {
            return days;
        }

        /** The threshold of {@code metric} at {@code minute} (floor applied); the floor x 1.5 with too little history. */
        public double threshold(Metric metric, LocalTime minute) {
            double floor = FLOORS.get(metric);
            if (days < MIN_DAYS) {
                return metric == Metric.VOLUME ? Double.POSITIVE_INFINITY : floor * 1.5;
            }
            Map.Entry<LocalTime, Double> e = thresholds.get(metric).floorEntry(minute);
            double q = e == null ? Double.NaN : e.getValue();
            if (metric == Metric.VOLUME) {
                Map.Entry<LocalTime, Double> m = medianVolume.floorEntry(minute);
                double three = m == null ? Double.POSITIVE_INFINITY : 3 * m.getValue();
                return Double.isNaN(q) ? three : Math.max(q, three);
            }
            return Double.isNaN(q) ? floor * 1.5 : Math.max(q, floor);
        }

        /** The median contracts a minute traded at {@code minute} over the history (NaN: not known). */
        public double medianVolume(LocalTime minute) {
            Map.Entry<LocalTime, Double> m = days < MIN_DAYS ? null : medianVolume.floorEntry(minute);
            return m == null ? Double.NaN : m.getValue();
        }

        public static Baseline of(List<List<Bar>> sessions) {
            Map<Metric, TreeMap<LocalTime, List<Double>>> samples = new java.util.EnumMap<>(Metric.class);
            for (Metric m : Metric.values()) {
                samples.put(m, new TreeMap<>());
            }
            int days = 0;
            for (List<Bar> day : sessions) {
                Series s = new Series(day);
                if (s.size() < 30) {
                    continue;
                }
                days++;
                for (Bar b : day) {
                    for (Metric m : Metric.values()) {
                        double v = s.metric(m, b.minute());
                        if (!Double.isNaN(v)) {
                            for (int d = -NEIGHBOURS; d <= NEIGHBOURS; d++) {
                                samples.get(m).computeIfAbsent(b.minute().plusMinutes(d), k -> new ArrayList<>()).add(v);
                            }
                        }
                    }
                }
            }
            Map<Metric, NavigableMap<LocalTime, Double>> thresholds = new java.util.EnumMap<>(Metric.class);
            NavigableMap<LocalTime, Double> medianVolume = new TreeMap<>();
            for (Metric m : Metric.values()) {
                NavigableMap<LocalTime, Double> t = new TreeMap<>();
                samples.get(m).forEach((minute, values) -> {
                    if (values.size() >= 20) {
                        t.put(minute, quantile(values, QUANTILE));
                        if (m == Metric.VOLUME) {
                            medianVolume.put(minute, quantile(values, 0.5));
                        }
                    }
                });
                thresholds.put(m, t);
            }
            return new Baseline(thresholds, medianVolume, days);
        }
    }

    /** A session's bars by minute, with the metrics. */
    static final class Series {

        private final NavigableMap<LocalTime, Bar> bars = new TreeMap<>();

        Series(List<Bar> day) {
            for (Bar b : day) {
                if (b.future() > 0) {
                    bars.put(b.minute(), b);
                }
            }
        }

        int size() {
            return bars.size();
        }

        /** The metric's absolute value at {@code minute} (NaN when the bars it needs are missing). */
        double metric(Metric metric, LocalTime minute) {
            Bar now = bars.get(minute);
            if (now == null) {
                return Double.NaN;
            }
            return switch (metric) {
                case RET1 -> Math.abs(change(now, 1));
                case RET5 -> Math.abs(change(now, 5));
                case VIX5 -> Math.abs(vixChange(now));
                case VOLUME -> now.volume() > 0 ? now.volume() : Double.NaN;
            };
        }

        double change(Bar now, int minutes) {
            Map.Entry<LocalTime, Bar> before = bars.floorEntry(now.minute().minusMinutes(minutes));
            if (before == null || before.getKey().isBefore(now.minute().minusMinutes(minutes + 2))) {
                return Double.NaN;                                // a gap in the data: not a move
            }
            return now.future() / before.getValue().future() - 1;
        }

        Bar before(Bar now, int minutes) {
            Map.Entry<LocalTime, Bar> b = bars.floorEntry(now.minute().minusMinutes(minutes));
            return b == null ? null : b.getValue();
        }

        double vixChange(Bar now) {
            Map.Entry<LocalTime, Bar> before = bars.floorEntry(now.minute().minusMinutes(5));
            if (before == null || !(now.vix() > 0) || !(before.getValue().vix() > 0)
                    || before.getKey().isBefore(now.minute().minusMinutes(7))) {
                return Double.NaN;
            }
            return now.vix() / before.getValue().vix() - 1;
        }

        Bar last() {
            return bars.isEmpty() ? null : bars.lastEntry().getValue();
        }
    }

    private MoveDetector() {
    }

    /**
     * Today's bars up to the last complete minute: a move at that minute, if any (price first, then VIX, volume).
     * {@code withVix}: India VIX is market-wide, so only one underlying judges it (review 2 Dec 2026: one VIX spike gave
     * a NIFTY and a SENSEX alert).
     */
    public static Optional<Move> evaluate(List<Bar> today, Baseline baseline, boolean withVix) {
        Series s = new Series(today);
        Bar now = s.last();
        if (now == null || now.minute().isBefore(LocalTime.of(9, 20))) {
            return Optional.empty();                              // the first five minutes have no 5-minute change
        }
        LocalTime m = now.minute();
        double ret1 = s.change(now, 1), ret5 = s.change(now, 5), vix5 = s.vixChange(now);
        double t1 = baseline.threshold(Metric.RET1, m), t5 = baseline.threshold(Metric.RET5, m);
        double tv = baseline.threshold(Metric.VIX5, m), tvol = baseline.threshold(Metric.VOLUME, m);
        double median = baseline.medianVolume(m);
        double volumeX = median > 0 ? now.volume() / median : Double.NaN;
        Kind kind = null;
        int window = 5;
        if (Math.abs(ret5) > t5) {
            kind = Kind.PRICE;
        } else if (Math.abs(ret1) > t1) {
            kind = Kind.PRICE;
            window = 1;
        } else if (withVix && Math.abs(vix5) > tv) {
            kind = Kind.VIX;
        } else if (now.volume() > tvol && Math.abs(ret5) >= 0.5 * t5) {
            kind = Kind.VOLUME;
        }
        if (kind == null) {
            return Optional.empty();
        }
        double change = window == 1 ? ret1 : ret5;
        Bar from = s.before(now, window);
        Bar vixFrom = s.before(now, 5);
        return Optional.of(new Move(kind, m, window, change, from == null ? Double.NaN : now.future() - from.future(),
                window == 1 ? t1 : t5, now.future(), vixFrom == null ? Double.NaN : vixFrom.vix(), now.vix(), vix5, tv,
                volumeX));
    }

    static double quantile(List<Double> values, double q) {
        double[] v = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
        if (v.length == 0) {
            return Double.NaN;
        }
        double pos = q * (v.length - 1);
        int lo = (int) Math.floor(pos), hi = (int) Math.ceil(pos);
        return v[lo] + (v[hi] - v[lo]) * (pos - lo);
    }

    /** Test helper: thresholds as text. */
    static String describe(Baseline b, LocalTime m) {
        return Arrays.stream(Metric.values()).map(x -> x + "=" + b.threshold(x, m)).toList().toString();
    }
}
