package com.forgegraph.cache;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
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
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Reads and writes the build state file, {@code <cacheDir>/state.json}:
 *
 * <pre>{@code
 * {
 *   "targets": [
 *     { "name": "core", "fingerprint": "...", "artifactPath": "artifacts/core", "lastStatus": "SUCCESS" }
 *   ]
 * }
 * }</pre>
 *
 * <p><b>Loading never fails.</b> A missing, unreadable or corrupt file yields an empty state, which the caller
 * sees as a cache miss for every target (spec section 10). Anything unexpected makes the whole file
 * untrusted: unknown or missing fields, wrong types, duplicate names, or a status other than SUCCESS.
 *
 * <p><b>Saving is atomic.</b> The JSON is written to a freshly created {@code state.json.tmp} (whatever was there
 * before, including a symbolic link, is removed first and never followed), flushed to disk, and then renamed over
 * {@code state.json}, so a crash leaves either the old file or the new one, never a partial file. Output
 * is deterministic: records sorted by name, fixed field order, fixed formatting.
 *
 * <p>Not thread-safe: there is one writer, and it must serialize its own read-modify-write cycles.
 */
public final class StateStore {

    private static final String STATE_FILE_NAME = "state.json";
    private static final String TEMP_FILE_NAME = "state.json.tmp";

    private static final Set<String> ROOT_FIELDS = Set.of("targets");
    private static final Set<String> RECORD_FIELDS = Set.of("name", "fingerprint", "artifactPath", "lastStatus");

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path cacheDir;
    private final Path stateFile;
    private final Path tempFile;

    /** @param cacheDir the {@code .forgegraph} directory; created on the first {@link #save} if absent */
    public StateStore(Path cacheDir) {
        this.cacheDir = cacheDir.toAbsolutePath().normalize();
        this.stateFile = this.cacheDir.resolve(STATE_FILE_NAME);
        this.tempFile = this.cacheDir.resolve(TEMP_FILE_NAME);
    }

    /** @return the recorded state, or an empty state if there is none or it cannot be trusted */
    public BuildState load() {
        try {
            return parse(Files.readString(stateFile));
        } catch (IOException | JsonParseException | IllegalArgumentException e) {
            // Missing file, unreadable file, invalid UTF-8, malformed JSON or an unexpected shape.
            return BuildState.empty();
        }
    }

    /**
     * Atomically replaces the state file with {@code state}, creating the cache directory if needed.
     *
     * @throws UncheckedIOException if the file cannot be written; the previous state file is left untouched
     */
    public void save(BuildState state) {
        byte[] bytes = (GSON.toJson(toJson(state)) + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            Files.createDirectories(cacheDir);
            // Clear anything already at the temp path. deleteIfExists removes a symbolic link itself and never
            // follows it, so a link left or planted there cannot make this write land somewhere else.
            Files.deleteIfExists(tempFile);
            writeAndFlush(tempFile, bytes);
            Files.move(tempFile, stateFile, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException ignored) {
                // Best effort: a leftover temp file is overwritten by the next save and never read.
            }
            throw new UncheckedIOException("Cannot write build state " + stateFile, e);
        }
    }

    private static void writeAndFlush(Path file, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(
                file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) { // CREATE_NEW never follows a link
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true); // reach the disk before the rename makes this the state file
        }
    }

    // ---- serialization ----

    private static JsonObject toJson(BuildState state) {
        JsonArray targets = new JsonArray();
        for (TargetRecord record : state.records().values()) { // already sorted by name
            JsonObject entry = new JsonObject();
            entry.addProperty("name", record.name());
            entry.addProperty("fingerprint", record.fingerprint());
            entry.addProperty("artifactPath", record.artifactPath());
            entry.addProperty("lastStatus", record.lastStatus().name());
            targets.add(entry);
        }
        JsonObject root = new JsonObject();
        root.add("targets", targets);
        return root;
    }

    /** Strict parse. Throws for anything that is not exactly the format written by {@link #save}. */
    private static BuildState parse(String json) throws IOException {
        JsonElement root;
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            root = JsonParser.parseReader(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("unexpected content after the top-level value");
            }
        }

        JsonObject rootObject = requireObject(root, "state");
        requireOnlyFields(rootObject, ROOT_FIELDS);
        JsonElement targets = rootObject.get("targets");
        if (targets == null || !targets.isJsonArray()) {
            throw new IllegalArgumentException("'targets' must be an array");
        }

        List<TargetRecord> records = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonElement element : targets.getAsJsonArray()) {
            JsonObject entry = requireObject(element, "target record");
            requireOnlyFields(entry, RECORD_FIELDS);
            TargetRecord record = new TargetRecord(
                    stringField(entry, "name"),
                    stringField(entry, "fingerprint"),
                    stringField(entry, "artifactPath"),
                    TargetRecord.Status.valueOf(stringField(entry, "lastStatus")));
            if (!names.add(record.name())) {
                throw new IllegalArgumentException("duplicate record for target '" + record.name() + "'");
            }
            records.add(record);
        }

        BuildState state = BuildState.empty();
        for (TargetRecord record : records) {
            state = state.with(record);
        }
        return state;
    }

    private static JsonObject requireObject(JsonElement element, String what) {
        if (!element.isJsonObject()) {
            throw new IllegalArgumentException(what + " must be a JSON object");
        }
        return element.getAsJsonObject();
    }

    private static void requireOnlyFields(JsonObject object, Set<String> allowed) {
        if (!object.keySet().equals(allowed)) {
            throw new IllegalArgumentException("expected exactly the fields " + allowed + " but found " + object.keySet());
        }
    }

    private static String stringField(JsonObject object, String field) {
        JsonElement element = object.get(field);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("'" + field + "' must be a string");
        }
        return element.getAsString();
    }
}
