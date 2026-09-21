package com.forgegraph.cache;

import static com.forgegraph.cache.BuildStateTest.record;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class StateStoreTest {

    @TempDir
    Path root;

    Path cacheDir;
    Path stateFile;
    StateStore store;

    @BeforeEach
    void setUp() {
        // Deliberately not created: saving must create the .forgegraph directory itself.
        cacheDir = root.resolve(".forgegraph");
        stateFile = cacheDir.resolve("state.json");
        store = new StateStore(cacheDir);
    }

    private static BuildState sampleState() {
        return BuildState.empty()
                .with(record("core", "aaaa"))
                .with(record("model", "bbbb"))
                .with(record("service", "cccc"));
    }

    // ---- empty / missing ----

    @Test
    void missingStateFileLoadsAsEmptyState() {
        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void loadDoesNotCreateAnything() {
        store.load();

        assertFalse(Files.exists(cacheDir));
    }

    // ---- save / reload ----

    @Test
    void savedStateIsReloadedUnchanged() {
        BuildState state = sampleState();

        store.save(state);

        assertEquals(state, store.load());
        assertEquals(state, new StateStore(cacheDir).load(), "a fresh store (a new process) must see the same state");
    }

    @Test
    void savingCreatesTheCacheDirectoryAndStateFile() throws IOException {
        store.save(sampleState());

        assertTrue(Files.isDirectory(cacheDir));
        assertTrue(Files.isRegularFile(stateFile));
        try (Stream<Path> entries = Files.list(cacheDir)) {
            assertEquals(List.of("state.json"), entries.map(p -> p.getFileName().toString()).toList(),
                    "no temporary file may be left behind");
        }
    }

    @Test
    void savingAnEmptyStateWorks() {
        store.save(BuildState.empty());

        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void repeatedSavesReplaceThePreviousState() throws IOException {
        store.save(sampleState());
        BuildState second = sampleState().with(record("core", "changed")).with(record("cli", "dddd"));
        store.save(second);
        BuildState third = BuildState.empty().with(record("only", "1"));
        store.save(third);

        assertEquals(third, store.load());
        try (Stream<Path> entries = Files.list(cacheDir)) {
            assertEquals(1, entries.count());
        }
    }

    // ---- format and determinism ----

    @Test
    void stateFileHasTheDocumentedFormat() throws IOException {
        store.save(BuildState.empty().with(record("model", "bbbb")).with(record("core", "aaaa")));

        assertEquals("""
                {
                  "targets": [
                    {
                      "name": "core",
                      "fingerprint": "aaaa",
                      "artifactPath": "artifacts/core",
                      "lastStatus": "SUCCESS"
                    },
                    {
                      "name": "model",
                      "fingerprint": "bbbb",
                      "artifactPath": "artifacts/model",
                      "lastStatus": "SUCCESS"
                    }
                  ]
                }
                """, Files.readString(stateFile));
    }

    @Test
    void statesBuiltInDifferentOrdersSerializeToIdenticalBytes(@TempDir Path other) throws IOException {
        BuildState forward = BuildState.empty().with(record("a", "1")).with(record("b", "2")).with(record("c", "3"));
        BuildState backward = BuildState.empty().with(record("c", "3")).with(record("b", "2")).with(record("a", "1"));

        store.save(forward);
        new StateStore(other.resolve(".forgegraph")).save(backward);

        assertArrayEquals(Files.readAllBytes(stateFile), Files.readAllBytes(other.resolve(".forgegraph/state.json")));
    }

    @Test
    void savingTheSameStateRepeatedlyGivesIdenticalBytes() throws IOException {
        store.save(sampleState());
        byte[] first = Files.readAllBytes(stateFile);

        store.save(sampleState());
        store.save(store.load()); // load -> save round trip

        assertArrayEquals(first, Files.readAllBytes(stateFile));
    }

    // ---- corrupted / untrusted state ----

    static Stream<Arguments> corruptStates() {
        String record = "{\"name\": \"core\", \"fingerprint\": \"aaaa\", \"artifactPath\": \"artifacts/core\", "
                + "\"lastStatus\": \"SUCCESS\"}";
        return Stream.of(
                Arguments.of("empty file", ""),
                Arguments.of("garbage text", "this is not json"),
                Arguments.of("truncated JSON", "{\"targets\": [{\"name\": \"core\", \"finger"),
                Arguments.of("trailing content", "{\"targets\": [" + record + "]} extra"),
                Arguments.of("trailing comma", "{\"targets\": [" + record + ",]}"),
                Arguments.of("array root", "[]"),
                Arguments.of("null root", "null"),
                Arguments.of("missing targets", "{}"),
                Arguments.of("targets not an array", "{\"targets\": {}}"),
                Arguments.of("unknown root field", "{\"targets\": [], \"version\": 1}"),
                Arguments.of("record not an object", "{\"targets\": [\"core\"]}"),
                Arguments.of("record missing a field",
                        "{\"targets\": [{\"name\": \"core\", \"fingerprint\": \"aaaa\", \"lastStatus\": \"SUCCESS\"}]}"),
                Arguments.of("record with an extra field",
                        "{\"targets\": [{\"name\": \"core\", \"fingerprint\": \"aaaa\", \"artifactPath\": \"a\", "
                                + "\"lastStatus\": \"SUCCESS\", \"extra\": 1}]}"),
                Arguments.of("blank fingerprint",
                        "{\"targets\": [{\"name\": \"core\", \"fingerprint\": \" \", \"artifactPath\": \"a\", "
                                + "\"lastStatus\": \"SUCCESS\"}]}"),
                Arguments.of("non-string field",
                        "{\"targets\": [{\"name\": \"core\", \"fingerprint\": 5, \"artifactPath\": \"a\", "
                                + "\"lastStatus\": \"SUCCESS\"}]}"),
                Arguments.of("unsuccessful status",
                        "{\"targets\": [{\"name\": \"core\", \"fingerprint\": \"aaaa\", \"artifactPath\": \"a\", "
                                + "\"lastStatus\": \"FAILED\"}]}"),
                Arguments.of("unknown status",
                        "{\"targets\": [{\"name\": \"core\", \"fingerprint\": \"aaaa\", \"artifactPath\": \"a\", "
                                + "\"lastStatus\": \"PENDING\"}]}"),
                Arguments.of("duplicate target names", "{\"targets\": [" + record + ", " + record + "]}"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("corruptStates")
    void corruptStateLoadsAsEmptyState(String description, String content) throws IOException {
        Files.createDirectories(cacheDir);
        Files.writeString(stateFile, content);

        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void binaryGarbageLoadsAsEmptyState() throws IOException {
        Files.createDirectories(cacheDir);
        Files.write(stateFile, new byte[] {(byte) 0xff, (byte) 0xfe, 0x00, (byte) 0x80, 0x01});

        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void unreadableStateLoadsAsEmptyState() throws IOException {
        Files.createDirectories(stateFile); // a directory where the file should be

        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void oneBadRecordMakesTheWholeFileUntrusted() throws IOException {
        Files.createDirectories(cacheDir);
        Files.writeString(stateFile, """
                {"targets": [
                  {"name": "core", "fingerprint": "aaaa", "artifactPath": "artifacts/core", "lastStatus": "SUCCESS"},
                  {"name": "model", "fingerprint": "bbbb", "artifactPath": "artifacts/model", "lastStatus": "FAILED"}
                ]}""");

        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void savingOverwritesCorruptState() throws IOException {
        Files.createDirectories(cacheDir);
        Files.writeString(stateFile, "corrupt {{{");

        store.save(sampleState());

        assertEquals(sampleState(), store.load());
    }

    // ---- atomic writes ----

    @Test
    void leftoverTemporaryFileFromACrashIsIgnoredAndReplaced() throws IOException {
        store.save(sampleState());
        Path temp = cacheDir.resolve("state.json.tmp");
        Files.writeString(temp, "{\"targets\": [ half written");

        assertEquals(sampleState(), store.load(), "a stale temp file must never be read");

        BuildState updated = sampleState().with(record("core", "new"));
        store.save(updated);

        assertEquals(updated, store.load());
        assertFalse(Files.exists(temp));
    }

    @Test
    void failedSaveLeavesThePreviousStateIntact() throws IOException {
        store.save(sampleState());
        byte[] before = Files.readAllBytes(stateFile);
        // A non-empty directory in the temp file's place cannot be cleared away, so the write fails.
        Files.createDirectories(cacheDir.resolve("state.json.tmp"));
        Files.writeString(cacheDir.resolve("state.json.tmp/occupied"), "x");

        assertThrows(UncheckedIOException.class, () -> store.save(BuildState.empty()));

        assertArrayEquals(before, Files.readAllBytes(stateFile));
        assertEquals(sampleState(), store.load());
    }

    @Test
    void savingWhereTheCacheDirectoryIsAFileFails() throws IOException {
        Files.writeString(cacheDir, "not a directory");

        assertThrows(UncheckedIOException.class, () -> store.save(sampleState()));
    }

    @Test
    void stateFileEndsWithASingleNewline() throws IOException {
        store.save(BuildState.empty().with(record("core", "aaaa")));

        String text = new String(Files.readAllBytes(stateFile), StandardCharsets.UTF_8);
        assertTrue(text.endsWith("}\n"));
    }
}
