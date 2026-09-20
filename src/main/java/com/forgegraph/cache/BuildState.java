package com.forgegraph.cache;

import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Immutable snapshot of everything recorded about previous builds: one {@link TargetRecord} per target.
 * Records are kept sorted by target name, so iteration and serialization order never vary.
 *
 * @param records target name to its record; each key must equal its record's name
 */
public record BuildState(Map<String, TargetRecord> records) {

    public BuildState {
        TreeMap<String, TargetRecord> sorted = new TreeMap<>();
        for (Map.Entry<String, TargetRecord> entry : records.entrySet()) {
            if (!entry.getKey().equals(entry.getValue().name())) {
                throw new IllegalArgumentException("Record stored under '" + entry.getKey()
                        + "' is named '" + entry.getValue().name() + "'");
            }
            sorted.put(entry.getKey(), entry.getValue());
        }
        records = Collections.unmodifiableMap(sorted);
    }

    public static BuildState empty() {
        return new BuildState(Map.of());
    }

    public Optional<TargetRecord> get(String target) {
        return Optional.ofNullable(records.get(target));
    }

    /** A copy of this state in which {@code record} replaces any existing record for the same target. */
    public BuildState with(TargetRecord record) {
        TreeMap<String, TargetRecord> updated = new TreeMap<>(records);
        updated.put(record.name(), record);
        return new BuildState(updated);
    }
}
