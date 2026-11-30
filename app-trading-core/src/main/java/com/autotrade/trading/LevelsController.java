package com.autotrade.trading;

import java.time.LocalDate;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.autotrade.core.time.MarketTime;

/** Price levels with the minute each became knowable, for the charts (display only). */
@RestController
class LevelsController {

    private final LevelsService levels;
    private final ChartDb db;
    /** Finished days already read (from md.chart_day_cache or computed), by day and index. */
    private final Map<String, Map<String, Object>> finished = new java.util.concurrent.ConcurrentHashMap<>();

    LevelsController(LevelsService levels, ChartDb db) {
        this.levels = levels;
        this.db = db;
    }

    /** A finished day's levels are computed once and kept in md.chart_day_cache (29 Oct 2026: 1.4 s after each restart). */
    @GetMapping("/api/levels")
    Map<String, Object> levels(@RequestParam(required = false) String date, @RequestParam String underlying) {
        LocalDate day = date == null ? LocalDate.now(MarketTime.IST) : LocalDate.parse(date);
        String u = underlying.toUpperCase(java.util.Locale.ROOT);
        if (!ChartDb.finished(day)) {
            return levels.levels(day, u);
        }
        String key = day + "|" + u;
        Map<String, Object> hit = finished.get(key);
        if (hit != null) {
            return hit;
        }
        Map<String, Object> kept = db.loadJson(KIND, day, u);
        if (kept != null && LevelsService.complete(kept, day)) {
            finished.put(key, kept);
            return kept;
        }
        // kept for good only when complete (30 Nov 2026: a day computed before its ticks were loaded stayed empty)
        Map<String, Object> value = levels.levels(day, u);
        if (LevelsService.complete(value, day)) {
            db.saveJson(KIND, day, u, value);
            finished.put(key, value);
        }
        return value;
    }

    /**
     * v3 (5 Nov 2026): the monthly levels were added, and the prior-day levels of a day without live features come from the
     * own capture when the stored bars end earlier; days kept before are computed again once. v4 (5 Nov 2026): zones carry
     * their steps, so a replay shows each zone as it stood by its clock. v5 (30 Nov 2026): the VWAP from the own futures
     * ticks where the live features are missing, and each day's count of index minutes ("indexMinutes", see
     * LevelsService.complete); days kept before are computed again once.
     */
    private static final String KIND = "levels-v5";
}
