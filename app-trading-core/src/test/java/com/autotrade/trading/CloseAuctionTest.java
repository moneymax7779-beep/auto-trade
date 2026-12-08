package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;

/** The closing-auction lines: the options' synthetic index and the auction's indicative index, from per-bucket inputs. */
class CloseAuctionTest {

    private static final CloseAuctionController.Window AUG = CloseAuctionController.Window.CAS_AUG_2026;
    private static final int B = AUG.buckets(), FREEZE = AUG.freezeBucket();

    private static double[] filled(double v) {
        double[] a = new double[B];
        Arrays.fill(a, v);
        return a;
    }

    @Test
    void theSyntheticIsTheForwardLessItsPremiumOverTheIndexBefore1515() {
        double[] index = filled(Double.NaN), forward = filled(Double.NaN);
        for (int b = 0; b < FREEZE; b++) {
            index[b] = 24_500;
            forward[b] = 24_500 + (b % 2 == 0 ? 6 : 4);                     // premium 4-6, median 5
        }
        for (int b = FREEZE; b < B; b++) {
            index[b] = 24_500;                                              // frozen
            forward[b] = 24_525;                                            // the options moved on
        }
        Map<String, Object> out = CloseAuctionController.build(AUG, index, forward, 24_500, Map.of(), Map.of(), Map.of());
        assertThat(out.get("basis")).isEqualTo(5.0);
        @SuppressWarnings("unchecked") List<List<Object>> s = (List<List<Object>>) out.get("series");
        assertThat(s.getFirst().getFirst()).isEqualTo("15:10:00");          // shown from 15:10
        List<Object> last = s.getLast();
        assertThat(last.get(1)).isEqualTo(24_520.0);
        assertThat(last.get(2)).isNull();                                    // no auction data: no indicative line
    }

    @Test
    void theIndicativeMovesThe1515IndexByEachWeightedStocksAuctionPriceCarriedUntilItChanges() {
        Map<String, Double> w = Map.of("A", 60.0, "B", 40.0, "C", 5.0);     // C has no price before 15:15: left out
        Map<String, Double> p0 = Map.of("A", 100.0, "B", 200.0);
        double[] a = filled(Double.NaN), b = filled(Double.NaN);
        int at = FREEZE + 20;                                                // 15:20
        a[at] = 101;                                                         // A +1 %
        b[at + 4] = 196;                                                     // B −2 % a minute later
        Map<String, Object> out = CloseAuctionController.build(AUG, filled(Double.NaN), filled(Double.NaN), 24_000, w, p0,
                Map.of("A", a, "B", b));
        @SuppressWarnings("unchecked") List<List<Object>> s = (List<List<Object>>) out.get("series");
        List<Object> first = s.getFirst(), later = s.get(4), end = s.getLast();
        assertThat(first.getFirst()).isEqualTo("15:20:00");
        assertThat((Double) first.get(2)).isCloseTo(24_000 * (0.6 * 1.01 + 0.4), within(0.01));   // B not in the auction yet
        assertThat(first.get(3)).isEqualTo(60.0);                            // 60 % of the weight priced
        assertThat((Double) later.get(2)).isCloseTo(24_000 * (0.6 * 1.01 + 0.4 * 0.98), within(0.01));
        assertThat(end.get(2)).isEqualTo(later.get(2));                      // carried to the end
        assertThat(out.get("weightsCovered")).isEqualTo(100.0);
    }

    @Test
    void theForwardIsTheMedianOverStrikesQuotedOnBothSides() {
        Map<Double, double[]> calls = new TreeMap<>(), puts = new TreeMap<>();
        calls.put(24_400.0, filled(Double.NaN));
        puts.put(24_400.0, filled(Double.NaN));
        calls.put(24_500.0, filled(Double.NaN));
        puts.put(24_500.0, filled(Double.NaN));
        calls.get(24_400.0)[0] = 160;
        puts.get(24_400.0)[0] = 50;                                          // 24,510
        calls.get(24_500.0)[0] = 100;
        puts.get(24_500.0)[1] = 86;                                          // the put quotes a bucket later
        double[] f = CloseAuctionController.forward(B, calls, puts);
        assertThat(f[0]).isEqualTo(24_510.0);                                // one strike on both sides yet
        assertThat(f[1]).isEqualTo((24_510.0 + 24_514.0) / 2);               // the call mid carried forward
    }

    @Test
    void nearestStrikesAndWeightKeys() {
        assertThat(CloseAuctionController.nearest(List.of(24_300.0, 24_350.0, 24_400.0, 24_450.0, 24_500.0, 24_550.0, 24_600.0),
                24_472.0, 2)).containsExactly(24_350.0, 24_400.0, 24_450.0, 24_500.0, 24_550.0);
        Map<String, Double> sensex = Map.of("532174", 11.4);
        assertThat(CloseAuctionController.key(sensex, "ICICIBANK", 2_000_532_174L)).isEqualTo("532174");
        assertThat(CloseAuctionController.key(Map.of("ICICIBANK", 9.0), "ICICIBANK", 4963L)).isEqualTo("ICICIBANK");
        // a BSE row with the same trading symbol never counts for an NSE index
        assertThat(CloseAuctionController.key(Map.of("RELIANCE", 8.0), "RELIANCE", 2_000_500_325L)).isNull();
        assertThat(CloseAuctionController.key(sensex, "TCS", 11_536L)).isNull();
    }

    private static ThresholdConfig exchange(String version) {
        return ThresholdConfig.load(Path.of("..", "config", "exchange", "nse-bse-sessions." + version + ".yaml"));
    }

    @Test
    void theAugust2026WindowIsTheV3FilesAndKeepsTheOldTimes() {
        CloseAuctionController.Window v3 = CloseAuctionController.Window.of(exchange("v3"));
        assertThat(v3).isEqualTo(AUG);
        assertThat(v3.from()).isEqualTo(LocalTime.of(15, 5));
        assertThat(v3.showFrom()).isEqualTo(LocalTime.of(15, 10));
        assertThat(v3.refFrom()).isEqualTo(LocalTime.of(15, 0));
        assertThat(v3.buckets()).isEqualTo(102);                             // 15:05-15:30:30, as before 7 Dec
        assertThat(v3.freezeBucket()).isEqualTo(40);
        assertThat(v3.expiringClose()).isNull();                            // expiring options traded through the auction
        LocalDate expiryDay = LocalDate.of(2026, 11, 24);
        assertThat(v3.options(expiryDay, List.of(expiryDay, LocalDate.of(2026, 12, 1))))
                .isEqualTo(new CloseAuctionController.Options(expiryDay, v3.until()));
    }

    @Test
    void onACas2ExpiryDayTheSyntheticReadsTheNextExpiryIfCapturedElseTheExpiringOneTo1530() {
        CloseAuctionController.Window v4 = CloseAuctionController.Window.of(exchange("v4"));
        LocalDate tue = LocalDate.of(2026, 12, 8), next = LocalDate.of(2026, 12, 15), mon = LocalDate.of(2026, 12, 7);
        assertThat(v4.options(tue, List.of(tue, next))).isEqualTo(new CloseAuctionController.Options(next, v4.until()));
        // the own capture subscribes only the nearest expiry: on 8 Dec it held the expiring contract alone
        assertThat(v4.options(tue, List.of(tue))).isEqualTo(new CloseAuctionController.Options(tue, LocalTime.of(15, 30)));
        assertThat(v4.options(mon, List.of(tue))).isEqualTo(new CloseAuctionController.Options(tue, v4.until()));   // not its expiry day
        assertThat(v4.options(tue, List.of())).isNull();
    }

    @Test
    void fromCas2TheWindowMovesTo1530And1540AndTheSyntheticUsesTheNextExpiry() {
        CloseAuctionController.Window v4 = CloseAuctionController.Window.of(exchange("v4"));
        assertThat(v4.freeze()).isEqualTo(LocalTime.of(15, 30));
        assertThat(v4.from()).isEqualTo(LocalTime.of(15, 20));
        assertThat(v4.showFrom()).isEqualTo(LocalTime.of(15, 25));
        assertThat(v4.refFrom()).isEqualTo(LocalTime.of(15, 15));           // the CAS reference VWAP window starts here
        assertThat(v4.closeFrom()).isEqualTo(LocalTime.of(15, 38));         // random close 15:38-15:40
        assertThat(v4.until()).isEqualTo(LocalTime.of(15, 40, 30));
        assertThat(v4.buckets()).isEqualTo(82);
        assertThat(v4.expiringClose()).isEqualTo(LocalTime.of(15, 30));    // expiring index options stop at 15:30
        assertThat(v4.time(v4.showBucket())).isEqualTo("15:25:00");
        assertThat(v4.toJson()).containsEntry("freeze", "15:30:00").containsEntry("until", "15:40:30");

        double[] index = new double[v4.buckets()], forward = new double[v4.buckets()];
        Arrays.fill(index, 26_000);
        Arrays.fill(forward, 26_010);
        @SuppressWarnings("unchecked") List<List<Object>> s = (List<List<Object>>) CloseAuctionController
                .build(v4, index, forward, 26_000, Map.of(), Map.of(), Map.of()).get("series");
        assertThat(s.getFirst().getFirst()).isEqualTo("15:25:00");
        assertThat(s.getLast().getFirst()).isEqualTo("15:40:15");
    }
}
