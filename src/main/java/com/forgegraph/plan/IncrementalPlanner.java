package com.forgegraph.plan;

import com.forgegraph.cache.CacheLookup;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.TopologicalSorter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Decides, for every target, whether to BUILD or SKIP it.
 *
 * <p>This is a pure function of its inputs. It reads no files, touches no cache or state, compiles nothing and
 * starts no threads; the caller has already turned the current fingerprints and the previous build state into
 * one {@link CacheLookup} per target. The same inputs always give the same plan.
 *
 * <h2>Rules</h2>
 * <ol>
 *   <li>A target whose lookup is not {@link CacheLookup#HIT} must BUILD.</li>
 *   <li>Every target that depends on a BUILD target, directly or indirectly, must BUILD too. This walks the
 *       reverse dependency index breadth-first from all BUILD targets at once, O(V + E). When a source changed,
 *       the fingerprint chain (below) already gives every dependent a mismatch of its own; this walk is what
 *       also rebuilds the dependents of a target that is rebuilt only because its artifact is missing, and it keeps
 *       the rule true whatever a fingerprint happens to contain.</li>
 *   <li>Everything else is a HIT that nothing upstream disturbs, and is SKIPped.</li>
 * </ol>
 *
 * <h2>Which reason is reported</h2>
 * Several reasons can apply to one BUILD target; exactly one is reported:
 * <ol>
 *   <li>lookup {@code NO_ENTRY}: {@link Reason#NO_PREVIOUS_BUILD}</li>
 *   <li>lookup {@code ARTIFACT_MISSING}: {@link Reason#ARTIFACT_MISSING}</li>
 *   <li>a direct dependency is BUILD: {@link Reason#DEPENDENCY_REBUILT}, listing those dependencies</li>
 *   <li>lookup {@code FINGERPRINT_MISMATCH}: {@link Reason#FINGERPRINT_CHANGED}</li>
 * </ol>
 * The first two are facts about the target alone that hold whatever its dependencies do, so they are always
 * reported (after a first build or a cache wipe, every target says so instead of blaming its neighbours).
 * A fingerprint mismatch ranks below a rebuilt dependency because fingerprints include the fingerprints of
 * direct dependencies: whenever an upstream target changes, every dependent's fingerprint changes as well, and
 * "dependency X changed" explains that more usefully than "fingerprint changed". Only when no dependency is
 * being rebuilt is the target's own input blamed.
 *
 * <p>The plan lists targets in build order, that is topologically, with ties broken by name. A cyclic graph
 * cannot be planned.
 */
public final class IncrementalPlanner {

    private IncrementalPlanner() {
    }

    /**
     * @param graph        the dependency graph
     * @param fingerprints the current fingerprint of every target
     * @param lookups      the cache lookup result of every target, computed against those fingerprints
     * @return one decision per target, in build order
     * @throws IllegalArgumentException                   if {@code fingerprints} or {@code lookups} does not
     *                                                    cover exactly the targets of {@code graph}
     * @throws com.forgegraph.graph.GraphException        if the graph contains a cycle
     */
    public static BuildPlan plan(
            DependencyGraph graph, Map<String, String> fingerprints, Map<String, CacheLookup> lookups) {
        // Map.copyOf takes a snapshot and rejects null keys and values.
        Map<String, String> currentFingerprints = Map.copyOf(fingerprints);
        Map<String, CacheLookup> cacheResults = Map.copyOf(lookups);
        requireExactlyTheTargetsOf(graph, currentFingerprints.keySet(), "fingerprints");
        requireExactlyTheTargetsOf(graph, cacheResults.keySet(), "cache lookups");

        List<String> buildOrder = TopologicalSorter.sort(graph); // rejects cycles
        Set<String> toBuild = markTargetsToBuild(graph, buildOrder, cacheResults);

        List<Decision> decisions = new ArrayList<>();
        for (String target : buildOrder) {
            decisions.add(decide(graph, target, toBuild, cacheResults.get(target), currentFingerprints.get(target)));
        }
        return new BuildPlan(decisions);
    }

    /**
     * Rules 1 and 2: every non-HIT target, plus everything reachable from one through the reverse index.
     * The returned set is only ever queried with contains(), so its iteration order cannot affect the plan.
     */
    private static Set<String> markTargetsToBuild(
            DependencyGraph graph, List<String> buildOrder, Map<String, CacheLookup> lookups) {
        Set<String> toBuild = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String target : buildOrder) {
            if (lookups.get(target) != CacheLookup.HIT) {
                toBuild.add(target);
                queue.add(target);
            }
        }
        while (!queue.isEmpty()) {
            for (String dependent : graph.dependentsOf(queue.poll())) {
                if (toBuild.add(dependent)) {
                    queue.add(dependent);
                }
            }
        }
        return toBuild;
    }

    private static Decision decide(
            DependencyGraph graph, String target, Set<String> toBuild, CacheLookup lookup, String fingerprint) {
        if (!toBuild.contains(target)) {
            return new Decision(target, PlanAction.SKIP, Reason.CACHE_HIT, fingerprint, List.of());
        }
        return switch (lookup) {
            case NO_ENTRY -> build(target, Reason.NO_PREVIOUS_BUILD, fingerprint, List.of());
            case ARTIFACT_MISSING -> build(target, Reason.ARTIFACT_MISSING, fingerprint, List.of());
            case FINGERPRINT_MISMATCH, HIT -> {
                // dependenciesOf is sorted, so the causes are too.
                List<String> rebuiltDependencies =
                        graph.dependenciesOf(target).stream().filter(toBuild::contains).toList();
                if (!rebuiltDependencies.isEmpty()) {
                    yield build(target, Reason.DEPENDENCY_REBUILT, fingerprint, rebuiltDependencies);
                }
                if (lookup == CacheLookup.FINGERPRINT_MISMATCH) {
                    yield build(target, Reason.FINGERPRINT_CHANGED, fingerprint, List.of());
                }
                // A HIT is only marked for building because a dependency is; reaching here means rule 2 is broken.
                throw new IllegalStateException("'" + target + "' is a cache hit marked BUILD without a rebuilt dependency");
            }
        };
    }

    private static Decision build(String target, Reason reason, String fingerprint, List<String> causes) {
        return new Decision(target, PlanAction.BUILD, reason, fingerprint, causes);
    }

    private static void requireExactlyTheTargetsOf(DependencyGraph graph, Set<String> keys, String what) {
        Set<String> missing = new TreeSet<>(graph.targets());
        missing.removeAll(keys);
        Set<String> unknown = new TreeSet<>(keys);
        unknown.removeAll(graph.targets());
        if (!missing.isEmpty() || !unknown.isEmpty()) {
            throw new IllegalArgumentException("The " + what + " must cover exactly the targets of the graph"
                    + (missing.isEmpty() ? "" : "; missing: " + missing)
                    + (unknown.isEmpty() ? "" : "; unknown: " + unknown));
        }
    }
}
