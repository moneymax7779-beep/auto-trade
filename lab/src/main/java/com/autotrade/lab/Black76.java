package com.autotrade.lab;

/**
 * Black-76 on the synthetic forward, r = 0 (index options are cash settled; the forward carries the cost of carry).
 * σ is annualised, τ in years ACT/365. Greeks per unit: delta and gamma against the forward, vega per 1 vol point
 * (0.01 σ), theta per calendar day. The defence monitor computes every greek itself, so broker and model numbers are
 * never mixed in one sum.
 */
public final class Black76 {

    public static final double MIN_TAU = 1.0 / (365 * 24 * 60);   // one minute
    static final double MIN_VOL = 0.005, MAX_VOL = 5.0;

    private Black76() {
    }

    public record Greeks(double price, double delta, double gamma, double vega, double theta) {
    }

    public static double price(boolean call, double f, double k, double vol, double tau) {
        double t = Math.max(tau, MIN_TAU);
        if (vol <= 0) {
            return Math.max(0, call ? f - k : k - f);
        }
        double sd = vol * Math.sqrt(t);
        double d1 = (Math.log(f / k) + 0.5 * sd * sd) / sd;
        double d2 = d1 - sd;
        return call ? f * cdf(d1) - k * cdf(d2) : k * cdf(-d2) - f * cdf(-d1);
    }

    public static Greeks greeks(boolean call, double f, double k, double vol, double tau) {
        double t = Math.max(tau, MIN_TAU);
        double v = Math.max(vol, MIN_VOL);
        double sq = Math.sqrt(t);
        double sd = v * sq;
        double d1 = (Math.log(f / k) + 0.5 * sd * sd) / sd;
        double pdf = Math.exp(-0.5 * d1 * d1) / Math.sqrt(2 * Math.PI);
        double delta = call ? cdf(d1) : cdf(d1) - 1;
        double gamma = pdf / (f * sd);
        double vega = f * pdf * sq / 100;
        double theta = -f * pdf * v / (2 * sq) / 365;
        return new Greeks(price(call, f, k, v, t), delta, gamma, vega, theta);
    }

    /** Implied vol from a price by bisection; NaN when the price is outside the no-arbitrage bounds. */
    public static double impliedVol(boolean call, double f, double k, double px, double tau) {
        double intr = Math.max(0, call ? f - k : k - f);
        double upper = call ? f : k;
        if (!(px > intr + 1e-9) || px >= upper) {
            return Double.NaN;
        }
        double lo = MIN_VOL, hi = MAX_VOL;
        if (price(call, f, k, hi, tau) < px) {
            return Double.NaN;
        }
        for (int i = 0; i < 80; i++) {
            double mid = 0.5 * (lo + hi);
            if (price(call, f, k, mid, tau) < px) {
                lo = mid;
            } else {
                hi = mid;
            }
        }
        return 0.5 * (lo + hi);
    }

    /** Standard normal CDF (Abramowitz–Stegun 7.1.26 via erf, |error| < 1.5e-7). */
    static double cdf(double x) {
        double z = Math.abs(x) / Math.sqrt(2);
        double t = 1 / (1 + 0.3275911 * z);
        double erf = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592)
                * t * Math.exp(-z * z);
        return x >= 0 ? 0.5 * (1 + erf) : 0.5 * (1 - erf);
    }
}
