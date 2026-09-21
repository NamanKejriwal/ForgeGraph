package com.forgegraph.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads {@code build.json} into a {@link BuildConfig}.
 *
 * <pre>{@code
 * {
 *   "targets": [
 *     { "name": "core",  "sourceDirs": ["core/src"], "dependencies": [], "compilerFlags": ["-Xlint:all"] },
 *     { "name": "model", "sourceDirs": ["model/src"], "dependencies": ["core"] }
 *   ]
 * }
 * }</pre>
 *
 * <p>{@code name} and {@code sourceDirs} are required; {@code dependencies} and {@code compilerFlags}
 * default to empty. Unknown fields are rejected so a typo cannot silently drop a dependency.
 * Validation stops at the first error. Cycle detection is not done here; that is the graph's job.
 */
public final class ConfigLoader {

    private static final Set<String> ROOT_FIELDS = Set.of("targets");
    private static final Set<String> TARGET_FIELDS = Set.of("name", "sourceDirs", "dependencies", "compilerFlags");

    /** Target names become directory names later, so keep them to a safe character set. */
    private static final Pattern VALID_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private ConfigLoader() {
    }

    /** Reads and validates the configuration file at {@code file}. */
    public static BuildConfig load(Path file) {
        String json;
        try {
            json = Files.readString(file);
        } catch (NoSuchFileException e) {
            throw new ConfigException("Build configuration not found: " + file, e);
        } catch (IOException e) {
            throw new ConfigException("Cannot read build configuration " + file + ": " + e.getMessage(), e);
        }
        return parse(json);
    }

    /** Parses and validates configuration JSON text. */
    public static BuildConfig parse(String json) {
        JsonElement root = readJson(json);
        if (!root.isJsonObject()) {
            throw new ConfigException("Top-level value must be a JSON object with a 'targets' array");
        }
        JsonObject rootObject = root.getAsJsonObject();
        rejectUnknownFields(rootObject, ROOT_FIELDS, "top level");

        JsonElement targetsElement = rootObject.get("targets");
        if (targetsElement == null) {
            throw new ConfigException("Missing required field 'targets'");
        }
        if (!targetsElement.isJsonArray()) {
            throw new ConfigException("'targets' must be an array");
        }
        JsonArray targetsArray = targetsElement.getAsJsonArray();
        if (targetsArray.isEmpty()) {
            throw new ConfigException("'targets' must contain at least one target");
        }

        List<TargetConfig> targets = new ArrayList<>();
        for (int i = 0; i < targetsArray.size(); i++) {
            targets.add(parseTarget(targetsArray.get(i), "targets[" + i + "]"));
        }
        checkReferences(targets);
        return new BuildConfig(targets);
    }

    /** Strict JSON parse: no comments, single quotes, unquoted names, trailing commas or trailing content. */
    private static JsonElement readJson(String json) {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement root = JsonParser.parseReader(reader);
            if (!atEndOfDocument(reader)) {
                throw new ConfigException("Invalid JSON: unexpected content after the top-level value");
            }
            if (root.isJsonObject() || root.isJsonArray()) { // only these can hold keys; an empty file is reported later
                rejectDuplicateKeys(json);
            }
            return root;
        } catch (JsonParseException | IOException e) {
            throw new ConfigException("Invalid JSON: " + describe(e), e);
        }
    }

    /**
     * What the parser found wrong, in words that help whoever wrote {@code build.json}. Two things are taken out of
     * the parser's own message: the exception class it wraps its cause in, and its advice to switch the parser to
     * lenient mode, which is an internal setting and not a fix for the file. The position it reports is kept, since
     * that is the useful part. If the parser ever words it differently, its message is passed through unchanged.
     */
    private static String describe(Exception failure) {
        Throwable cause = failure.getCause() == null ? failure : failure.getCause();
        String detail = cause.getMessage() == null ? String.valueOf(failure.getMessage()) : cause.getMessage();
        return detail.replace(
                "Use JsonReader.setStrictness(Strictness.LENIENT) to accept malformed JSON", "malformed JSON");
    }

    /**
     * Whether the whole document has been consumed. Trailing text that is not even valid JSON makes {@code peek}
     * throw instead of returning a token, which answers the same question: there is something after the top-level
     * value. Reporting that in ForgeGraph's own words keeps the parser's internal advice, which tells the reader to
     * switch the parser to lenient mode, out of an error message aimed at whoever wrote {@code build.json}. The
     * text is already in memory, so no real I/O can fail here.
     */
    private static boolean atEndOfDocument(JsonReader reader) {
        try {
            return reader.peek() == JsonToken.END_DOCUMENT;
        } catch (IOException | JsonParseException e) {
            return false;
        }
    }

    /**
     * Rejects an object that has the same key twice. The tree parser silently keeps the last value, so a repeated
     * {@code "dependencies"} (easy to produce in a merge) would drop a dependency without a word. The text is
     * already known to be well-formed, so this only tracks the keys seen in each open object.
     */
    private static void rejectDuplicateKeys(String json) throws IOException {
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            Deque<Set<String>> keysOfOpenObjects = new ArrayDeque<>();
            while (true) {
                switch (reader.peek()) {
                    case BEGIN_OBJECT -> {
                        reader.beginObject();
                        keysOfOpenObjects.push(new HashSet<>());
                    }
                    case END_OBJECT -> {
                        reader.endObject();
                        keysOfOpenObjects.pop();
                    }
                    case BEGIN_ARRAY -> reader.beginArray();
                    case END_ARRAY -> reader.endArray();
                    case NAME -> {
                        String key = reader.nextName();
                        if (!keysOfOpenObjects.peek().add(key)) {
                            throw new ConfigException("Invalid JSON: duplicate key '" + key + "' at " + reader.getPath());
                        }
                    }
                    case END_DOCUMENT -> {
                        return;
                    }
                    default -> reader.skipValue();
                }
            }
        }
    }

    private static TargetConfig parseTarget(JsonElement element, String where) {
        if (!element.isJsonObject()) {
            throw new ConfigException(where + " must be an object");
        }
        JsonObject object = element.getAsJsonObject();
        rejectUnknownFields(object, TARGET_FIELDS, where);

        String name = readName(object, where);
        List<String> sourceDirs = readStringList(object, "sourceDirs", where, true);
        if (sourceDirs.isEmpty()) {
            throw new ConfigException(where + ".sourceDirs must contain at least one directory");
        }
        List<String> dependencies = readStringList(object, "dependencies", where, false);
        Set<String> seen = new HashSet<>();
        for (String dependency : dependencies) {
            if (!seen.add(dependency)) {
                throw new ConfigException(where + ".dependencies lists '" + dependency + "' more than once");
            }
        }
        List<String> compilerFlags = readStringList(object, "compilerFlags", where, false);
        return new TargetConfig(name, sourceDirs, dependencies, compilerFlags);
    }

    private static String readName(JsonObject object, String where) {
        JsonElement element = object.get("name");
        if (element == null) {
            throw new ConfigException(where + ": missing required field 'name'");
        }
        String name = asNonBlankString(element);
        if (name == null) {
            throw new ConfigException(where + ".name must be a non-empty string");
        }
        if (!VALID_NAME.matcher(name).matches()) {
            throw new ConfigException(where + ".name '" + name + "' is invalid; use letters, digits, '.', '_' "
                    + "and '-', starting with a letter or digit");
        }
        return name;
    }

    private static List<String> readStringList(JsonObject object, String field, String where, boolean required) {
        JsonElement element = object.get(field);
        if (element == null) {
            if (required) {
                throw new ConfigException(where + ": missing required field '" + field + "'");
            }
            return List.of();
        }
        if (!element.isJsonArray()) {
            throw new ConfigException(where + "." + field + " must be an array of strings");
        }
        JsonArray array = element.getAsJsonArray();
        List<String> values = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            String value = asNonBlankString(array.get(i));
            if (value == null) {
                throw new ConfigException(where + "." + field + "[" + i + "] must be a non-empty string");
            }
            values.add(value);
        }
        return values;
    }

    /** Returns the string value, or {@code null} if the element is not a string or is blank. */
    private static String asNonBlankString(JsonElement element) {
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            return null;
        }
        String value = element.getAsString();
        return value.isBlank() ? null : value;
    }

    private static void rejectUnknownFields(JsonObject object, Set<String> allowed, String where) {
        for (String field : object.keySet()) {
            if (!allowed.contains(field)) {
                throw new ConfigException(where + ": unknown field '" + field + "'");
            }
        }
    }

    /**
     * Cross-target checks: unique names, and every dependency names a declared target. Names must also differ by
     * more than letter case: each name becomes a directory, and on a case-insensitive filesystem (macOS, Windows)
     * {@code Core} and {@code core} would be one directory, so two such targets would overwrite each other's artifact.
     */
    private static void checkReferences(List<TargetConfig> targets) {
        Map<String, Integer> indexByName = new HashMap<>();
        Map<String, Integer> indexByLowerCaseName = new HashMap<>();
        for (int i = 0; i < targets.size(); i++) {
            String name = targets.get(i).name();
            Integer previous = indexByName.putIfAbsent(name, i);
            if (previous != null) {
                throw new ConfigException("Duplicate target name '" + name
                        + "' (targets[" + previous + "] and targets[" + i + "])");
            }
            Integer similar = indexByLowerCaseName.putIfAbsent(name.toLowerCase(Locale.ROOT), i);
            if (similar != null) {
                throw new ConfigException("Target names '" + targets.get(similar).name() + "' and '" + name
                        + "' differ only by letter case (targets[" + similar + "] and targets[" + i + "]); they would share"
                        + " one directory on a case-insensitive filesystem");
            }
        }
        for (TargetConfig target : targets) {
            for (String dependency : target.dependencies()) {
                if (!indexByName.containsKey(dependency)) {
                    throw new ConfigException("Unknown target '" + dependency
                            + "' (declared as a dependency of '" + target.name() + "')");
                }
            }
        }
    }
}
