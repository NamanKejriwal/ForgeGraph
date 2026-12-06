package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class DayBenchmarkTest {

    @Test
    void theSummaryLineSaysHowMuchTimeWasSavedWhenForgeGraphWins() {
        assertEquals("50 builds: ForgeGraph 18.2 s total vs plain javac 38.5 s total (2.1× / 20.3 s saved)",
                DayBenchmark.summary(50, 18_200, 38_500));
    }

    @Test
    void theSummaryLineSaysSlowerWhenForgeGraphLoses() {
        assertEquals("50 builds: ForgeGraph 40.0 s total vs plain javac 30.0 s total (0.8× / 10.0 s slower)",
                DayBenchmark.summary(50, 40_000, 30_000));
    }
}
