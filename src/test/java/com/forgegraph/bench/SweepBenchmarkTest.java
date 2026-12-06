package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class SweepBenchmarkTest {

    private static SweepBenchmark.Level level(int percent, long forgegraphMs, long javacMs) {
        return new SweepBenchmark.Level(percent, forgegraphMs, javacMs);
    }

    @Test
    void theBreakEvenIsTheRangeBetweenTheLastLevelThatWonAndTheFirstThatDidNot() {
        List<SweepBenchmark.Level> levels = List.of(
                level(0, 100, 700), level(1, 200, 700), level(25, 500, 700), level(50, 650, 700), level(100, 900, 700));

        assertEquals("between 50% and 100%", SweepBenchmark.breakEven(levels));
    }

    @Test
    void anEqualTimeCountsAsNoLongerFaster() {
        List<SweepBenchmark.Level> levels = List.of(level(0, 100, 700), level(10, 400, 700), level(25, 700, 700));

        assertEquals("between 10% and 25%", SweepBenchmark.breakEven(levels));
    }

    @Test
    void itSaysSoWhenForgeGraphWasFasterAtEveryLevel() {
        List<SweepBenchmark.Level> levels = List.of(level(0, 100, 700), level(50, 600, 700), level(100, 650, 700));

        assertEquals("never: ForgeGraph was faster at every measured level, up to 100%", SweepBenchmark.breakEven(levels));
    }

    @Test
    void itSaysSoWhenForgeGraphWasNotFasterEvenAtTheLowestLevel() {
        List<SweepBenchmark.Level> levels = List.of(level(0, 800, 700), level(50, 900, 700));

        assertEquals("already slower at the lowest measured level, 0%", SweepBenchmark.breakEven(levels));
    }

    @Test
    void theLevelsAreReadInOrderOfPercentEvenIfTheyAreGivenOutOfOrder() {
        List<SweepBenchmark.Level> levels = List.of(level(100, 900, 700), level(0, 100, 700), level(50, 650, 700));

        assertEquals("between 50% and 100%", SweepBenchmark.breakEven(levels));
    }
}
