package com.forgegraph.cache;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Stores and validates build artifacts. For the MVP an artifact is the class-output directory of one target.
 *
 * <pre>
 * &lt;cacheDir&gt;/artifacts/&lt;target&gt;/   promoted artifact: class files + a fingerprint stamp
 * &lt;cacheDir&gt;/staging/&lt;target&gt;/     where a build writes its output before it is known to be good
 * </pre>
 *
 * <p><b>Staging and promotion.</b> A build compiles into {@link #stage staging}. Only after the compile
 * succeeds is the output {@link #promote promoted}, by renaming the staging directory to the artifact
 * directory. A failed or interrupted compile is {@link #discard discarded}, so it can never overwrite or
 * corrupt an artifact that is still valid.
 *
 * <p><b>Fingerprint stamp.</b> {@code promote} writes the fingerprint into the artifact directory itself, and
 * {@link #lookup} checks it. The artifact therefore proves which build it came from, independently of
 * {@code state.json}. Without this, a crash between promoting a new artifact and saving its record could leave
 * new classes next to an old record, and reverting the sources would wrongly hit the cache.
 *
 * <p>A crash during {@code promote} can lose the artifact (old one removed, new one not yet renamed). That
 * shows up as {@link CacheLookup#ARTIFACT_MISSING}, a rebuild, never as wrong reuse.
 *
 * <p>Different targets use different directories, so operations on different targets are independent.
 * All paths are derived from the target name, which must be a single safe path element.
 */
public final class ArtifactCache {

    private static final String ARTIFACTS_DIR = "artifacts";
    private static final String STAGING_DIR = "staging";
    private static final String FINGERPRINT_STAMP = ".forgegraph-fingerprint";

    /** Deliberately the same rule as configuration validation, repeated here to keep this package independent. */
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private final Path cacheDir;

    /** @param cacheDir the {@code .forgegraph} directory; sub-directories are created on demand */
    public ArtifactCache(Path cacheDir) {
        this.cacheDir = cacheDir.toAbsolutePath().normalize();
    }

    /** The final artifact directory of {@code target}. It may not exist yet. */
    public Path artifactDir(String target) {
        return cacheDir.resolve(ARTIFACTS_DIR).resolve(requireSafeName(target));
    }

    /**
     * Prepares an empty staging directory for {@code target} and returns it. Anything left there by an
     * earlier interrupted build is deleted first.
     */
    public Path stage(String target) {
        Path staging = stagingDir(target);
        deleteRecursively(staging);
        try {
            Files.createDirectories(staging);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot create staging directory " + staging, e);
        }
        return staging;
    }

    /** Throws away the staged output of a failed or abandoned build. Does nothing if there is none. */
    public void discard(String target) {
        deleteRecursively(stagingDir(target));
    }

    /**
     * Turns the staged output of a successful build into the target's artifact, replacing any previous one,
     * and returns the record to save in the {@link BuildState}. Call this only after the compile succeeded.
     *
     * @throws IllegalStateException if nothing is staged for {@code target}; any existing artifact is untouched
     * @throws UncheckedIOException  if the files cannot be moved
     */
    public TargetRecord promote(String target, String fingerprint) {
        Path staging = stagingDir(target);
        if (!Files.isDirectory(staging)) {
            throw new IllegalStateException("Nothing staged for target '" + target + "'");
        }
        if (fingerprint == null || fingerprint.isBlank()) {
            throw new IllegalArgumentException("fingerprint must be a non-empty string");
        }

        Path artifact = artifactDir(target);
        try {
            Files.writeString(staging.resolve(FINGERPRINT_STAMP), fingerprint, StandardCharsets.UTF_8);
            Files.createDirectories(artifact.getParent());
            deleteRecursively(artifact);
            Files.move(staging, artifact, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot promote staged artifact of target '" + target + "'", e);
        }
        return new TargetRecord(target, fingerprint, relativeArtifactPath(target), TargetRecord.Status.SUCCESS);
    }

    /**
     * Decides whether the previous build of {@code target} can be reused for {@code fingerprint}.
     *
     * <ol>
     *   <li>no record in {@code state}: {@link CacheLookup#NO_ENTRY}</li>
     *   <li>recorded fingerprint differs: {@link CacheLookup#FINGERPRINT_MISMATCH}</li>
     *   <li>the record does not point at this target's own artifact directory, that directory is missing, or
     *       its stamp does not equal {@code fingerprint}: {@link CacheLookup#ARTIFACT_MISSING}</li>
     *   <li>otherwise {@link CacheLookup#HIT}</li>
     * </ol>
     *
     * A record alone is never enough for a HIT.
     */
    public CacheLookup lookup(BuildState state, String target, String fingerprint) {
        requireSafeName(target);
        Optional<TargetRecord> found = state.get(target);
        if (found.isEmpty()) {
            return CacheLookup.NO_ENTRY;
        }
        TargetRecord record = found.get();
        if (!record.fingerprint().equals(fingerprint)) {
            return CacheLookup.FINGERPRINT_MISMATCH;
        }
        return isVerifiedArtifact(record, target, fingerprint) ? CacheLookup.HIT : CacheLookup.ARTIFACT_MISSING;
    }

    private boolean isVerifiedArtifact(TargetRecord record, String target, String fingerprint) {
        // A record that points anywhere but the target's own directory (another target, or outside the cache) is
        // not trusted, even if that location happens to exist.
        if (!record.artifactPath().equals(relativeArtifactPath(target))) {
            return false;
        }
        Path artifact = artifactDir(target);
        if (!Files.isDirectory(artifact, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return Files.readString(artifact.resolve(FINGERPRINT_STAMP), StandardCharsets.UTF_8).equals(fingerprint);
        } catch (IOException e) {
            return false; // no stamp, or unreadable: cannot verify, so do not reuse
        }
    }

    private Path stagingDir(String target) {
        return cacheDir.resolve(STAGING_DIR).resolve(requireSafeName(target));
    }

    private static String relativeArtifactPath(String target) {
        return ARTIFACTS_DIR + "/" + target;
    }

    private static String requireSafeName(String target) {
        if (target == null || !SAFE_NAME.matcher(target).matches()) {
            throw new IllegalArgumentException("Invalid target name for the cache: '" + target + "'");
        }
        return target;
    }

    /** Deletes {@code path} and everything below it; does nothing if it does not exist. Symlinks are not followed. */
    private static void deleteRecursively(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete " + path, e);
        }
    }
}
