package com.autotrade.lab;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Automatic arm-kill (design §4.3). After each closed structure of the arm:
 * <ul>
 *   <li>drawdown of the arm's forward record beyond {@code ddMult} × the backtest's worst drawdown → PAUSED;</li>
 *   <li>{@code streakMax} losing trades in a row → PAUSED;</li>
 *   <li>Wald SPRT on per-trade nets, normal with the backtest σ: H0 mean = the backtest mean, H1 mean = 0; accept H1
 *       (LLR ≥ ln((1−β)/α)) → PAUSED; accept H0 (LLR ≤ ln(β/(1−α))) → the test restarts. Only when the backtest mean
 *       is positive (a failed arm has no positive mean to test).</li>
 * </ul>
 * A PAUSED arm keeps being computed (its structures go to the VIRTUAL book); only the account holder un-pauses.
 */
public final class ArmGuard {

    private static final double A = Math.log((1 - 0.05) / 0.05);
    private static final double B = Math.log(0.05 / (1 - 0.05));

    private final double mean0;
    private final double sigma;
    private final double worstDd;
    private final double ddMult;
    private final int streakMax;

    int trades;
    double net;
    double peak;
    double maxDd;
    int streak;
    double llr;
    boolean paused;
    String reason;

    public ArmGuard(double mean0, double sigma, double worstDd, double ddMult, int streakMax) {
        this.mean0 = mean0;
        this.sigma = sigma;
        this.worstDd = worstDd;
        this.ddMult = ddMult;
        this.streakMax = streakMax;
    }

    public boolean paused() {
        return paused;
    }

    public String reason() {
        return reason;
    }

    /** Returns the pause reason when this trade pauses the arm, else null. */
    public String onClosed(double tradeNet) {
        trades++;
        net += tradeNet;
        peak = Math.max(peak, net);
        maxDd = Math.min(maxDd, net - peak);
        streak = tradeNet < 0 ? streak + 1 : 0;
        if (mean0 > 0 && sigma > 0) {
            llr += ((tradeNet - mean0) * (tradeNet - mean0) - tradeNet * tradeNet) / (2 * sigma * sigma);
            if (llr <= B) {
                llr = 0;
            }
        }
        if (paused) {
            return null;
        }
        String why = null;
        if (worstDd > 0 && -maxDd > ddMult * worstDd) {
            why = String.format("drawdown ₹%,.0f beyond %.1f × backtest worst ₹%,.0f", -maxDd, ddMult, worstDd);
        } else if (streakMax > 0 && streak >= streakMax) {
            why = streak + " losing trades in a row";
        } else if (mean0 > 0 && sigma > 0 && llr >= A) {
            why = String.format("SPRT: forward mean ≤ 0 accepted (LLR %.2f) after %d trades, net ₹%,.0f", llr, trades, net);
        }
        if (why != null) {
            paused = true;
            reason = why;
        }
        return why;
    }

    public void restore(Map<String, Object> m) {
        trades = ((Number) m.getOrDefault("trades", 0)).intValue();
        net = ((Number) m.getOrDefault("net", 0)).doubleValue();
        peak = ((Number) m.getOrDefault("peak", 0)).doubleValue();
        maxDd = ((Number) m.getOrDefault("maxDd", 0)).doubleValue();
        streak = ((Number) m.getOrDefault("streak", 0)).intValue();
        llr = ((Number) m.getOrDefault("llr", 0)).doubleValue();
        paused = Boolean.TRUE.equals(m.get("paused"));
        reason = (String) m.get("reason");
    }

    /** The account holder's un-pause: drawdown measured from now, streak and SPRT start again; trades and net stay. */
    public void unpause() {
        paused = false;
        reason = null;
        streak = 0;
        llr = 0;
        peak = net;
        maxDd = 0;
    }

    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("trades", trades);
        m.put("net", net);
        m.put("peak", peak);
        m.put("maxDd", maxDd);
        m.put("streak", streak);
        m.put("llr", llr);
        m.put("paused", paused);
        m.put("reason", reason);
        return m;
    }
}
