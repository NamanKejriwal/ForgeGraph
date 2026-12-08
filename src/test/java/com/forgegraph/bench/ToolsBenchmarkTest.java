package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ToolsBenchmarkTest {

    @Test
    void aModuleCountsAsRecompiledWhenItsClassFilesAreNewerOrNew() {
        Map<String, Long> before = Map.of("a", 100L, "b", 100L, "c", -1L, "d", -1L);
        Map<String, Long> after = Map.of("a", 100L, "b", 250L, "c", 250L, "d", -1L);

        assertEquals(Set.of("b", "c"), ToolsBenchmark.recompiled(before, after));
    }

    @Test
    void nothingCountsAsRecompiledWhenNoClassFileChanged() {
        Map<String, Long> stamps = Map.of("a", 100L, "b", 200L);

        assertEquals(Set.of(), ToolsBenchmark.recompiled(stamps, stamps));
    }

    @Test
    void theTotalLineGivesTheMedianDayFirstAndThenEveryDayInOrder() {
        assertEquals("Maven: 70.5 s (days: 70.5, 68.0, 91.2)",
                ToolsBenchmark.totalLine("Maven", List.of(70_500L, 68_000L, 91_200L)));
    }
}
