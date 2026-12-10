package com.autotrade.lab;

import java.util.List;
import java.util.Map;

/** One lab strategy arm. Called once a minute per underlying (state as of the end of the previous minute). */
public interface Arm {

    String id();

    Structure.Label label();

    /** true = option selling (PAPER-SELL), false = futures (PAPER-FUT). */
    boolean selling();

    List<String> underlyings();

    void onMinute(LabContext ctx, String und);

    /** After the day's settlement. */
    default void onDayEnd(LabContext ctx, String und) {
    }

    /** State that must survive a restart (live) — small, JSON-friendly. */
    default Map<String, Object> memory() {
        return Map.of();
    }

    default void restore(Map<String, Object> memory) {
    }
}
