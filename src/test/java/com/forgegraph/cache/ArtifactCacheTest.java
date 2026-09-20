package com.forgegraph.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ArtifactCacheTest {

    private static final String STAMP = ".forgegraph-fingerprint";

    @TempDir
    Path root;

    Path cacheDir;
    ArtifactCache cache;
    StateStore store;

    @BeforeEach
    void setUp() {
        cacheDir = root.resolve(".forgegraph");
        cache = new ArtifactCache(cacheDir);
        store = new StateStore(cacheDir);
    }

    // ---- helpers ----

    /** Stages {@code target} and writes one fake class file per name, as a compiler would. */
    private Path stageWith(String target, String... classFiles) throws IOException {
        Path staging = cache.stage(target);
        for (String name : classFiles) {
            Path file = staging.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "bytecode of " + name);
        }
        return staging;
    }

    /** A complete successful build: stage, "compile", promote. Returns the record to save. */
    private TargetRecord build(String target, String fingerprint, String... classFiles) throws IOException {
        stageWith(target, classFiles);
        return cache.promote(target, fingerprint);
    }

    /** relative path (with '/') to content, for every regular file below {@code dir}. */
    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(dir.relativize(path).toString().replace('\\', '/'), Files.readString(path));
                }
            }
        }
        return files;
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    private static BuildState stateOf(TargetRecord... records) {
        BuildState state = BuildState.empty();
        for (TargetRecord record : records) {
            state = state.with(record);
        }
        return state;
    }

    // ---- paths and layout ----

    @Test
    void artifactDirectoryIsUnderArtifactsAndNamedAfterTheTarget() {
        assertEquals(cacheDir.resolve("artifacts").resolve("core"), cache.artifactDir("core"));
    }

    @Test
    void stageCreatesAnEmptyDirectoryUnderStaging() throws IOException {
        Path staging = cache.stage("core");

        assertEquals(cacheDir.resolve("staging").resolve("core"), staging);
        assertTrue(Files.isDirectory(staging));
        try (Stream<Path> entries = Files.list(staging)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void stageDeletesLeftoversFromAnInterruptedBuild() throws IOException {
        stageWith("core", "Leftover.class", "pkg/Partial.class");

        Path staging = cache.stage("core");

        assertEquals(Map.of(), snapshot(staging));
    }

    @Test
    void buildCreatesTheCacheDirectoriesAndStateFile() throws IOException {
        assertFalse(Files.exists(cacheDir));

        TargetRecord record = build("core", "f1", "A.class");
        store.save(stateOf(record));

        assertTrue(Files.isDirectory(cacheDir.resolve("artifacts/core")));
        assertTrue(Files.isRegularFile(cacheDir.resolve("state.json")));
    }

    // ---- promotion ----

    @Test
    void promoteMovesStagedOutputToTheArtifactDirectory() throws IOException {
        stageWith("core", "A.class", "com/acme/B.class");

        TargetRecord record = cache.promote("core", "f1");

        assertEquals(
                Map.of("A.class", "bytecode of A.class", "com/acme/B.class", "bytecode of com/acme/B.class", STAMP, "f1"),
                snapshot(cache.artifactDir("core")));
        assertFalse(Files.exists(cacheDir.resolve("staging/core")), "the staging directory must be gone");
        assertEquals(new TargetRecord("core", "f1", "artifacts/core", TargetRecord.Status.SUCCESS), record);
    }

    @Test
    void promoteReplacesThePreviousArtifactCompletely() throws IOException {
        build("core", "f1", "Old.class", "shared/Both.class");

        stageWith("core", "New.class", "shared/Both.class");
        cache.promote("core", "f2");

        Map<String, String> artifact = snapshot(cache.artifactDir("core"));
        assertEquals(List.of(STAMP, "New.class", "shared/Both.class"), List.copyOf(artifact.keySet()));
        assertEquals("f2", artifact.get(STAMP));
    }

    @Test
    void anArtifactWithNoClassFilesCanStillBePromotedAndReused() throws IOException {
        // e.g. a target that only contains package-info.java compiles to nothing.
        TargetRecord record = build("empty", "f1");

        assertEquals(CacheLookup.HIT, cache.lookup(stateOf(record), "empty", "f1"));
    }

    @Test
    void promoteWithNothingStagedFailsAndKeepsTheExistingArtifact() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        Map<String, String> before = snapshot(cache.artifactDir("core"));

        assertThrows(IllegalStateException.class, () -> cache.promote("core", "f2"));

        assertEquals(before, snapshot(cache.artifactDir("core")));
        assertEquals(CacheLookup.HIT, cache.lookup(stateOf(record), "core", "f1"));
    }

    @Test
    void promoteWithABlankFingerprintFailsAndKeepsTheExistingArtifact() throws IOException {
        build("core", "f1", "A.class");
        Map<String, String> before = snapshot(cache.artifactDir("core"));
        stageWith("core", "B.class");

        assertThrows(IllegalArgumentException.class, () -> cache.promote("core", " "));

        assertEquals(before, snapshot(cache.artifactDir("core")));
    }

    // ---- lookup outcomes ----

    @Test
    void noStateEntryIsNoEntry() {
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(BuildState.empty(), "core", "f1"));
    }

    @Test
    void firstBuildWithNoStateFileAtAllIsNoEntry() {
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", "f1"));
    }

    @Test
    void matchingFingerprintAndIntactArtifactIsAHit() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");

        assertEquals(CacheLookup.HIT, cache.lookup(stateOf(record), "core", "f1"));
    }

    @Test
    void differentFingerprintIsAMismatchEvenThoughTheArtifactExists() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");

        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(stateOf(record), "core", "f2"));
    }

    @Test
    void deletedArtifactWithValidMetadataIsArtifactMissing() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        BuildState state = stateOf(record);
        deleteTree(cache.artifactDir("core"));

        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(state, "core", "f1"));
    }

    @Test
    void metadataAloneIsNeverEnoughWhenThereIsNoArtifactsDirectoryAtAll() {
        BuildState state = stateOf(new TargetRecord("core", "f1", "artifacts/core", TargetRecord.Status.SUCCESS));

        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(state, "core", "f1"));
    }

    @Test
    void emptyArtifactDirectoryIsArtifactMissing() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        deleteTree(cache.artifactDir("core"));
        Files.createDirectories(cache.artifactDir("core")); // exists, but nothing in it

        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(stateOf(record), "core", "f1"));
    }

    @Test
    void artifactWithoutItsStampIsArtifactMissing() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        Files.delete(cache.artifactDir("core").resolve(STAMP));

        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(stateOf(record), "core", "f1"));
    }

    @Test
    void artifactStampedWithAnotherFingerprintIsArtifactMissing() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        Files.writeString(cache.artifactDir("core").resolve(STAMP), "somebody-else");

        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(stateOf(record), "core", "f1"));
    }

    @Test
    void artifactPathThatIsAFileIsArtifactMissing() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        deleteTree(cache.artifactDir("core"));
        Files.writeString(cache.artifactDir("core"), "a file, not a directory");

        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(stateOf(record), "core", "f1"));
    }

    @ParameterizedTest(name = "record path {0}")
    @ValueSource(strings = {"artifacts/model", "../outside", "/etc", "artifacts/core/", "core"})
    void recordThatDoesNotPointAtTheTargetsOwnArtifactIsNotTrusted(String recordedPath) throws IOException {
        build("core", "f1", "A.class"); // a perfectly valid artifact for core exists...
        build("model", "f1", "B.class");
        BuildState state = stateOf(new TargetRecord("core", "f1", recordedPath, TargetRecord.Status.SUCCESS));

        // ...but the record does not point at it, so it cannot be verified as core's.
        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(state, "core", "f1"));
    }

    @Test
    void artifactPromotedButNeverRecordedCannotBeReusedAfterRevertingTheSources() throws IOException {
        // Crash window: promote() succeeded for fingerprint f2, but state.json was never updated and still says f1.
        TargetRecord recordForF1 = build("core", "f1", "A.class");
        stageWith("core", "A.class");
        cache.promote("core", "f2");
        BuildState staleState = stateOf(recordForF1);

        // Sources reverted to the f1 version: the record matches, but the artifact on disk is the f2 build.
        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(staleState, "core", "f1"));
        // Sources still at f2: the record does not match.
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(staleState, "core", "f2"));
    }

    @Test
    void corruptStateFileMeansNoEntryEvenThoughTheArtifactIsOnDisk() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        store.save(stateOf(record));
        Files.writeString(cacheDir.resolve("state.json"), "corrupt {{{");

        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", "f1"));
        assertTrue(Files.isDirectory(cache.artifactDir("core")), "the artifact is still there, but must not be reused");
    }

    // ---- failed / partial builds ----

    @Test
    void discardedFailedBuildDoesNotReplaceAValidArtifact() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        Map<String, String> before = snapshot(cache.artifactDir("core"));

        stageWith("core", "Half.class"); // compilation wrote something, then failed
        cache.discard("core");

        assertEquals(before, snapshot(cache.artifactDir("core")));
        assertFalse(Files.exists(cacheDir.resolve("staging/core")));
        BuildState state = stateOf(record);
        assertEquals(CacheLookup.HIT, cache.lookup(state, "core", "f1"), "the old build is still valid");
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(state, "core", "f2"), "the new one was never recorded");
    }

    @Test
    void abandonedStagingFromACrashDoesNotAffectTheValidArtifact() throws IOException {
        TargetRecord record = build("core", "f1", "A.class");
        Map<String, String> before = snapshot(cache.artifactDir("core"));

        stageWith("core", "Partial.class"); // process killed here: neither promote nor discard runs

        assertEquals(before, snapshot(cache.artifactDir("core")));
        assertEquals(CacheLookup.HIT, cache.lookup(stateOf(record), "core", "f1"));
        assertEquals(Map.of(), snapshot(cache.stage("core")), "the next build starts from a clean staging directory");
    }

    @Test
    void failedFirstBuildLeavesNoArtifactAndNoRecord() throws IOException {
        stageWith("core", "Half.class");
        cache.discard("core");

        assertFalse(Files.exists(cache.artifactDir("core")));
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", "f1"));
    }

    @Test
    void discardWithNothingStagedDoesNothing() {
        cache.discard("core");

        assertFalse(Files.exists(cacheDir.resolve("staging/core")));
    }

    // ---- multiple targets ----

    @Test
    void targetsAreIsolatedFromEachOther() throws IOException {
        TargetRecord core = build("core", "same", "A.class");
        TargetRecord model = build("model", "same", "B.class"); // same fingerprint on purpose
        BuildState state = stateOf(core, model);

        assertEquals(Map.of("A.class", "bytecode of A.class", STAMP, "same"), snapshot(cache.artifactDir("core")));
        assertEquals(Map.of("B.class", "bytecode of B.class", STAMP, "same"), snapshot(cache.artifactDir("model")));

        deleteTree(cache.artifactDir("model"));

        assertEquals(CacheLookup.HIT, cache.lookup(state, "core", "same"));
        assertEquals(CacheLookup.ARTIFACT_MISSING, cache.lookup(state, "model", "same"));
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(state, "service", "same"));
    }

    @Test
    void stagingAndDiscardingOneTargetDoesNotTouchAnother() throws IOException {
        stageWith("core", "A.class");
        stageWith("model", "B.class");

        cache.discard("core");

        assertFalse(Files.exists(cacheDir.resolve("staging/core")));
        assertEquals(Map.of("B.class", "bytecode of B.class"), snapshot(cacheDir.resolve("staging/model")));
    }

    @Test
    void rebuildingOneTargetLeavesTheOthersHittable() throws IOException {
        TargetRecord core = build("core", "c1", "A.class");
        TargetRecord model = build("model", "m1", "B.class");
        BuildState state = stateOf(core, model);

        TargetRecord rebuiltModel = build("model", "m2", "B2.class");
        BuildState updated = state.with(rebuiltModel);

        assertEquals(CacheLookup.HIT, cache.lookup(updated, "core", "c1"));
        assertEquals(CacheLookup.HIT, cache.lookup(updated, "model", "m2"));
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(updated, "model", "m1"));
    }

    // ---- determinism ----

    @Test
    void repeatedLookupsGiveTheSameAnswer() throws IOException {
        BuildState state = stateOf(build("core", "f1", "A.class"));

        for (int i = 0; i < 3; i++) {
            assertEquals(CacheLookup.HIT, cache.lookup(state, "core", "f1"));
            assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(state, "core", "other"));
            assertEquals(CacheLookup.NO_ENTRY, cache.lookup(state, "model", "f1"));
        }
    }

    @Test
    void promotingTheSameBuildTwiceGivesTheSameArtifact() throws IOException {
        TargetRecord first = build("core", "f1", "A.class", "pkg/B.class");
        Map<String, String> firstSnapshot = snapshot(cache.artifactDir("core"));

        TargetRecord second = build("core", "f1", "A.class", "pkg/B.class");

        assertEquals(first, second);
        assertEquals(firstSnapshot, snapshot(cache.artifactDir("core")));
    }

    @Test
    void theSameBuildInTwoCacheDirectoriesProducesIdenticalStateAndArtifacts(@TempDir Path other) throws IOException {
        StateStore otherStore = new StateStore(other.resolve(".forgegraph"));
        ArtifactCache otherCache = new ArtifactCache(other.resolve(".forgegraph"));

        BuildState state = stateOf(build("model", "m", "B.class"), build("core", "c", "A.class"));
        store.save(state);

        // Same builds, opposite order, different directory.
        for (String target : List.of("core", "model")) {
            Path staging = otherCache.stage(target);
            String file = target.equals("core") ? "A.class" : "B.class";
            Files.writeString(staging.resolve(file), "bytecode of " + file);
        }
        BuildState otherState = BuildState.empty()
                .with(otherCache.promote("core", "c"))
                .with(otherCache.promote("model", "m"));
        otherStore.save(otherState);

        assertArrayEquals(
                Files.readAllBytes(cacheDir.resolve("state.json")),
                Files.readAllBytes(other.resolve(".forgegraph/state.json")));
        assertEquals(snapshot(cacheDir.resolve("artifacts")), snapshot(other.resolve(".forgegraph/artifacts")));
    }

    // ---- full lifecycle across "processes" ----

    @Test
    void buildRecordReloadAndReuseAcrossNewInstances() throws IOException {
        // Run 1: first build.
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", "v1"));
        store.save(store.load().with(build("core", "v1", "A.class")));

        // Run 2: brand-new objects, as in a new JVM. Unchanged inputs hit the cache.
        ArtifactCache cache2 = new ArtifactCache(cacheDir);
        StateStore store2 = new StateStore(cacheDir);
        assertEquals(CacheLookup.HIT, cache2.lookup(store2.load(), "core", "v1"));

        // Run 3: inputs changed, so the old record no longer matches; rebuild and record.
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache2.lookup(store2.load(), "core", "v2"));
        stageWith("core", "A.class", "NewClass.class");
        store2.save(store2.load().with(cache2.promote("core", "v2")));

        StateStore store3 = new StateStore(cacheDir);
        assertEquals(CacheLookup.HIT, cache2.lookup(store3.load(), "core", "v2"));
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache2.lookup(store3.load(), "core", "v1"));
    }

    // ---- unsafe names ----

    @ParameterizedTest(name = "[{0}]")
    @ValueSource(strings = {"", " ", "..", ".", "../x", "a/b", "a\\b", ".hidden", "-lead", "with space"})
    void unsafeTargetNamesAreRejectedEverywhere(String name) {
        assertThrows(IllegalArgumentException.class, () -> cache.artifactDir(name));
        assertThrows(IllegalArgumentException.class, () -> cache.stage(name));
        assertThrows(IllegalArgumentException.class, () -> cache.discard(name));
        assertThrows(IllegalArgumentException.class, () -> cache.promote(name, "f1"));
        assertThrows(IllegalArgumentException.class, () -> cache.lookup(BuildState.empty(), name, "f1"));
        assertFalse(Files.exists(cacheDir), "nothing may be created for an invalid name");
    }

    @Test
    void nullTargetNameIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> cache.stage(null));
    }
}
