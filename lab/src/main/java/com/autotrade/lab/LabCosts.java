package com.autotrade.lab;

/**
 * Statutory costs of one order leg, 2026 rates (STT from 1 Apr 2026: options sold premium 0.15 %, exercise 0.15 %,
 * futures sold 0.05 %). Brokerage ₹30 an order; exchange NSE options 0.03553 %, BSE options 0.0325 %, NSE futures
 * 0.00173 %, BSE futures 0; SEBI ₹10 a crore; stamp on buys (options 0.003 %, futures 0.002 %); GST 18 % on brokerage,
 * exchange and SEBI. Spread is not here: the lab trades at the bid or the ask.
 */
public final class LabCosts {

    private LabCosts() {
    }

    public static double option(String und, double px, double qty, boolean sell) {
        double turn = px * qty;
        double brok = 30.0;
        double exch = ("SENSEX".equals(und) ? 0.000325 : 0.0003553) * turn;
        double sebi = 1e-6 * turn;
        double gst = 0.18 * (brok + exch + sebi);
        return brok + exch + sebi + gst + (sell ? 0.0015 * turn : 0.00003 * turn);
    }

    public static double future(String und, double px, double qty, boolean sell) {
        double turn = px * qty;
        double brok = 30.0;
        double exch = ("SENSEX".equals(und) ? 0.0 : 0.0000173) * turn;
        double sebi = 1e-6 * turn;
        double gst = 0.18 * (brok + exch + sebi);
        return brok + exch + sebi + gst + (sell ? 0.0005 * turn : 0.00002 * turn);
    }

    /** STT on exercise of a long in-the-money option at expiry (no order, no brokerage). */
    public static double exercise(double intrinsic, double qty) {
        return 0.0015 * intrinsic * qty;
    }
}
