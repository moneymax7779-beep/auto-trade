package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

/** A kept chart day reads back as the same day: the same series, so the page cannot tell it from a fresh read. */
class ChartDayEncodingTest {

    private static double[] steps(double... v) {
        double[] a = new double[OiTapeController.STEPS];
        Arrays.fill(a, Double.NaN);
        System.arraycopy(v, 0, a, 0, v.length);
        return a;
    }

    @Test
    void anOiTapeDayReadsBackWithTheSameSeriesAndSeeds() {
        OiTapeController.Day d = new OiTapeController.Day(LocalDate.of(2026, 10, 27), LocalDate.of(2026, 10, 27));
        d.steps = 3;
        d.futExpiry = "2026-10-27";
        d.spot[0] = 22_705.6; d.spot[2] = 22_712.0;
        d.futPx[0] = 22_760.0; d.futOi[0] = 18_400_000;
        d.seedCalls.put(22_700.0, 1_000.0);
        d.seedPuts.put(22_700.0, 2_000.0);
        d.calls.put(22_700.0, steps(1_100, Double.NaN, 1_300));
        d.puts.put(22_700.0, steps(Double.NaN, 1_900, Double.NaN));
        d.calls.put(22_750.0, steps(500, 650, 700));
        d.complete = true;

        OiTapeController.Day back = OiTapeController.decode(OiTapeController.encode(d));

        assertThat(back.complete).isTrue();
        assertThat(back.date).isEqualTo(d.date);
        assertThat(back.expiry).isEqualTo(d.expiry);
        assertThat(back.futExpiry).isEqualTo("2026-10-27");
        assertThat(back.steps).isEqualTo(3);
        assertThat(back.seedCalls).isEqualTo(d.seedCalls);
        assertThat(back.seedPuts).isEqualTo(d.seedPuts);
        assertThat(back.calls.keySet()).isEqualTo(d.calls.keySet());
        assertThat(back.calls.get(22_750.0)).containsExactly(d.calls.get(22_750.0));
        assertThat(OiTapeController.series(back, back.strikeStep(), 5)).isEqualTo(OiTapeController.series(d, d.strikeStep(), 5));
    }

    @Test
    void aPcrDayReadsBackWithTheSameSeries() {
        PcrController.Day d = new PcrController.Day(LocalDate.of(2026, 10, 27), Instant.EPOCH);
        d.contracts = 64;
        d.series.add(List.of("09:15", 0.812, 41_000_000L, 50_500_000L));
        d.series.add(List.of("09:16", 0.83, 42_000_000L, 50_600_000L));
        d.complete = true;

        PcrController.Day back = PcrController.decode(PcrController.encode(d));

        assertThat(back.complete).isTrue();
        assertThat(back.expiry).isEqualTo(d.expiry);
        assertThat(back.contracts).isEqualTo(64);
        assertThat(back.series).isEqualTo(d.series);
    }

    /**
     * A day kept before the arrays ran to 15:41 (750 steps to 15:30, format 2) still reads: its values in place, the
     * steps after them empty, read up to where it stopped.
     */
    @Test
    void anOiTapeDayKeptWith750StepsReadsIntoTheLongerArrays() {
        int old = 750;
        byte[] payload = ChartDb.encode(out -> {
            out.writeInt(2);                                             // format
            out.writeLong(LocalDate.of(2026, 12, 7).toEpochDay());
            out.writeLong(LocalDate.of(2026, 12, 8).toEpochDay());
            out.writeBoolean(false);
            out.writeInt(old);                                           // steps read: to 15:30
            for (int a = 0; a < 3; a++) {                                // spot, futures price, futures OI
                out.writeInt(old);
                for (int i = 0; i < old; i++) {
                    out.writeDouble(a == 0 ? 25_800 + i : Double.NaN);
                }
            }
            out.writeInt(1);                                             // calls: one strike
            out.writeDouble(25_800);
            out.writeInt(old);
            for (int i = 0; i < old; i++) {
                out.writeDouble(1_000 + i);
            }
            out.writeInt(0);                                             // puts
            out.writeInt(0);                                             // seeds
            out.writeInt(0);
            out.writeInt(1);                                             // call prices: one strike
            out.writeDouble(25_800);
            for (int i = 0; i < old; i++) {
                out.writeFloat(50f);
            }
            for (int side = 0; side < 5; side++) {
                out.writeInt(0);
            }
        });

        OiTapeController.Day back = OiTapeController.decode(payload);

        assertThat(back).isNotNull();
        assertThat(back.steps).isEqualTo(old);
        assertThat(back.spot).hasSize(OiTapeController.STEPS);
        assertThat(back.spot[old - 1]).isEqualTo(25_800 + old - 1);
        assertThat(back.spot[old]).isNaN();
        assertThat(back.calls.get(25_800.0)[old - 1]).isEqualTo(1_000 + old - 1);
        assertThat(back.callPx.get(25_800.0)[old - 1]).isEqualTo(50f);
        assertThat(back.callPx.get(25_800.0)[old]).isNaN();
        assertThat(back.readUntil).isEqualTo(Instant.parse("2026-12-07T10:00:00Z"));     // 15:30 IST
        assertThat(OiTapeController.steps(ChartDay.end(back.date))).as("so it is read on to 15:41").isGreaterThan(back.steps);
    }

    /** A PCR, surges or levels day kept to 15:30 for a day whose chart now ends at 15:41 is read again; earlier days are not. */
    @Test
    void daysKeptBeforeTheChartEndMovedAreReadAgain() {
        LocalDate dec4 = LocalDate.of(2026, 12, 4), dec8 = LocalDate.of(2026, 12, 8);
        java.time.ZoneId ist = com.autotrade.core.time.MarketTime.IST;
        assertThat(PcrController.close(dec4)).isEqualTo(java.time.LocalTime.of(15, 31));
        assertThat(PcrController.close(dec8)).isEqualTo(java.time.LocalTime.of(15, 42));
        // format 1 (kept before 8 Dec 2026, read to 15:31): whole for 4 Dec, not for 8 Dec
        PcrController.Day format1 = new PcrController.Day(dec8, null);
        assertThat(PcrController.reaches(format1, dec4)).isTrue();
        assertThat(PcrController.reaches(format1, dec8)).isFalse();
        PcrController.Day toClose = new PcrController.Day(dec8, dec8.atTime(15, 42).atZone(ist).toInstant());
        assertThat(PcrController.reaches(toClose, dec8)).isTrue();
        PcrController.Day early = new PcrController.Day(dec8, dec8.atTime(15, 31).atZone(ist).toInstant());
        assertThat(PcrController.reaches(early, dec8)).isFalse();

        assertThat(SurgeController.reaches(java.util.Map.of("underlying", "NIFTY"), dec8)).isFalse();
        assertThat(SurgeController.reaches(java.util.Map.of("until", "15:41"), dec8)).isTrue();
        assertThat(SurgeController.reaches(java.util.Map.of("until", "15:20"), dec8)).as("computed at 15:20").isFalse();
        assertThat(SurgeController.reaches(java.util.Map.of("underlying", "NIFTY"), dec4)).isTrue();

        assertThat(LevelsService.complete(java.util.Map.of("indexMinutes", 375, "indexLast", "15:29"), dec8)).isFalse();
        assertThat(LevelsService.complete(java.util.Map.of("indexMinutes", 386, "until", "15:41"), dec8)).isTrue();
        assertThat(LevelsService.complete(java.util.Map.of("indexMinutes", 300, "until", "14:20"), dec8)).isFalse();
        assertThat(LevelsService.complete(java.util.Map.of("indexMinutes", 375, "indexLast", "15:29"), dec4)).isTrue();
        assertThat(LevelsService.complete(java.util.Map.of("indexMinutes", 300, "until", "14:20"), dec4)).isFalse();
    }

    /** Days before 7 Dec 2026 are kept as the code before read them: 750-step arrays, PCR format 1. */
    @Test
    void daysBefore7DecAreKeptInTheOldShape() throws Exception {
        OiTapeController.Day d = new OiTapeController.Day(LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 8));
        d.steps = 750;
        d.spot[749] = 26_000;
        d.callPx.put(26_000.0, new float[OiTapeController.STEPS]);
        byte[] payload = OiTapeController.encode(d);
        int[] lengths = ChartDb.decode(payload, in -> {
            in.readInt();
            in.readLong();
            in.readLong();
            in.readBoolean();
            in.readInt();
            return new int[] {in.readInt()};
        });
        assertThat(lengths[0]).isEqualTo(750);
        assertThat(OiTapeController.decode(payload).spot[749]).isEqualTo(26_000);

        PcrController.Day pcr = new PcrController.Day(LocalDate.of(2026, 12, 8),
                LocalDate.of(2026, 12, 4).atTime(15, 31).atZone(com.autotrade.core.time.MarketTime.IST).toInstant());
        assertThat(ChartDb.decode(PcrController.encode(pcr), java.io.DataInputStream::readInt)).isEqualTo(1);
        PcrController.Day newer = new PcrController.Day(LocalDate.of(2026, 12, 8),
                LocalDate.of(2026, 12, 8).atTime(15, 42).atZone(com.autotrade.core.time.MarketTime.IST).toInstant());
        PcrController.Day back = PcrController.decode(PcrController.encode(newer));
        assertThat(back.readUntil).isEqualTo(newer.readUntil);
        assertThat(PcrController.reaches(back, LocalDate.of(2026, 12, 8))).isTrue();
    }

    /** How far a day can be read: its end once passed (15 s write lag), else the minute reached. */
    @Test
    void readToIsTheEndOnlyOnceItHasPassed() {
        LocalDate dec8 = LocalDate.of(2026, 12, 8);
        java.time.ZoneId ist = com.autotrade.core.time.MarketTime.IST;
        assertThat(ChartDay.readTo(dec8, dec8.atTime(15, 20, 40).atZone(ist).toInstant())).isEqualTo(java.time.LocalTime.of(15, 20));
        assertThat(ChartDay.readTo(dec8, dec8.atTime(15, 41, 10).atZone(ist).toInstant())).isEqualTo(java.time.LocalTime.of(15, 40));
        assertThat(ChartDay.readTo(dec8, dec8.atTime(15, 41, 15).atZone(ist).toInstant())).isEqualTo(java.time.LocalTime.of(15, 41));
        assertThat(ChartDay.readTo(dec8, dec8.plusDays(1).atTime(0, 0, 5).atZone(ist).toInstant())).isEqualTo(java.time.LocalTime.of(15, 41));
        assertThat(ChartDay.readTo(dec8, dec8.atTime(0, 0, 5).atZone(ist).toInstant())).isEqualTo(java.time.LocalTime.MIN);
        assertThat(ChartDay.whole(dec8, "15:41")).isTrue();
        assertThat(ChartDay.whole(LocalDate.of(2026, 12, 4), "15:30")).isTrue();
    }

    @Test
    void anUnreadablePayloadMeansComputingTheDayAgain() {
        assertThat(OiTapeController.decode(new byte[] {1, 2, 3})).isNull();
        assertThat(PcrController.decode(ChartDb.encode(out -> out.writeInt(99)))).as("another format").isNull();
    }
}
