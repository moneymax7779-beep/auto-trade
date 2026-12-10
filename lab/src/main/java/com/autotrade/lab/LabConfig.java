package com.autotrade.lab;

import com.autotrade.lab.arms.FuturesArm;
import com.autotrade.lab.arms.OptionSellArm;
import com.autotrade.config.ThresholdConfig;

import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the arms, their guards and the pool guard from a versioned lab file (config/lab/lab.vN.yaml). */
public final class LabConfig {

    public final ThresholdConfig file;
    public final List<Arm> arms = new ArrayList<>();
    public final Map<String, ArmGuard> guards = new LinkedHashMap<>();
    public final Map<String, Map<String, Object>> armSpecs = new LinkedHashMap<>();

    public LabConfig(ThresholdConfig file) {
        this.file = file;
        @SuppressWarnings("unchecked")
        List<String> unds = (List<String>) file.get("underlyings");
        Map<String, Integer> steps = new LinkedHashMap<>();
        file.getMap("steps").forEach((k, v) -> steps.put(k, ((Number) v).intValue()));
        double ddMult = file.getDouble("arm_guard.dd_mult");
        int streakSell = file.getInt("arm_guard.streak_selling");
        int streakFut = file.getInt("arm_guard.streak_futures");
        for (Object o : (List<?>) file.get("arms")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> a = (Map<String, Object>) o;
            String id = str(a, "id", null);
            Structure.Label label = Structure.Label.valueOf(str(a, "label", "RESEARCH_FAILED"));
            @SuppressWarnings("unchecked")
            List<String> on = a.containsKey("underlyings") ? (List<String>) a.get("underlyings") : unds;
            boolean enabled = !Boolean.FALSE.equals(a.get("enabled"));
            String type = str(a, "type", null);
            Arm arm;
            if ("option_sell".equals(type)) {
                arm = new OptionSellArm(new OptionSellArm.Params(id, label, enabled ? on : List.of(),
                        OptionSellArm.Shape.valueOf(str(a, "shape", null)), num(a, "short_pct", 0), num(a, "wing_pct", 0),
                        Boolean.TRUE.equals(a.get("oi_wall")), (int) num(a, "sessions_before", 4),
                        Boolean.TRUE.equals(a.get("expiry_day")), LocalTime.parse(str(a, "entry", "10:00")),
                        a.get("take_profit_pct") == null ? null : num(a, "take_profit_pct", 0),
                        a.get("stop_mult") == null ? null : num(a, "stop_mult", 0),
                        a.get("close_by") == null ? null : LocalTime.parse(str(a, "close_by", null)),
                        Boolean.TRUE.equals(a.get("recenter")), Boolean.TRUE.equals(a.get("roll_untested")),
                        Boolean.TRUE.equals(a.get("hedge")), Boolean.TRUE.equals(a.get("expiry_derisk")),
                        Boolean.TRUE.equals(a.get("event_guard")), (int) num(a, "lots", 1), steps,
                        (int) num(a, "entry_window_min", 5)));
            } else if ("futures".equals(type)) {
                arm = new FuturesArm(new FuturesArm.Params(id, label, on,
                        FuturesArm.Rule.valueOf(str(a, "rule", null)), (int) num(a, "lots", 1), num(a, "stop_pct", 0),
                        enabled));
            } else {
                throw new IllegalArgumentException("lab arm " + id + ": unknown type " + type);
            }
            arms.add(arm);
            armSpecs.put(id, a);
            @SuppressWarnings("unchecked")
            Map<String, Object> g = a.get("guard") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
            guards.put(id, new ArmGuard(num(g, "mean", 0), num(g, "sd", 0), num(g, "worst_dd", 0), ddMult,
                    arm.selling() ? streakSell : streakFut));
        }
    }

    public static LabConfig load(Path path) {
        return new LabConfig(ThresholdConfig.load(path));
    }

    public PoolGuard pool() {
        return new PoolGuard(file);
    }

    private static String str(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return v == null ? def : String.valueOf(v);
    }

    private static double num(Map<String, Object> m, String k, double def) {
        Object v = m.get(k);
        return v instanceof Number n ? n.doubleValue() : v == null ? def : Double.parseDouble(String.valueOf(v));
    }
}
