package com.forgegraph.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class ConfigLoaderTest {

    private static final String CHAIN = """
            {
              "targets": [
                { "name": "core",    "sourceDirs": ["core/src"],    "dependencies": [],          "compilerFlags": ["-Xlint:all"] },
                { "name": "model",   "sourceDirs": ["model/src"],   "dependencies": ["core"] },
                { "name": "service", "sourceDirs": ["service/src"], "dependencies": ["model"] },
                { "name": "cli",     "sourceDirs": ["cli/src", "cli/gen"], "dependencies": ["service"],
                  "compilerFlags": ["--release", "21"] }
              ]
            }
            """;

    /** Wraps one target body into a complete config, e.g. {@code "name": "a", "sourceDirs": ["a"]}. */
    private static String single(String targetBody) {
        return "{\"targets\": [{" + targetBody + "}]}";
    }

    // ---- valid configuration ----

    @Test
    void parsesValidConfigPreservingDeclaredOrder() {
        BuildConfig config = ConfigLoader.parse(CHAIN);

        assertEquals(
                List.of(
                        new TargetConfig("core", List.of("core/src"), List.of(), List.of("-Xlint:all")),
                        new TargetConfig("model", List.of("model/src"), List.of("core"), List.of()),
                        new TargetConfig("service", List.of("service/src"), List.of("model"), List.of()),
                        new TargetConfig(
                                "cli", List.of("cli/src", "cli/gen"), List.of("service"), List.of("--release", "21"))),
                config.targets());
    }

    @Test
    void optionalFieldsDefaultToEmpty() {
        BuildConfig config = ConfigLoader.parse(single("\"name\": \"a\", \"sourceDirs\": [\"a/src\"]"));

        TargetConfig target = config.targets().get(0);
        assertEquals(List.of(), target.dependencies());
        assertEquals(List.of(), target.compilerFlags());
    }

    @Test
    void selfDependencyIsAcceptedHereBecauseCyclesAreTheGraphsJob() {
        BuildConfig config = ConfigLoader.parse(
                single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependencies\": [\"a\"]"));

        assertEquals(List.of("a"), config.targets().get(0).dependencies());
    }

    @Test
    void resultIsImmutable() {
        BuildConfig config = ConfigLoader.parse(CHAIN);

        assertThrows(UnsupportedOperationException.class, () -> config.targets().clear());
        assertThrows(UnsupportedOperationException.class, () -> config.targets().get(0).sourceDirs().add("x"));
    }

    // ---- invalid configuration ----

    static Stream<Arguments> invalidConfigs() {
        String valid = "{\"name\": \"a\", \"sourceDirs\": [\"a\"]}";
        return Stream.of(
                // malformed JSON
                Arguments.of("truncated", "{\"targets\": [", "Invalid JSON"),
                Arguments.of("trailing comma", single("\"name\": \"a\", \"sourceDirs\": [\"a\"],"), "Invalid JSON"),
                Arguments.of("single quotes", "{'targets': []}", "Invalid JSON"),
                Arguments.of("unquoted key", "{targets: []}", "Invalid JSON"),
                Arguments.of("comment", "{\"targets\": [] // hi\n}", "Invalid JSON"),
                Arguments.of("trailing content", "{\"targets\": [" + valid + "]} extra", "Invalid JSON"),

                // top level
                Arguments.of("empty input", "", "must be a JSON object"),
                Arguments.of("array root", "[]", "must be a JSON object"),
                Arguments.of("null root", "null", "must be a JSON object"),
                Arguments.of("missing targets", "{}", "Missing required field 'targets'"),
                Arguments.of("targets not an array", "{\"targets\": {}}", "'targets' must be an array"),
                Arguments.of("empty targets", "{\"targets\": []}", "at least one target"),
                Arguments.of("unknown root field", "{\"targets\": [" + valid + "], \"extra\": 1}", "unknown field 'extra'"),
                Arguments.of("target not an object", "{\"targets\": [\"core\"]}", "targets[0] must be an object"),

                // name
                Arguments.of("missing name", single("\"sourceDirs\": [\"a\"]"), "missing required field 'name'"),
                Arguments.of("numeric name", single("\"name\": 5, \"sourceDirs\": [\"a\"]"), "name must be a non-empty string"),
                Arguments.of("null name", single("\"name\": null, \"sourceDirs\": [\"a\"]"), "name must be a non-empty string"),
                Arguments.of("blank name", single("\"name\": \"  \", \"sourceDirs\": [\"a\"]"), "name must be a non-empty string"),
                Arguments.of("name with space", single("\"name\": \"my target\", \"sourceDirs\": [\"a\"]"), "is invalid"),
                Arguments.of("name with path traversal", single("\"name\": \"../x\", \"sourceDirs\": [\"a\"]"), "is invalid"),
                Arguments.of("name with leading dash", single("\"name\": \"-a\", \"sourceDirs\": [\"a\"]"), "is invalid"),

                // sourceDirs
                Arguments.of("missing sourceDirs", single("\"name\": \"a\""), "missing required field 'sourceDirs'"),
                Arguments.of("sourceDirs not an array", single("\"name\": \"a\", \"sourceDirs\": \"src\""), "sourceDirs must be an array of strings"),
                Arguments.of("empty sourceDirs", single("\"name\": \"a\", \"sourceDirs\": []"), "at least one directory"),
                Arguments.of("blank source dir", single("\"name\": \"a\", \"sourceDirs\": [\"\"]"), "sourceDirs[0] must be a non-empty string"),
                Arguments.of("numeric source dir", single("\"name\": \"a\", \"sourceDirs\": [\"ok\", 7]"), "sourceDirs[1] must be a non-empty string"),

                // dependencies
                Arguments.of("dependencies not an array", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependencies\": \"b\""), "dependencies must be an array of strings"),
                Arguments.of("null dependencies", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependencies\": null"), "dependencies must be an array of strings"),
                Arguments.of("non-string dependency", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependencies\": [1]"), "dependencies[0] must be a non-empty string"),
                Arguments.of("duplicate dependency", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependencies\": [\"b\", \"b\"]"), "more than once"),

                // compilerFlags
                Arguments.of("compilerFlags not an array", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"compilerFlags\": \"-g\""), "compilerFlags must be an array of strings"),
                Arguments.of("non-string flag", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"compilerFlags\": [true]"), "compilerFlags[0] must be a non-empty string"),

                // unknown target field (catches typos such as 'dependancies')
                Arguments.of("unknown target field", single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependancies\": []"), "unknown field 'dependancies'"),

                // cross-target checks
                Arguments.of("duplicate target names",
                        "{\"targets\": [" + valid + ", {\"name\": \"b\", \"sourceDirs\": [\"b\"]}, " + valid + "]}",
                        "Duplicate target name 'a' (targets[0] and targets[2])"),
                Arguments.of("unknown dependency",
                        single("\"name\": \"a\", \"sourceDirs\": [\"a\"], \"dependencies\": [\"ghost\"]"),
                        "Unknown target 'ghost' (declared as a dependency of 'a')"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidConfigs")
    void rejectsInvalidConfig(String description, String json, String expectedMessageFragment) {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.parse(json));

        assertTrue(
                e.getMessage().contains(expectedMessageFragment),
                () -> "expected message containing [" + expectedMessageFragment + "] but was: " + e.getMessage());
    }

    // ---- loading from a file ----

    @Test
    void loadsConfigFromFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("build.json");
        Files.writeString(file, CHAIN);

        assertEquals(ConfigLoader.parse(CHAIN), ConfigLoader.load(file));
    }

    @Test
    void missingFileIsAConfigException(@TempDir Path dir) {
        Path file = dir.resolve("build.json");

        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.load(file));

        assertTrue(e.getMessage().contains("not found"), e.getMessage());
    }

    @Test
    void invalidFileContentIsAConfigException(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("build.json");
        Files.writeString(file, "{ not json");

        assertThrows(ConfigException.class, () -> ConfigLoader.load(file));
    }
}
