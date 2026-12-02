package com.autotrade.news;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.autotrade.config.ThresholdConfig;

/**
 * The NIFTY 50 stocks a headline names, with their index weight (news awareness, 2 Dec 2026): names from
 * config/news/nifty-stocks.vN.yaml, weights from the newest config/reference/weights/nifty-50-*.csv (official month-end
 * factsheets). Every NIFTY 50 stock has derivatives; the heavier the stock, the more its news can move the index.
 */
public final class Constituents {

    public record Stock(String symbol, Pattern names, double weight) {
    }

    private final List<Stock> stocks;
    private final String weightsAsOf;

    public Constituents(List<Stock> stocks, String weightsAsOf) {
        this.stocks = stocks.stream().sorted(Comparator.comparingDouble(Stock::weight).reversed()).toList();
        this.weightsAsOf = weightsAsOf;
    }

    public static final Constituents NONE = new Constituents(List.of(), "none");

    @SuppressWarnings("unchecked")
    public static Constituents load(Path namesFile, Path weightsDir) {
        ThresholdConfig c = ThresholdConfig.load(namesFile);
        Map<String, Double> weights = new HashMap<>();
        String asOf = "none";
        try (Stream<Path> files = Files.list(weightsDir)) {
            Path newest = files.filter(p -> p.getFileName().toString().matches("nifty-50-\\d{4}-\\d{2}-\\d{2}\\.csv"))
                    .max(Comparator.comparing(p -> p.getFileName().toString())).orElse(null);
            if (newest != null) {
                asOf = newest.getFileName().toString().replace("nifty-50-", "").replace(".csv", "");
                for (String line : Files.readAllLines(newest)) {
                    String[] f = line.split(",");
                    if (f.length >= 2 && !f[0].equals("symbol")) {
                        weights.put(f[0].trim(), Double.parseDouble(f[1].trim()));
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("index weights in " + weightsDir + " not readable: " + e.getMessage(), e);
        }
        List<Stock> out = new ArrayList<>();
        for (Object o : (List<Object>) c.get("stocks")) {
            Map<String, Object> m = (Map<String, Object>) o;
            String symbol = String.valueOf(m.get("symbol"));
            out.add(new Stock(symbol, Pattern.compile("(?i)(" + m.get("names") + ")"), weights.getOrDefault(symbol, 0.0)));
        }
        return new Constituents(out, asOf);
    }

    /** The stocks a text names, heaviest first. */
    public List<Stock> named(String text) {
        return stocks.stream().filter(s -> s.names().matcher(text).find()).toList();
    }

    public String weightsAsOf() {
        return weightsAsOf;
    }

    public int size() {
        return stocks.size();
    }
}
