package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The expected-rebuild-set logic and the layer lookup that the sweep and the day rely on. */
class ProjectGeneratorTest {

    /** A hand-made diamond, so the answers can be read off the picture: a <- b, a <- c, b and c <- d; e stands alone. */
    static ProjectGenerator.Project diamond() {
        Map<String, List<String>> dependencies = new LinkedHashMap<>();
        dependencies.put("a", List.of());
        dependencies.put("b", List.of("a"));
        dependencies.put("c", List.of("a"));
        dependencies.put("d", List.of("b", "c"));
        dependencies.put("e", List.of());
        return new ProjectGenerator.Project(Path.of("unused"), dependencies, "d", "a");
    }

    @Test
    void changingNothingRebuildsNothing() {
        assertEquals(Set.of(), diamond().expectedRebuild(Set.of()));
    }

    @Test
    void aChangedModuleRebuildsItselfAndEverythingDownstreamOfIt() {
        assertEquals(Set.of("b", "d"), diamond().expectedRebuild(Set.of("b")));
    }

    @Test
    void aModuleNothingDependsOnRebuildsOnlyItself() {
        assertEquals(Set.of("e"), diamond().expectedRebuild(Set.of("e")));
        assertEquals(Set.of("d"), diamond().expectedRebuild(Set.of("d")));
    }

    @Test
    void severalChangedModulesRebuildTheUnionWithNothingCountedTwice() {
        assertEquals(Set.of("b", "c", "d"), diamond().expectedRebuild(Set.of("b", "c")));
        assertEquals(Set.of("a", "b", "c", "d", "e"), diamond().expectedRebuild(Set.of("a", "e")));
    }

    @Test
    void layersAreSlicedInGenerationOrder(@TempDir Path dir) throws IOException {
        ProjectGenerator.Project project = ProjectGenerator.generate(dir, 10);

        assertEquals(List.of("t000", "t001"), project.layer(0));
        assertEquals(List.of("t004", "t005"), project.layer(2));
        assertEquals(List.of("t008", "t009"), project.layer(4));
    }

    @Test
    void aHundredModulesAreFiveLayersOfTwentyThatCoverEveryModuleOnce(@TempDir Path dir) throws IOException {
        ProjectGenerator.Project project = ProjectGenerator.generate(dir, 100);

        assertEquals(20, project.layer(2).size());
        assertEquals("t040", project.layer(2).get(0));
        assertEquals("t059", project.layer(2).get(19));
        List<String> everyLayer = new ArrayList<>();
        for (int layer = 0; layer < ProjectGenerator.LAYERS; layer++) {
            everyLayer.addAll(project.layer(layer));
        }
        assertEquals(new ArrayList<>(project.dependencies().keySet()), everyLayer);
    }
}
