package com.autotrade.lab;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Where the lab records structures, events and state. {@link Memory} for tests and dry runs; LabStore for lab.* tables. */
public interface LabSink {

    /** A new structure was opened; returns its id. */
    long opened(Structure s);

    /** A structure changed (leg added or closed, book) or closed. */
    void updated(Structure s);

    void event(Instant at, String arm, String und, String kind, Map<String, Object> detail);

    /** Persist arm memory + guard state (live only). */
    void saveState(String key, Map<String, Object> state);

    Map<String, Object> loadState(String key);

    /** Open structures to restore on a live start. */
    List<Structure> openStructures();

    /** One defence risk snapshot (an open structure at one minute). */
    default void snapshot(DefenceRisk.Snapshot s) {
    }

    default void flush() {
    }

    default void runEnded(LocalDate lastSession) {
    }

    final class Memory implements LabSink {
        private final AtomicLong ids = new AtomicLong();
        public final List<Structure> structures = new ArrayList<>();
        public final List<String> events = new ArrayList<>();
        public final Map<String, Map<String, Object>> states = new java.util.HashMap<>();
        public final List<DefenceRisk.Snapshot> snapshots = new ArrayList<>();

        @Override
        public void snapshot(DefenceRisk.Snapshot s) {
            snapshots.add(s);
        }

        @Override
        public long opened(Structure s) {
            structures.add(s);
            return ids.incrementAndGet();
        }

        @Override
        public void updated(Structure s) {
        }

        @Override
        public void event(Instant at, String arm, String und, String kind, Map<String, Object> detail) {
            events.add(at + " " + arm + " " + und + " " + kind + " " + detail);
        }

        @Override
        public void saveState(String key, Map<String, Object> state) {
            states.put(key, state);
        }

        @Override
        public Map<String, Object> loadState(String key) {
            return states.getOrDefault(key, Map.of());
        }

        @Override
        public List<Structure> openStructures() {
            return List.of();
        }
    }
}
