package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DayScheduleTest {

    private ProjectGenerator.Project project;
    private List<DaySchedule.Step> day;

    @BeforeEach
    void aHundredModulesAndTheSeed42Day(@TempDir Path dir) throws IOException {
        project = ProjectGenerator.generate(dir, 100);
        day = DaySchedule.build(project, 42);
    }

    private List<DaySchedule.Step> stepsOfKind(String kind) {
        return day.stream().filter(step -> step.kind().equals(kind)).toList();
    }

    @Test
    void aDayIsFiftyNumberedBuilds() {
        assertEquals(50, day.size());
        for (int i = 0; i < day.size(); i++) {
            assertEquals(i + 1, day.get(i).number());
        }
    }

    @Test
    void theMixIsTenNoChangeTwentySevenUpperTenMiddleAndThreeCore() {
        assertEquals(10, stepsOfKind(DaySchedule.NO_CHANGE).size());
        assertEquals(27, stepsOfKind(DaySchedule.UPPER).size());
        assertEquals(10, stepsOfKind(DaySchedule.MIDDLE).size());
        assertEquals(3, stepsOfKind(DaySchedule.CORE).size());
    }

    @Test
    void aNoChangeBuildEditsNothing() {
        for (DaySchedule.Step step : stepsOfKind(DaySchedule.NO_CHANGE)) {
            assertEquals(List.of(), step.modules());
        }
    }

    @Test
    void anUpperBuildEditsOneToThreeDifferentModulesFromTheTopTwoLayers() {
        List<String> upperLayers = new ArrayList<>(project.layer(3));
        upperLayers.addAll(project.layer(4));
        for (DaySchedule.Step step : stepsOfKind(DaySchedule.UPPER)) {
            assertTrue(step.modules().size() >= 1 && step.modules().size() <= 3, step.toString());
            assertEquals(step.modules().size(), new HashSet<>(step.modules()).size(), "duplicates in " + step);
            assertTrue(upperLayers.containsAll(step.modules()), step.toString());
        }
    }

    @Test
    void aMiddleBuildEditsOneModuleFromTheMiddleLayer() {
        for (DaySchedule.Step step : stepsOfKind(DaySchedule.MIDDLE)) {
            assertEquals(1, step.modules().size());
            assertTrue(project.layer(2).contains(step.modules().get(0)), step.toString());
        }
    }

    @Test
    void aCoreBuildEditsOneModuleFromTheBottomLayer() {
        for (DaySchedule.Step step : stepsOfKind(DaySchedule.CORE)) {
            assertEquals(1, step.modules().size());
            assertTrue(project.layer(0).contains(step.modules().get(0)), step.toString());
        }
    }

    @Test
    void theSameSeedGivesTheSameDayAndAnotherSeedGivesAnotherOne() {
        assertEquals(day, DaySchedule.build(project, 42));
        assertNotEquals(day, DaySchedule.build(project, 43));
    }

    @Test
    void theKindsAreMixedThroughTheDayNotGroupedTogether() {
        List<String> kinds = day.stream().map(DaySchedule.Step::kind).toList();
        int changes = 0;
        for (int i = 1; i < kinds.size(); i++) {
            if (!kinds.get(i).equals(kinds.get(i - 1))) {
                changes++;
            }
        }
        // Grouped by kind there would be only 3 changes. A shuffled day has many more.
        assertTrue(changes >= 10, "only " + changes + " changes of kind: " + kinds);
    }
}
