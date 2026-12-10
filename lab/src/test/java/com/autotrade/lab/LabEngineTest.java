package com.autotrade.lab;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.core.event.DepthLevels;
import com.autotrade.core.event.IndexTick;
import com.autotrade.core.event.OptionTick;
import com.autotrade.core.event.OptionTick.OptionType;
import com.autotrade.core.time.MarketTime;
import com.autotrade.lab.Structure.Leg;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class LabEngineTest {

    static final LocalDate ENTRY = LocalDate.of(2026, 12, 9);      // Wed: 4 sessions before Tue 15 Dec
    static final LocalDate EXPIRY = LocalDate.of(2026, 12, 15);
    static final String POOL = """
            version: lab-v1
            name: lab
            status: UNCALIBRATED
            underlyings: [NIFTY]
            steps: {NIFTY: 50}
            pool: {capital: 2500000, hard_drawdown_pct: 15, size_cut_drawdown_pct: 10, per_trade_max_loss: 25000,
                   daily_loss_global_pct: 2, daily_loss_engine_pct: 1.5, weekly_loss_pct: 4, margin_selling: 750000,
                   margin_futures: 500000, max_selling_structures: 3, max_futures_lots_per_index: 1, max_consecutive_losses: 4}
            arm_guard: {dd_mult: 1.5, streak_selling: 6, streak_futures: 8}
            """;

    long seq;

    static Instant at(LocalDate d, String hms) {
        return d.atTime(LocalTime.parse(hms)).atZone(MarketTime.IST).toInstant();
    }

    IndexTick index(LocalDate d, String hms, double px) {
        Instant t = at(d, hms);
        return new IndexTick(t, t, "NIFTY", ++seq, px, 25900.0, null);
    }

    OptionTick opt(LocalDate d, String hms, int strike, OptionType type, double bid, double ask) {
        Instant t = at(d, hms);
        return new OptionTick(t, t, "NIFTY", ++seq, 1, "X", EXPIRY, strike, type, 65, (bid + ask) / 2, null, 1000.0,
                null, null, DepthLevels.of(new double[]{bid}, new long[]{65}, new int[]{1}),
                DepthLevels.of(new double[]{ask}, new long[]{65}, new int[]{1}), null, type == OptionType.CE ? 0.5 : -0.5,
                null, null, null, null, null, true, true);
    }

    /** The fly's four legs at 26000 / ±500 with a 250-point credit at the bid/ask. */
    void flyQuotes(LabEngine e, LocalDate d, String hms, double ceBid, double ceAsk, double peBid, double peAsk,
                   double wingCeBid, double wingCeAsk, double wingPeBid, double wingPeAsk) {
        e.accept(opt(d, hms, 26000, OptionType.CE, ceBid, ceAsk));
        e.accept(opt(d, hms, 26000, OptionType.PE, peBid, peAsk));
        e.accept(opt(d, hms, 26500, OptionType.CE, wingCeBid, wingCeAsk));
        e.accept(opt(d, hms, 25500, OptionType.PE, wingPeBid, wingPeAsk));
    }

    LabConfig config(String arms) {
        return new LabConfig(ThresholdConfig.parse("lab.v1.yaml", POOL + arms));
    }

    LabEngine engine(LabConfig cfg, LabSink sink) {
        return new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg.arms, cfg.guards, cfg.pool(), sink, d -> null, false);
    }

    static final String FLY = """
            arms:
              - {id: fly, label: CANDIDATE, type: option_sell, shape: IRON_FLY, wing_pct: 2.0, sessions_before: 4,
                 entry: "10:00", stop_mult: 1.5, guard: {mean: 592, sd: 9741, worst_dd: 80452}}
            """;

    @Test
    void ironFlyOpensAtTheBidAndAskAndStopsAtOneAndAHalfTimesCredit() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));             // first event of 10:00: the arm runs on 09:59's state

        assertThat(sink.structures).hasSize(1);
        Structure s = sink.structures.getFirst();
        assertThat(s.book()).isEqualTo(Structure.Book.PAPER_SELL);
        assertThat(s.legs()).extracting(Leg::entryPx).containsExactly(150.0, 140.0, 21.0, 20.0);
        assertThat(s.creditPts()).isCloseTo(249.0, within(1e-9));
        assertThat(s.meta().get("W")).isEqualTo(500);         // 2 % of 26010 = 520 → 500 on a 50 step
        assertThat(s.maxLossPts).isCloseTo(251.0, within(1e-9));

        // the market runs up: cost to close = 500 + 2 - 120 - 1 = 381 >= 1.5 x 249 = 373.5
        flyQuotes(e, ENTRY, "11:30:10", 499, 500, 1, 2, 120, 121, 1, 2);
        e.accept(index(ENTRY, "11:31:01", 26390));
        assertThat(s.isOpen()).isFalse();
        assertThat(s.reason()).isEqualTo("SL");
        assertThat(s.gross()).isCloseTo((249 - (500 + 2 - 120 - 1)) * 65.0, within(1e-6));
        assertThat(s.costs()).isGreaterThan(8 * 30.0);
        assertThat(s.net()).isLessThan(s.gross());
    }

    @Test
    void anUnstoppedFlySettlesAtIntrinsicOnTheOfficialSettlementPrice() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.settlementSource((u, d) -> u.equals("NIFTY") && d.equals(EXPIRY) ? 26150.0 : null);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        Structure s = sink.structures.getFirst();
        e.accept(index(ENTRY, "15:31:00", 26000));             // day end: held overnight

        for (int m = 0; m < 30; m++) {                          // a last half hour averaging 26,250: not the settlement
            e.accept(index(EXPIRY, String.format("15:%02d:30", m), m < 15 ? 26200 : 26300));
        }
        e.accept(index(EXPIRY, "15:31:05", 26300));
        assertThat(s.reason()).isEqualTo("EXPIRY");
        // official 26150: short CE pays 150, the rest expire worthless; credit 249
        assertThat(s.gross()).isCloseTo((249 - 150) * 65.0, within(1e-6));
        assertThat((double) s.meta().get("settlement")).isCloseTo(26150, within(1e-9));
        assertThat(String.valueOf(s.meta().get("settlementSource"))).isEqualTo("exchange final settlement price");
    }

    @Test
    void withoutAnOfficialPriceAnExpiredFlyWaitsTakesNoSlotAndSettlesWhenThePriceIsRecorded() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        Structure s = sink.structures.getFirst();
        e.accept(index(ENTRY, "15:31:00", 26000));
        e.accept(index(EXPIRY, "15:20:00", 26150));
        e.accept(index(EXPIRY, "15:31:05", 26150));             // day end, no official price: never guessed
        assertThat(s.isOpen()).isTrue();
        assertThat(s.meta()).containsEntry("settlementPending", true);
        assertThat(sink.events).filteredOn(x -> x.contains("SETTLEMENT_PENDING") && x.contains("lab-fsp")).hasSize(1);

        LocalDate next = EXPIRY.plusDays(1);
        e.accept(index(next, "09:15:30", 26000));               // next session, still no price: still waiting
        assertThat(s.isOpen()).isTrue();
        assertThat(e.pending(s)).isTrue();                     // so no arm or pool slot is held by it
        assertThat(sink.events).filteredOn(x -> x.contains("SETTLEMENT_PENDING")).hasSize(1);

        e.settlementSource((u, d) -> d.equals(EXPIRY) ? 26150.0 : null);   // the bhavcopy price was recorded
        e.accept(index(next, "15:31:00", 26000));
        e.accept(index(next.plusDays(1), "09:15:30", 26000));
        assertThat(s.reason()).isEqualTo("EXPIRY");
        assertThat(s.gross()).isCloseTo((249 - 150) * 65.0, within(1e-6));
        assertThat(s.meta()).doesNotContainKey("settlementPending");
    }

    @Test
    void aWingTheCaptureBandLostIsValuedAtZeroSoTheStopStillFires() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        Structure s = sink.structures.getFirst();
        e.accept(index(ENTRY, "15:31:00", 26000));

        // next session the index has run to 26,450: the 25500 PE wing is out of the band (no quote at all today)
        LocalDate d2 = ENTRY.plusDays(1);
        e.accept(index(d2, "11:00:10", 26450));
        e.accept(opt(d2, "11:00:20", 26000, OptionType.CE, 469, 470));
        e.accept(opt(d2, "11:00:20", 26000, OptionType.PE, 1, 2));
        e.accept(opt(d2, "11:00:20", 26500, OptionType.CE, 90, 91));
        e.accept(index(d2, "11:01:05", 26450));
        // cost to close 470 + 2 − 90 − 0 = 382 ≥ 1.5 × 249 = 373.5; before the fix the missing wing hid the stop
        assertThat(s.reason()).isEqualTo("SL");
        Leg wing = s.legs().get(3);
        assertThat(wing.strike).isEqualTo(25500);
        assertThat(wing.exitPx()).isZero();
        assertThat(s.gross()).isCloseTo((249 - 382) * 65.0, within(1e-6));
        assertThat(sink.events).anyMatch(x -> x.contains("LEG_LEFT_AT_ZERO") && x.contains("25500PE"));
    }

    @Test
    void aShortWithoutAQuoteIsNeverLeftOrFilled() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        Structure s = sink.structures.getFirst();
        e.accept(index(ENTRY, "15:31:00", 26000));

        LocalDate d2 = ENTRY.plusDays(1);                      // 26000 CE (short) unquoted, deep in the money
        e.accept(index(d2, "11:00:10", 26480));
        e.accept(opt(d2, "11:00:20", 26000, OptionType.PE, 1, 2));
        e.accept(opt(d2, "11:00:20", 26500, OptionType.CE, 60, 61));
        e.accept(index(d2, "11:01:05", 26480));
        // estimated cost to close ≥ intrinsic 480 + 2 − 60 = 422 → the stop is due, but a short is never filled blind
        assertThat(s.isOpen()).isTrue();
        assertThat(s.legs()).allMatch(l -> Double.isNaN(l.exitPx()));
        assertThat(sink.events).anyMatch(x -> x.contains("CLOSE_DEFERRED") && x.contains("26000CE"));
    }

    @Test
    void aHedgesPremiumIsNotPartOfTheCreditTheExitsUse() {
        // fly credit 249; an A3 hedge bought at 150 (the ATM call). Before the fix the base credit became 99, so the
        // 1.5x stop sat at a profit of −49.5 instead of −124.5 and fired the minute after hedging
        Structure s = new Structure("fly", Structure.Label.COMPARISON, "NIFTY", EXPIRY, 65, 1);
        double[] entry = {150, 140, 21, 20};
        int[][] legs = {{26000, -1}, {26000, -1}, {26500, +1}, {25500, +1}};
        OptionType[] types = {OptionType.CE, OptionType.PE, OptionType.CE, OptionType.PE};
        for (int i = 0; i < 4; i++) {
            Leg l = Leg.option(EXPIRY, legs[i][0], types[i], legs[i][1]);
            l.entryPx = entry[i];
            s.legs().add(l);
        }
        Leg hedge = Leg.option(EXPIRY, 26200, OptionType.CE, +1).asHedge();
        hedge.entryPx = 150;
        s.legs().add(hedge);
        assertThat(s.creditForExits()).isCloseTo(249, within(1e-9));

        MarketState m = new MarketState();
        m.newSession(ENTRY);
        m.accept(index(ENTRY, "11:00:00", 26200));
        m.accept(opt(ENTRY, "11:00:05", 26000, OptionType.CE, 289, 290));
        m.accept(opt(ENTRY, "11:00:05", 26000, OptionType.PE, 39, 40));
        m.accept(opt(ENTRY, "11:00:05", 26500, OptionType.CE, 60, 61));
        m.accept(opt(ENTRY, "11:00:05", 25500, OptionType.PE, 5, 6));
        m.accept(opt(ENTRY, "11:00:05", 26200, OptionType.CE, 150, 151));
        // options without the hedge: 249 − (290 + 40 − 60 − 5) = −16; the hedge: 150 − 150 = 0
        assertThat(s.optionPnlPts(m.und("NIFTY"), at(ENTRY, "11:00:30"))).isCloseTo(-16, within(1e-9));
    }

    @Test
    void aNakedShortIsRefused() {
        Leg nakedCall = Leg.option(EXPIRY, 26000, OptionType.CE, -1);
        nakedCall.entryPx = 100;
        assertThat(LabEngine.maxLossPts(List.of(nakedCall))).isInfinite();
        Leg nakedPut = Leg.option(EXPIRY, 26000, OptionType.PE, -1);
        nakedPut.entryPx = 100;
        assertThat(LabEngine.maxLossPts(List.of(nakedPut))).isCloseTo(25900, within(1e-9));   // bounded, but over any cap
        Leg shortCe = Leg.option(EXPIRY, 26000, OptionType.CE, -1);
        Leg longCe = Leg.option(EXPIRY, 26100, OptionType.CE, +1);
        shortCe.entryPx = 50;
        longCe.entryPx = 20;
        assertThat(LabEngine.maxLossPts(List.of(shortCe, longCe))).isCloseTo(70, within(1e-9));
    }

    @Test
    void aFailedArmTradesOnlyInTheShadowBook() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY.replace("CANDIDATE", "RESEARCH_FAILED")), sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        assertThat(sink.structures.getFirst().book()).isEqualTo(Structure.Book.SHADOW_LAB);
    }

    @Test
    void costsUseThe2026SttRates() {
        // sell 100 x 65 on NSE: STT 0.15 % = 9.75; buy: stamp 0.003 % = 0.195; both pay 30 + exchange + GST
        double sell = LabCosts.option("NIFTY", 100, 65, true);
        double buy = LabCosts.option("NIFTY", 100, 65, false);
        assertThat(sell - buy).isCloseTo(0.0015 * 6500 - 0.00003 * 6500, within(1e-9));
        assertThat(LabCosts.future("NIFTY", 26000, 65, true) - LabCosts.future("NIFTY", 26000, 65, false))
                .isCloseTo((0.0005 - 0.00002) * 26000 * 65, within(1e-6));
    }

    @Test
    void armGuardPausesOnAStreakAndOnTheSequentialTest() {
        ArmGuard streak = new ArmGuard(0, 0, 0, 1.5, 6);
        for (int i = 0; i < 5; i++) {
            assertThat(streak.onClosed(-100)).isNull();
        }
        assertThat(streak.onClosed(-100)).contains("6 losing");
        assertThat(streak.paused()).isTrue();

        ArmGuard sprt = new ArmGuard(600, 2000, 0, 1.5, 0);        // backtest: +600 a trade, sd 2000
        String why = null;
        int n = 0;
        while (why == null && n < 500) {
            why = sprt.onClosed(n % 2 == 0 ? -1500 : 1400);        // forward mean -50
            n++;
        }
        assertThat(why).startsWith("SPRT");
        assertThat(n).isLessThan(500);

        ArmGuard dd = new ArmGuard(600, 2000, 10_000, 1.5, 0);
        assertThat(dd.onClosed(-9_000)).isNull();
        assertThat(dd.onClosed(-7_000)).contains("drawdown");
    }

    @Test
    void poolRefusesAboveThePerTradeCapAndPastTheStructureLimit() {
        PoolGuard pool = config(FLY).pool();
        pool.newDay(ENTRY);
        Structure s = new Structure("fly", Structure.Label.CANDIDATE, "NIFTY", EXPIRY, 65, 1);
        s.book = Structure.Book.PAPER_SELL;
        assertThat(pool.refuse(s, 30_000, 45_000, List.of(), 0)).contains("per-trade");
        assertThat(pool.refuse(s, 20_000, 30_000, List.of(), 0)).isNull();
        Structure o = new Structure("x", Structure.Label.CANDIDATE, "NIFTY", EXPIRY, 65, 1);
        o.book = Structure.Book.PAPER_SELL;
        assertThat(pool.refuse(s, 20_000, 30_000, List.of(o, o, o), 0)).contains("3 selling");
        assertThat(pool.check(-60_000, 0)).isEqualTo("ALL");       // 2 % daily global kill
        assertThat(pool.refuse(s, 20_000, 30_000, List.of(), 0)).contains("no entry today");
        assertThat(pool.mustBeFlat("SELL")).isTrue();
        assertThat(pool.check(-60_000, 0)).isNull();                // fires once, but stays in force
        assertThat(pool.mustBeFlat("SELL")).isTrue();
    }

    @Test
    void anOvernightLossIsNotCountedAsTodaysLoss() {
        PoolGuard pool = config(FLY).pool();
        pool.newDay(ENTRY);
        assertThat(pool.check(-30_000, 0)).isNull();               // −30 K open at the close: inside SELL's 37.5 K
        pool.newDay(ENTRY.plusDays(1));
        assertThat(pool.check(-35_000, 0)).isNull();               // today only −5 K (the old code counted −35 K)
        assertThat(pool.check(-60_000, 0)).isNull();               // −30 K today
        assertThat(pool.check(-68_000, 0)).isEqualTo("SELL");      // −38 K today on SELL: the engine's day kill
    }

    @Test
    void aRestartOnTheSameDayKeepsTheDaysKills() {
        PoolGuard pool = config(FLY).pool();
        pool.newDay(ENTRY);
        assertThat(pool.check(-60_000, 0)).isEqualTo("ALL");
        PoolGuard restarted = config(FLY).pool();
        restarted.restore(pool.state());
        restarted.newDay(ENTRY);
        assertThat(restarted.mustBeFlat("SELL")).isTrue();
        Structure s = new Structure("fly", Structure.Label.CANDIDATE, "NIFTY", EXPIRY, 65, 1);
        s.book = Structure.Book.PAPER_SELL;
        assertThat(restarted.refuse(s, 20_000, 30_000, List.of(), 0)).contains("no entry today");
        restarted.newDay(ENTRY.plusDays(1));
        assertThat(restarted.refuse(s, 20_000, 30_000, List.of(), 0)).isNull();
    }

    @Test
    void aFeedThatStopsBeforeTheDayEndOnExpiryDaySettlesAtTheNextSessionStart() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        Structure s = sink.structures.getFirst();
        e.accept(index(EXPIRY, "12:00:00", 26100));
        e.finish(false);                                            // a restart at noon on expiry day
        assertThat(s.isOpen()).isTrue();

        LabEngine late = engine(config(FLY), sink);
        late.open().add(s);
        late.accept(index(EXPIRY, "15:20:30", 26300));
        late.accept(index(EXPIRY, "15:30:10", 26300));
        late.finish(false);                                         // the feed stops before 15:31: nothing settled
        assertThat(s.isOpen()).isTrue();

        LabEngine nextDay = engine(config(FLY), sink);
        nextDay.settlementSource((u, d) -> d.equals(EXPIRY) ? 26150.0 : null);
        nextDay.open().add(s);
        nextDay.accept(index(EXPIRY.plusDays(1), "09:15:30", 26000));
        assertThat(s.reason()).isEqualTo("EXPIRY");
        assertThat(s.gross()).isCloseTo((249 - 150) * 65.0, within(1e-6));
    }

    @Test
    void noNakedShortCanBeOpenedOrLeftByAnAdjustment() {
        Leg shortPut = Leg.option(EXPIRY, 26000, OptionType.PE, -1);
        shortPut.entryPx = 100;
        assertThat(LabEngine.nakedShort(List.of(shortPut))).isTrue();            // bounded loss, still naked
        Leg longPut = Leg.option(EXPIRY, 25900, OptionType.PE, +1);
        longPut.entryPx = 60;
        assertThat(LabEngine.nakedShort(List.of(shortPut, longPut))).isFalse();
        Leg longCall = Leg.option(EXPIRY, 26500, OptionType.CE, +1);
        longCall.entryPx = 5;
        assertThat(LabEngine.nakedShort(List.of(shortPut, longCall))).isTrue();  // a call does not cover a put

        // an arm that tries to strip the long leg of its spread at 10:05
        LabSink.Memory sink = new LabSink.Memory();
        Arm stripper = new Arm() {
            public String id() { return "fly"; }
            public Structure.Label label() { return Structure.Label.RESEARCH_FAILED; }
            public boolean selling() { return true; }
            public List<String> underlyings() { return List.of("NIFTY"); }
            public void onMinute(LabContext ctx, String und) {
                if (ctx.time().equals(LocalTime.of(10, 0))) {
                    Structure s = new Structure("fly", Structure.Label.RESEARCH_FAILED, "NIFTY", EXPIRY, 65, 1);
                    s.legs().add(Leg.option(EXPIRY, 26000, OptionType.CE, -1));
                    s.legs().add(Leg.option(EXPIRY, 26500, OptionType.CE, +1));
                    ctx.open(s);
                    Structure naked = new Structure("fly", Structure.Label.RESEARCH_FAILED, "NIFTY", EXPIRY, 65, 1);
                    naked.legs().add(Leg.option(EXPIRY, 26000, OptionType.PE, -1));
                    assertThat(ctx.open(naked)).isFalse();
                } else if (ctx.time().equals(LocalTime.of(10, 1))) {
                    Structure s = ctx.openStructures("fly", und).getFirst();
                    assertThat(ctx.closeLeg(s, s.legs().get(1), "TEST")).isFalse();
                    assertThat(ctx.addLeg(s, Leg.option(EXPIRY, 26000, OptionType.PE, -1), "TEST")).isFalse();
                    assertThat(ctx.addLeg(s, Leg.future(EXPIRY, -1), "TEST")).isFalse();   // unbounded above
                }
            }
        };
        LabConfig cfg = config(FLY);
        LabEngine e = new LabEngine(new LabCalendar(Set.of(), Set.of()), List.of(stripper), Map.of(), cfg.pool(), sink,
                d -> null, false);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        flyQuotes(e, ENTRY, "10:00:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:01:05", 26012));
        assertThat(sink.structures).hasSize(1);
        assertThat(sink.structures.getFirst().legs()).allMatch(l -> !Double.isNaN(l.entryPx()) && Double.isNaN(l.exitPx()));
        assertThat(sink.events).anyMatch(x -> x.contains("ADJUST_REFUSED") && x.contains("naked"));
    }

    @Test
    void theShippedLabFileLoads() throws Exception {
        Path file = Path.of("..", "config", "lab", "lab.v1.yaml");
        if (!Files.exists(file)) {
            return;
        }
        LabConfig cfg = LabConfig.load(file);
        assertThat(cfg.arms).hasSize(18);
        assertThat(cfg.arms.stream().filter(a -> a.label() == Structure.Label.CANDIDATE).map(Arm::id))
                .containsExactly("if-w2-sl15");
        assertThat(cfg.arms.stream().filter(a -> a.id().equals("fut-trend-60")).findFirst().orElseThrow().underlyings())
                .isEmpty();
    }

    @Test
    void labV2HasNoArmThatBooksToAnAccount() throws Exception {
        Path v1 = Path.of("..", "config", "lab", "lab.v1.yaml"), v2 = Path.of("..", "config", "lab", "lab.v2.yaml");
        if (!Files.exists(v2)) {
            return;
        }
        LabConfig a = LabConfig.load(v1), b = LabConfig.load(v2);
        assertThat(b.arms).hasSize(18);
        assertThat(b.arms).noneMatch(x -> x.label() == Structure.Label.CANDIDATE);   // all SHADOW_LAB: nothing to the pool
        assertThat(b.arms.stream().filter(x -> x.id().equals("if-w2-sl15")).findFirst().orElseThrow().label())
                .isEqualTo(Structure.Label.RESEARCH_FAILED);
        // labels only: the same arms with the same switches (Params records compare every rule field)
        assertThat(b.arms.stream().map(Arm::id).toList()).isEqualTo(a.arms.stream().map(Arm::id).toList());
        for (int i = 0; i < a.arms.size(); i++) {
            if (a.arms.get(i) instanceof com.autotrade.lab.arms.OptionSellArm x
                    && b.arms.get(i) instanceof com.autotrade.lab.arms.OptionSellArm y) {
                assertThat(y.params()).usingRecursiveComparison().ignoringFields("label").isEqualTo(x.params());
            }
        }

        // and in the engine: an if-w2-sl15 fly under v2 goes to SHADOW_LAB, never PAPER_SELL
        LabSink.Memory sink = new LabSink.Memory();
        LabConfig one = config(FLY.replace("label: CANDIDATE", "label: RESEARCH_FAILED"));
        LabEngine e = engine(one, sink);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        assertThat(sink.structures).hasSize(1);
        assertThat(sink.structures.getFirst().book()).isEqualTo(Structure.Book.SHADOW_LAB);
    }

    @Test
    void labV3RetiresTwelveArmsAndKeepsTheOtherSixUnchanged() throws Exception {
        Path v2 = Path.of("..", "config", "lab", "lab.v2.yaml"), v3 = Path.of("..", "config", "lab", "lab.v3.yaml");
        if (!Files.exists(v3)) {
            return;
        }
        LabConfig b = LabConfig.load(v2), c = LabConfig.load(v3);
        List<String> kept = List.of("if-w2-sl15", "if-w2-sl20", "ccs-k1-w05", "pcs-k1-w05", "ic-k1-w2", "exp-fly-w1");
        assertThat(c.arms.stream().map(Arm::id).toList()).isEqualTo(kept);
        assertThat(b.arms.stream().map(Arm::id).filter(id -> !kept.contains(id)).toList()).containsExactly(
                "if-w2-sl15-recenter", "if-w2-sl15-hedge", "ic-k1-w2-adj", "oi-wall-ccs", "oi-wall-pcs",
                "fut-basis-follow", "fut-momentum", "fut-orb15", "fut-vwap", "fut-ema", "fut-fii-oi", "fut-trend-60");
        assertThat(c.arms).allMatch(x -> x instanceof com.autotrade.lab.arms.OptionSellArm);   // no futures arm left
        assertThat(c.arms).noneMatch(x -> x.label() == Structure.Label.CANDIDATE);             // all SHADOW_LAB
        // the kept arms: same rules, labels, underlyings and guard references as in v2
        for (Arm y : c.arms) {
            Arm x = b.arms.stream().filter(a -> a.id().equals(y.id())).findFirst().orElseThrow();
            assertThat(y.label()).isEqualTo(x.label());
            assertThat(y.underlyings()).isEqualTo(x.underlyings());
            assertThat(((com.autotrade.lab.arms.OptionSellArm) y).params()).usingRecursiveComparison()
                    .isEqualTo(((com.autotrade.lab.arms.OptionSellArm) x).params());
            assertThat(c.guards.get(y.id())).usingRecursiveComparison().isEqualTo(b.guards.get(y.id()));
        }
        assertThat(c.pool()).usingRecursiveComparison().isEqualTo(b.pool());                    // section 1a unchanged
    }

    /** A fly held from ENTRY to EXPIRY, settled on 26,150 (−100 points vs a 249 credit); the pool it books into. */
    private PoolGuard settledFly(LabSink.Memory sink, double settle) {
        LabConfig cfg = config(FLY);
        PoolGuard pool = cfg.pool();
        LabEngine e = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg.arms, cfg.guards, pool, sink, d -> null, false);
        e.settlementSource((u, d) -> d.equals(EXPIRY) ? settle : null);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        e.accept(index(ENTRY, "15:31:00", 26000));
        for (int m = 0; m < 30; m++) {
            e.accept(index(EXPIRY, String.format("15:%02d:30", m), settle));
        }
        flyQuotes(e, EXPIRY, "15:29:40", 160, 161, 1, 2, 2, 3, 1, 2);       // its 15:30 mark: a different number
        e.accept(index(EXPIRY, "15:30:10", settle));
        e.accept(index(EXPIRY, "15:31:05", settle));                        // day end: EXPIRY settlement
        e.accept(index(EXPIRY.plusDays(1), "09:15:30", settle));            // next session
        return pool;
    }

    @Test
    void aSettledExpiryIsNotCountedTwiceInTheNextDaysStart() {
        LabSink.Memory sink = new LabSink.Memory();
        PoolGuard pool = settledFly(sink, 26150);
        Structure s = sink.structures.getFirst();
        assertThat(s.reason()).isEqualTo("EXPIRY");
        Map<String, Object> st = pool.state();
        double realized = ((Number) st.get("realized")).doubleValue();
        assertThat(realized).isCloseTo(s.net(), within(1e-6));
        // nothing open: today's start is the capital plus what was realised, no stale 15:30 mark on top
        assertThat(((Number) st.get("dayStart")).doubleValue()).isCloseTo(2_500_000 + realized, within(1e-6));
        assertThat(((Map<?, ?>) st.get("engineDayStart")).get("SELL")).isEqualTo(realized);
    }

    @Test
    void anUnpauseRequestTakesEffectAtTheNextSessionStart() {
        LabSink.Memory sink = new LabSink.Memory();
        LabConfig cfg = config(FLY);
        ArmGuard g = cfg.guards.get("fly");
        for (int i = 0; i < 6; i++) {
            g.onClosed(-1000);
        }
        assertThat(g.paused()).isTrue();
        sink.saveState("unpause:fly", Map.of("requested", "2026-12-09T16:00:00Z"));
        LabEngine e = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg.arms, cfg.guards, cfg.pool(), sink,
                d -> null, false);
        e.accept(index(ENTRY, "09:15:30", 26000));
        assertThat(g.paused()).isFalse();
        assertThat(sink.loadState("unpause:fly")).containsEntry("done", true);
        assertThat(sink.events).anyMatch(x -> x.contains("ARM_UNPAUSED"));
    }

    @Test
    void anExpiryTheLabMissedSettlesAtTheNextSessionStart() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = engine(config(FLY), sink);
        e.settlementSource((u, d) -> u.equals("NIFTY") && d.equals(EXPIRY) ? 26150.0 : null);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        e.accept(index(ENTRY, "15:31:00", 26000));
        e.accept(index(EXPIRY.plusDays(1), "09:15:30", 25800));             // the lab never saw expiry day
        Structure s = sink.structures.getFirst();
        assertThat(s.reason()).isEqualTo("EXPIRY");
        assertThat(s.gross()).isCloseTo((249 - 150) * 65.0, within(1e-6));
        assertThat(String.valueOf(s.meta().get("settlementSource"))).isEqualTo("exchange final settlement price");
    }

    @Test
    void anExpiryCycleWhoseEntryDayFellInTheLastCycleIsSkippedAndLogged() {
        // Monday 14 Dec a holiday → 4 sessions before Tue 15 Dec is Tue 8 Dec, the previous expiry's own day
        LocalDate prevExpiry = LocalDate.of(2026, 12, 8);
        LabSink.Memory sink = new LabSink.Memory();
        LabConfig cfg = config(FLY);
        LabEngine e = new LabEngine(new LabCalendar(Set.of(LocalDate.of(2026, 12, 14)), Set.of()), cfg.arms, cfg.guards,
                cfg.pool(), sink, d -> null, false);
        assertThat(new LabCalendar(Set.of(LocalDate.of(2026, 12, 14)), Set.of()).sessionsBefore(EXPIRY, 4))
                .isEqualTo(prevExpiry);
        e.accept(index(ENTRY, "09:59:30", 26010));
        flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:00:05", 26012));
        assertThat(sink.structures).isEmpty();
        assertThat(sink.events).filteredOn(x -> x.contains("SKIP") && x.contains("passed")).hasSize(1);
        flyQuotes(e, ENTRY, "10:00:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(index(ENTRY, "10:01:05", 26012));                          // logged once a cycle
        assertThat(sink.events).filteredOn(x -> x.contains("SKIP") && x.contains("passed")).hasSize(1);
    }
}
