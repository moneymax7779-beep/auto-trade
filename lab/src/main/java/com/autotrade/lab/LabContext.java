package com.autotrade.lab;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

/** What an arm may see and do. Every action is logged with its reason. */
public interface LabContext {

    Instant now();

    /** The minute being evaluated (IST minute start). */
    LocalTime time();

    LocalDate session();

    MarketState.Und und(String name);

    LabCalendar calendar();

    /** This arm's open structures on this underlying. */
    List<Structure> openStructures(String arm, String und);

    /**
     * Opens every leg of {@code s} at executable prices (buy at the ask, sell at the bid) and assigns its book (pool and
     * arm guards). Returns false, logging why, if a leg has no fresh quote.
     */
    boolean open(Structure s);

    /** Closes every open leg at executable prices; false (logged) if a quote is missing or stale. */
    boolean close(Structure s, String reason);

    /** Adds one leg to an open structure (an adjustment, e.g. a futures hedge). */
    boolean addLeg(Structure s, Structure.Leg leg, String adjustment);

    /** Closes one leg of an open structure (removing a hedge). */
    boolean closeLeg(Structure s, Structure.Leg leg, String adjustment);

    void event(String arm, String und, String kind, Map<String, Object> detail);

    /** FII index-futures net position change (contracts, long − short) of the last published day before {@code day}. */
    Double fiiNetChange(LocalDate day);

    /** Per-trade maximum loss, rupees (Phase 0 §1a: ₹25,000). */
    double perTradeCap();
}
