package com.forgegraph.graph;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * A directed dependency graph over target names, stored as two adjacency lists.
 *
 * <p>An edge {@code a -> b} means "a depends on b". The forward index answers "what does X depend on"
 * and the reverse index answers "what depends on X", both in O(1). Every list is sorted by name and
 * free of duplicates, so all results are deterministic regardless of input order.
 *
 * <p>This class does not validate acyclicity. Rejecting cycles is the responsibility of
 * {@link CycleDetector}, so the constructor accepts cyclic graphs; it only rejects dependencies on
 * targets that are not in the graph.
 */
public final class DependencyGraph {

    /** Forward index: target -> the targets it directly depends on. */
    private final Map<String, List<String>> dependencies;

    /** Reverse index: target -> the targets that directly depend on it. */
    private final Map<String, List<String>> dependents;

    private final List<String> targets;

    /**
     * @param dependencyMap every target mapped to its direct dependencies; every dependency must itself be a key
     * @throws GraphException if a dependency names a target that is not a key
     */
    public DependencyGraph(Map<String, ? extends Collection<String>> dependencyMap) {
        // TreeMap/TreeSet give sorted, duplicate-free adjacency lists.
        TreeMap<String, TreeSet<String>> forward = new TreeMap<>();
        for (Map.Entry<String, ? extends Collection<String>> entry : dependencyMap.entrySet()) {
            Objects.requireNonNull(entry.getValue(), "dependencies of " + entry.getKey());
            forward.put(entry.getKey(), new TreeSet<>(entry.getValue()));
        }

        TreeMap<String, TreeSet<String>> reverse = new TreeMap<>();
        for (String target : forward.keySet()) {
            reverse.put(target, new TreeSet<>());
        }
        for (Map.Entry<String, TreeSet<String>> entry : forward.entrySet()) {
            for (String dependency : entry.getValue()) {
                TreeSet<String> dependentsOfDependency = reverse.get(dependency);
                if (dependentsOfDependency == null) {
                    throw new GraphException(
                            "Unknown target '" + dependency + "' (dependency of '" + entry.getKey() + "')");
                }
                dependentsOfDependency.add(entry.getKey());
            }
        }

        this.dependencies = freeze(forward);
        this.dependents = freeze(reverse);
        this.targets = List.copyOf(forward.keySet());
    }

    private static Map<String, List<String>> freeze(TreeMap<String, TreeSet<String>> adjacency) {
        TreeMap<String, List<String>> frozen = new TreeMap<>();
        adjacency.forEach((target, neighbours) -> frozen.put(target, List.copyOf(neighbours)));
        return Collections.unmodifiableMap(frozen);
    }

    /** All targets, sorted by name. */
    public List<String> targets() {
        return targets;
    }

    public boolean contains(String target) {
        return dependencies.containsKey(target);
    }

    /** Direct dependencies of {@code target}, sorted by name. */
    public List<String> dependenciesOf(String target) {
        requireKnown(target);
        return dependencies.get(target);
    }

    /** Targets that directly depend on {@code target}, sorted by name. */
    public List<String> dependentsOf(String target) {
        requireKnown(target);
        return dependents.get(target);
    }

    /**
     * Every target reachable from {@code target} through the reverse index, i.e. all targets that depend
     * on it directly or indirectly, sorted by name. The queried target itself is excluded. This is a
     * plain reachability query (breadth-first, O(V + E)); it makes no attempt to detect or reject cycles.
     */
    public List<String> transitiveDependentsOf(String target) {
        requireKnown(target);
        Set<String> found = new TreeSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(target);
        while (!queue.isEmpty()) {
            for (String dependent : dependents.get(queue.poll())) {
                if (!dependent.equals(target) && found.add(dependent)) {
                    queue.add(dependent);
                }
            }
        }
        return List.copyOf(found);
    }

    /**
     * Every target that {@code target} depends on, directly or indirectly, sorted by name. The queried
     * target itself is excluded. This is the mirror image of {@link #transitiveDependentsOf}: a plain
     * reachability query over the forward index (breadth-first, O(V + E)) that does not detect cycles.
     */
    public List<String> transitiveDependenciesOf(String target) {
        requireKnown(target);
        Set<String> found = new TreeSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(target);
        while (!queue.isEmpty()) {
            for (String dependency : dependencies.get(queue.poll())) {
                if (!dependency.equals(target) && found.add(dependency)) {
                    queue.add(dependency);
                }
            }
        }
        return List.copyOf(found);
    }

    private void requireKnown(String target) {
        if (!dependencies.containsKey(target)) {
            throw new GraphException("Unknown target '" + target + "'");
        }
    }
}
