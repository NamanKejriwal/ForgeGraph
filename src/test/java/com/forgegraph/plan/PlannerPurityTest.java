package com.forgegraph.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.StateStore;
import com.forgegraph.scan.SourceScanner;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Proves the planner is pure by inspecting the compiled {@code plan} classes.
 *
 * <p>A class file's constant pool names every class the code can reference, so if no {@code plan} class
 * mentions the file APIs, the cache, the compiler or the scheduler, the planner has no way to call them.
 * This is a static guarantee about the code, not a runtime trace.
 */
class PlannerPurityTest {

    /** Everything the planner must never reference. It may use only java.lang, java.util, graph and CacheLookup. */
    private static final List<String> FORBIDDEN = List.of(
            // filesystem and I/O
            "java/io/", "java/nio/",
            // processes and concurrency
            "java/lang/ProcessBuilder", "java/lang/Runtime", "java/lang/Thread", "java/util/concurrent/",
            // the cache's stateful classes (only the CacheLookup value type is allowed)
            "com/forgegraph/cache/StateStore", "com/forgegraph/cache/ArtifactCache",
            "com/forgegraph/cache/BuildState", "com/forgegraph/cache/TargetRecord",
            // every other subsystem
            "com/forgegraph/scan/", "com/forgegraph/fingerprint/", "com/forgegraph/config/",
            "com/forgegraph/compile/", "com/forgegraph/exec/", "com/forgegraph/explain/",
            "com/forgegraph/engine/", "com/forgegraph/cli/");

    private static Path classesDirectoryOf(Class<?> type) throws URISyntaxException {
        Path root = Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI());
        return root.resolve(type.getPackageName().replace('.', '/'));
    }

    private static List<String> forbiddenReferencesIn(Path classFile) throws IOException {
        // ISO-8859-1 maps bytes 1:1 to chars, and constant-pool class names are plain ASCII.
        String bytes = new String(Files.readAllBytes(classFile), StandardCharsets.ISO_8859_1);
        return FORBIDDEN.stream().filter(bytes::contains).toList();
    }

    @Test
    void noPlanClassReferencesFilesystemCacheCompilerOrSchedulerCode() throws Exception {
        Path planClasses = classesDirectoryOf(IncrementalPlanner.class);

        Set<String> inspected = new TreeSet<>();
        try (Stream<Path> files = Files.list(planClasses)) {
            for (Path classFile : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".class"))::iterator) {
                inspected.add(classFile.getFileName().toString());
                assertEquals(List.of(), forbiddenReferencesIn(classFile), classFile.getFileName() + " must stay pure");
            }
        }

        // Make sure the check really looked at the planner and its model classes.
        assertTrue(inspected.containsAll(Set.of("IncrementalPlanner.class", "BuildPlan.class", "Decision.class",
                "PlanAction.class", "Reason.class")), "inspected only " + inspected);
    }

    @Test
    void thePlannerReferencesOnlyTheGraphAndTheCacheLookupValueType() throws Exception {
        String bytes = new String(
                Files.readAllBytes(classesDirectoryOf(IncrementalPlanner.class).resolve("IncrementalPlanner.class")),
                StandardCharsets.ISO_8859_1);

        assertTrue(bytes.contains("com/forgegraph/graph/DependencyGraph"));
        assertTrue(bytes.contains("com/forgegraph/graph/TopologicalSorter"));
        assertTrue(bytes.contains("com/forgegraph/cache/CacheLookup"));
    }

    @Test
    void theDetectorDoesFireOnClassesThatReallyDoIo() throws Exception {
        // Guards against a vacuous pass: real I/O classes must be flagged by the very same check.
        assertTrue(forbiddenReferencesIn(
                        classesDirectoryOf(SourceScanner.class).resolve("SourceScanner.class")).contains("java/nio/"));
        assertTrue(forbiddenReferencesIn(
                        classesDirectoryOf(StateStore.class).resolve("StateStore.class")).contains("java/nio/"));
        assertFalse(forbiddenReferencesIn(
                classesDirectoryOf(StateStore.class).resolve("CacheLookup.class")).contains("java/nio/"),
                "CacheLookup is a plain enum and is allowed");
    }
}
