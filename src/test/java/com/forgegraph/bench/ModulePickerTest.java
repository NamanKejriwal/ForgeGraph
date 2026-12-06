package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModulePickerTest {

    /** The diamond from ProjectGeneratorTest. Dependents: a has 3 (b, c, d), b has 1, c has 1, d and e have none. */
    private static ProjectGenerator.Project diamond() {
        return ProjectGeneratorTest.diamond();
    }

    private static List<String> hundredNames() {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            names.add(String.format("t%03d", i));
        }
        return names;
    }

    // ---- best case: fewest dependents first ----

    @Test
    void fewestDependentsComeFirstAndTiesGoByName() {
        assertEquals(List.of("d", "e", "b"), ModulePicker.fewestDependentsFirst(diamond(), 3));
        assertEquals(List.of("d", "e", "b", "c", "a"), ModulePicker.fewestDependentsFirst(diamond(), 5));
    }

    @Test
    void pickingNothingGivesAnEmptyList() {
        assertEquals(List.of(), ModulePicker.fewestDependentsFirst(diamond(), 0));
        assertEquals(List.of(), ModulePicker.random(hundredNames(), 0, new Random(42)));
    }

    @Test
    void theBestCaseOfAHundredModulesTakesTheTopLayerFirstThenGoesDown(@TempDir Path dir) throws IOException {
        ProjectGenerator.Project project = ProjectGenerator.generate(dir, 100);

        assertEquals(project.layer(4), ModulePicker.fewestDependentsFirst(project, 20));

        List<String> twentyFive = ModulePicker.fewestDependentsFirst(project, 25);
        List<String> expected = new ArrayList<>(project.layer(4));
        expected.addAll(List.of("t060", "t061", "t062", "t063", "t064"));
        assertEquals(expected, twentyFive);
    }

    @Test
    void theBestCasePicksNothingDependsOnSoTheyRebuildOnlyThemselves(@TempDir Path dir) throws IOException {
        ProjectGenerator.Project project = ProjectGenerator.generate(dir, 100);

        for (int count : new int[] {1, 5, 10, 25, 50, 100}) {
            List<String> picks = ModulePicker.fewestDependentsFirst(project, count);
            assertEquals(count, project.expectedRebuild(new HashSet<>(picks)).size(), count + " picks");
        }
    }

    // ---- realistic case: random with a fixed seed ----

    @Test
    void seed42ShufflesAHundredModulesTheWayJshellDoes() {
        // Worked out separately with jshell: Collections.shuffle(names, new Random(42)), first five.
        assertEquals(List.of("t087", "t063", "t071", "t069", "t081"), ModulePicker.random(hundredNames(), 5, new Random(42)));
    }

    @Test
    void randomPicksAreDistinctAndTheRightSize() {
        for (int count : new int[] {1, 5, 10, 25, 50, 100}) {
            List<String> picks = ModulePicker.random(hundredNames(), count, new Random(42));
            assertEquals(count, picks.size());
            assertEquals(count, new HashSet<>(picks).size(), "duplicates among " + count + " picks");
        }
    }

    @Test
    void aBiggerPickStartsWithTheSmallerOneSoTheLevelsGrowOnTopOfEachOther() {
        List<String> five = ModulePicker.random(hundredNames(), 5, new Random(42));
        List<String> twentyFive = ModulePicker.random(hundredNames(), 25, new Random(42));

        assertEquals(five, twentyFive.subList(0, 5));
    }

    @Test
    void anotherSeedPicksOtherModules() {
        assertNotEquals(ModulePicker.random(hundredNames(), 5, new Random(42)),
                ModulePicker.random(hundredNames(), 5, new Random(43)));
    }

    @Test
    void randomPickingLeavesThePoolAlone() {
        List<String> pool = hundredNames();
        ModulePicker.random(pool, 10, new Random(42));

        assertEquals(hundredNames(), pool);
    }
}
