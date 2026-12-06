package com.forgegraph.bench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * A fixed list of 50 rebuilds that is meant to look like a normal workday. With the same seed it is always the same
 * list, so anyone can rerun it.
 *
 * <p>The mix: 10 builds with no change (rebuilding out of habit), 27 that edit 1 to 3 modules in the top two layers,
 * 10 that edit one module in the middle layer, and 3 that edit one module in the bottom layer. 5 percent of 50 is 2.5;
 * it is rounded up to 3, which is the harsher choice for ForgeGraph because a bottom-layer edit rebuilds the most.
 */
final class DaySchedule {

    static final String NO_CHANGE = "no change";
    static final String UPPER = "upper layers";
    static final String MIDDLE = "middle layer";
    static final String CORE = "core (bottom layer)";

    private static final int NO_CHANGE_BUILDS = 10;
    private static final int UPPER_BUILDS = 27;
    private static final int MIDDLE_BUILDS = 10;
    private static final int CORE_BUILDS = 3;

    /** One build of the day: its number (from 1), the kind of edit, and the modules edited before it. */
    record Step(int number, String kind, List<String> modules) {
    }

    private DaySchedule() {
    }

    static List<Step> build(ProjectGenerator.Project project, long seed) {
        Random random = new Random(seed);

        List<String> kinds = new ArrayList<>();
        kinds.addAll(Collections.nCopies(NO_CHANGE_BUILDS, NO_CHANGE));
        kinds.addAll(Collections.nCopies(UPPER_BUILDS, UPPER));
        kinds.addAll(Collections.nCopies(MIDDLE_BUILDS, MIDDLE));
        kinds.addAll(Collections.nCopies(CORE_BUILDS, CORE));
        Collections.shuffle(kinds, random);

        List<String> upperLayers = new ArrayList<>(project.layer(ProjectGenerator.LAYERS - 2));
        upperLayers.addAll(project.layer(ProjectGenerator.LAYERS - 1));

        List<Step> steps = new ArrayList<>();
        for (int i = 0; i < kinds.size(); i++) {
            String kind = kinds.get(i);
            List<String> picked = switch (kind) {
                case NO_CHANGE -> List.of();
                case UPPER -> ModulePicker.random(upperLayers, 1 + random.nextInt(3), random);
                case MIDDLE -> ModulePicker.random(project.layer(ProjectGenerator.LAYERS / 2), 1, random);
                default -> ModulePicker.random(project.layer(0), 1, random);
            };
            steps.add(new Step(i + 1, kind, picked.stream().sorted().toList()));
        }
        return steps;
    }
}
