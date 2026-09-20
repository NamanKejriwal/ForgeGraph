package com.forgegraph.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class BuildStateTest {

    static TargetRecord record(String name, String fingerprint) {
        return new TargetRecord(name, fingerprint, "artifacts/" + name, TargetRecord.Status.SUCCESS);
    }

    @Test
    void emptyStateHasNoRecords() {
        assertTrue(BuildState.empty().records().isEmpty());
        assertEquals(Optional.empty(), BuildState.empty().get("core"));
    }

    @Test
    void withAddsARecordWithoutChangingTheOriginal() {
        BuildState empty = BuildState.empty();

        BuildState updated = empty.with(record("core", "f1"));

        assertEquals(Optional.of(record("core", "f1")), updated.get("core"));
        assertTrue(empty.records().isEmpty());
    }

    @Test
    void withReplacesTheRecordOfTheSameTarget() {
        BuildState state = BuildState.empty().with(record("core", "f1")).with(record("core", "f2"));

        assertEquals(1, state.records().size());
        assertEquals("f2", state.get("core").orElseThrow().fingerprint());
    }

    @Test
    void recordsAreSortedByNameWhateverTheInsertionOrder() {
        BuildState state = BuildState.empty().with(record("service", "s")).with(record("core", "c")).with(record("model", "m"));

        assertEquals(List.of("core", "model", "service"), List.copyOf(state.records().keySet()));
    }

    @Test
    void equalStatesBuiltInDifferentOrdersAreEqual() {
        BuildState one = BuildState.empty().with(record("a", "1")).with(record("b", "2"));
        BuildState two = BuildState.empty().with(record("b", "2")).with(record("a", "1"));

        assertEquals(one, two);
    }

    @Test
    void recordsMapIsImmutable() {
        BuildState state = BuildState.empty().with(record("core", "f1"));

        assertThrows(UnsupportedOperationException.class, () -> state.records().clear());
    }

    @Test
    void mapKeyMustMatchTheRecordName() {
        Map<String, TargetRecord> mismatched = new LinkedHashMap<>();
        mismatched.put("wrong", record("core", "f1"));

        assertThrows(IllegalArgumentException.class, () -> new BuildState(mismatched));
    }

    @Test
    void targetRecordRejectsBlankFields() {
        assertThrows(IllegalArgumentException.class,
                () -> new TargetRecord(" ", "f", "artifacts/x", TargetRecord.Status.SUCCESS));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetRecord("x", "", "artifacts/x", TargetRecord.Status.SUCCESS));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetRecord("x", "f", null, TargetRecord.Status.SUCCESS));
        assertThrows(NullPointerException.class, () -> new TargetRecord("x", "f", "artifacts/x", null));
    }
}
