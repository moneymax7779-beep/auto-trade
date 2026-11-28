package com.autotrade.strategy.egb;

import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import com.autotrade.config.ThresholdConfig;

/**
 * Typed view of chart-line.vN.yaml (plan docs/plans/2026-11-28-chart-line-live-plan.md, section 3.1): what a drawn line
 * does not carry on its ticket. Every value is checked when the file loads, so a typing mistake is refused rather than
 * traded.
 */
public record ChartLineConfig(
        String hash,
        String version,
        List<String> underlyings,
        String priority,
        Map<String, Double> buffer,
        Map<String, Double> noChase,
        LocalTime validUntilLatest,
        LocalTime syntheticFrom,
        String referenceKind,
        double safetyMarginPct,
        double safetyMinPct,
        double safetyMaxPct,
        double premiumBudget,
        int intendedLots,
        int strikeOffset,
        double premiumStopPct,
        String target) {

    public ChartLineConfig {
        underlyings = List.copyOf(underlyings);
        buffer = Map.copyOf(buffer);
        noChase = Map.copyOf(noChase);
        require(!underlyings.isEmpty(), "scope.underlyings must name at least one index");
        require("last".equals(priority), "scope.priority must be last (decision D4)");
        for (String u : underlyings) {
            require(positive(buffer.get(u)), "lines.buffer." + u + " must be a number above 0");
            require(positive(noChase.get(u)), "lines.no_chase." + u + " must be a number above 0");
        }
        require(!validUntilLatest.isAfter(LocalTime.of(15, 10)),
                "lines.valid_until_latest must be 15:10 or earlier (the broker's last entry)");
        require("synthetic".equals(referenceKind), "reference.kind must be synthetic (decision D7)");
        require(!syntheticFrom.isAfter(LocalTime.of(15, 15)), "reference.synthetic_from must be 15:15 or earlier");
        require(safetyMarginPct >= 0 && safetyMarginPct < 100, "safety_stop.margin_pct must be 0 to below 100");
        require(safetyMinPct > 0 && safetyMinPct <= safetyMaxPct && safetyMaxPct < 100,
                "safety_stop.min_pct and max_pct must satisfy 0 < min <= max < 100");
        require(premiumBudget > 0 && Double.isFinite(premiumBudget), "position.premium_budget must be a number above 0");
        require(intendedLots >= 1, "position.intended_lots must be 1 or more");
        require(premiumStopPct > 0 && premiumStopPct < 100, "exits.premium_stop_pct must be above 0 and below 100");
        require("single".equals(target), "exits.target must be single (decision D8; T1/T2 after the pilot)");
    }

    @SuppressWarnings("unchecked")
    static ChartLineConfig from(ThresholdConfig c) {
        return new ChartLineConfig(c.contentHash(), c.version(), (List<String>) c.get("scope.underlyings"),
                c.getString("scope.priority"), c.getNumberMap("lines.buffer"), c.getNumberMap("lines.no_chase"),
                c.getTime("lines.valid_until_latest"), c.getTime("reference.synthetic_from"),
                c.getString("reference.kind"), c.getDouble("safety_stop.margin_pct"),
                c.getDouble("safety_stop.min_pct"), c.getDouble("safety_stop.max_pct"),
                c.getDouble("position.premium_budget"), c.getInt("position.intended_lots"),
                c.getInt("position.strike_offset"), c.getDouble("exits.premium_stop_pct"),
                c.getString("exits.target"));
    }

    private static boolean positive(Double v) {
        return v != null && v > 0 && Double.isFinite(v);
    }

    private static void require(boolean ok, String problem) {
        if (!ok) {
            throw new IllegalArgumentException("chart-line: " + problem);
        }
    }
}
