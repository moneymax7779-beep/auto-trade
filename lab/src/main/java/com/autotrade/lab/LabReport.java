package com.autotrade.lab;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-arm scorecard of closed structures: label, trades, net, PF, win rate, worst drawdown, guard state. */
public final class LabReport {

    /** One structure; {@code open} rows are counted, never added to the closed figures. */
    public record Row(String arm, String label, String book, String und, LocalDate day, double gross, double costs,
                      double net, String reason, boolean open) {
    }

    private LabReport() {
    }

    public static List<Row> rows(List<Structure> structures) {
        List<Row> out = new ArrayList<>();
        for (Structure s : structures) {
            boolean open = s.closedAt == null;
            out.add(new Row(s.arm, s.label.name(), s.book.name(), s.und, MarketState.istDate(s.openedAt),
                    open ? 0 : s.gross(), open ? 0 : s.costs(), open ? 0 : s.net(), open ? "OPEN" : s.reason, open));
        }
        return out;
    }

    /** Every structure (closed and open), one CSV line each, for trade-by-trade checks. */
    /** Defence snapshots, one row per open structure per minute (replays). */
    public static void snapshotsCsv(List<DefenceRisk.Snapshot> xs, java.nio.file.Path file) throws java.io.IOException {
        try (var w = java.nio.file.Files.newBufferedWriter(file)) {
            w.write("id,arm,und,at,spot,forward,atm_iv,delta,gamma,theta,vega,liq_value,estimated,realized,unrealized,"
                    + "max_loss,stress_worst,stress_cell,margin,short_dist_pct,short_dist_sigma,liquidity\n");
            for (DefenceRisk.Snapshot x : xs) {
                w.write(String.format(java.util.Locale.ROOT,
                        "%d,%s,%s,%s,%.2f,%.2f,%.4f,%.1f,%.4f,%.1f,%.1f,%.1f,%b,%.1f,%.1f,%.1f,%.1f,%s,%.1f,%.3f,%.3f,%s%n",
                        x.structureId(), x.arm(), x.und(), x.at(), x.spot(), x.forward(), x.atmIv(), x.delta(),
                        x.gamma(), x.theta(), x.vega(), x.liqValue(), x.estimated(), x.realized(), x.unrealized(),
                        x.maxLoss(), x.stressWorst(), x.stressCell(), x.margin(), x.shortDistPct(), x.shortDistSigma(),
                        x.liquidity()));
            }
        }
    }

    public static String csv(List<Structure> structures) {
        StringBuilder sb = new StringBuilder("id,arm,label,book,book_reason,und,expiry,opened,closed,reason,credit_pts,"
                + "max_loss_rs,gross,costs,net,legs,adjustments,settlement\n");
        for (Structure s : structures) {
            StringBuilder legs = new StringBuilder();
            for (Structure.Leg l : s.legs) {
                legs.append(l).append('@').append(l.entryPx).append('>').append(l.exitPx).append(' ');
            }
            boolean closed = s.closedAt != null;
            sb.append(String.join(",", String.valueOf(s.id), s.arm, s.label.name(), s.book.name(),
                    q(s.bookReason), s.und, String.valueOf(s.expiry),
                    String.valueOf(s.openedAt.atZone(com.autotrade.core.time.MarketTime.IST).toLocalDateTime()),
                    closed ? String.valueOf(s.closedAt.atZone(com.autotrade.core.time.MarketTime.IST).toLocalDateTime()) : "",
                    closed ? s.reason : "OPEN", String.format("%.2f", s.creditPts()), String.valueOf(s.meta.get("maxLossRs")),
                    closed ? String.format("%.0f", s.gross()) : "", closed ? String.format("%.0f", s.costs()) : "",
                    closed ? String.format("%.0f", s.net()) : "", q(legs.toString().trim()), q(String.join(" | ", s.adjustments)),
                    q(String.valueOf(s.meta.getOrDefault("settlement", ""))))).append('\n');
        }
        return sb.toString();
    }

    private static String q(String s) {
        return s == null ? "" : "\"" + s.replace("\"", "'") + "\"";
    }

    public static String render(List<Row> rows, Map<String, Map<String, Object>> guardStates, List<String> armOrder) {
        Map<String, List<Row>> byArm = new LinkedHashMap<>();
        armOrder.forEach(a -> byArm.put(a, new ArrayList<>()));
        rows.stream().sorted(Comparator.comparing(Row::day)).forEach(r -> byArm.computeIfAbsent(r.arm(), k -> new ArrayList<>()).add(r));
        StringBuilder sb = new StringBuilder();
        sb.append(String.format("%-22s %-16s %6s %6s %5s %11s %10s %6s %6s %11s %11s  %s%n", "arm", "label", "closed", "acct",
                "open", "net Rs", "per trade", "PF", "win%", "worst DD", "costs", "guard"));
        double total = 0, account = 0;
        for (Map.Entry<String, List<Row>> e : byArm.entrySet()) {
            List<Row> all = e.getValue();
            long openCount = all.stream().filter(Row::open).count();
            List<Row> rs = all.stream().filter(r -> !r.open()).toList();
            double net = 0, win = 0, loss = 0, costs = 0, peak = 0, dd = 0;
            int wins = 0, acct = 0;
            String label = all.isEmpty() ? "-" : all.getFirst().label();
            for (Row r : rs) {
                net += r.net();
                costs += r.costs();
                if (r.net() > 0) {
                    win += r.net();
                    wins++;
                } else {
                    loss -= r.net();
                }
                if ("PAPER_SELL".equals(r.book()) || "PAPER_FUT".equals(r.book())) {
                    acct++;
                    account += r.net();
                }
                peak = Math.max(peak, net);
                dd = Math.min(dd, net - peak);
            }
            total += net;
            Map<String, Object> g = guardStates.getOrDefault(e.getKey(), Map.of());
            String guard = Boolean.TRUE.equals(g.get("paused")) ? "PAUSED: " + g.get("reason")
                    : g.isEmpty() ? "" : String.format("ok (SPRT LLR %.2f, streak %s)",
                    ((Number) g.getOrDefault("llr", 0)).doubleValue(), g.getOrDefault("streak", 0));
            sb.append(String.format("%-22s %-16s %6d %6d %5d %,11.0f %,10.0f %6s %5.0f%% %,11.0f %,11.0f  %s%n", e.getKey(),
                    label, rs.size(), acct, openCount, net, rs.isEmpty() ? 0 : net / rs.size(),
                    loss == 0 ? (win > 0 ? "inf" : "-") : String.format("%.2f", win / loss),
                    rs.isEmpty() ? 0 : 100.0 * wins / rs.size(), dd, costs, guard));
        }
        sb.append(String.format("%-22s %-16s %6s %6s %5s %,11.0f   PAPER-SELL + PAPER-FUT books: what the pool booked%n",
                "ACCOUNT", "", "", "", "", account));
        sb.append(String.format("%-22s %-16s %6s %6s %5s %,11.0f   every arm, shadow and virtual included: not money%n",
                "ALL ARMS", "", "", "", "", total));
        sb.append("Closed structures only; drawdown is in opening order.\n");
        return sb.toString();
    }
}
