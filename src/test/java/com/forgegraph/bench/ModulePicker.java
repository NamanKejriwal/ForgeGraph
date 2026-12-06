package com.forgegraph.bench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/** Chooses which modules to edit for the "% changed" sweep and for the day of coding. */
final class ModulePicker {

    private ModulePicker() {
    }

    /**
     * Best case: the modules that the fewest other modules depend on come first, so a change drags in as little as
     * possible downstream. Modules with the same number of dependents go by name, so the answer never changes.
     */
    static List<String> fewestDependentsFirst(ProjectGenerator.Project project, int count) {
        List<String> modules = new ArrayList<>(project.dependencies().keySet());
        // expectedRebuild(m) holds m itself plus all its dependents, so its size orders modules the way we want.
        modules.sort(Comparator.comparingInt((String m) -> project.expectedRebuild(m).size())
                .thenComparing(Comparator.naturalOrder()));
        return modules.subList(0, count);
    }

    /**
     * Realistic case: {@code count} different modules from the pool, chosen at random. The same seed always gives the
     * same picks, and a bigger count starts with the picks of a smaller one.
     */
    static List<String> random(List<String> pool, int count, Random random) {
        List<String> shuffled = new ArrayList<>(pool);
        Collections.shuffle(shuffled, random);
        return shuffled.subList(0, count);
    }
}
