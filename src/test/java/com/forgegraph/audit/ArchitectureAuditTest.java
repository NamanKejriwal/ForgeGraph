package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cli.Cli;
import com.forgegraph.config.ConfigException;
import com.forgegraph.config.ConfigLoader;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.explain.Explainer;
import com.forgegraph.scan.SourceScanner;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Hidden coupling. Every compiled class is inspected for the classes and packages it can refer to (a class file's
 * constant pool names them all), and the result is compared with the architecture as designed: the dependency
 * table below, and which packages may use threads, processes and the JVM exit.
 */
class ArchitectureAuditTest {

    /** package -> the ForgeGraph packages it is allowed to use. Anything else is coupling nobody designed. */
    private static final Map<String, Set<String>> ALLOWED = Map.ofEntries(
            Map.entry("config", Set.of()),
            Map.entry("graph", Set.of()),
            Map.entry("scan", Set.of()),
            Map.entry("cache", Set.of()),
            Map.entry("compile", Set.of()),
            Map.entry("exec", Set.of()),
            Map.entry("fingerprint", Set.of("scan")),
            Map.entry("plan", Set.of("graph", "cache")),
            Map.entry("explain", Set.of("plan", "exec")),
            Map.entry("engine", Set.of("cache", "compile", "config", "exec", "explain", "fingerprint", "graph", "plan", "scan")),
            // cli also names "plan" in bytecode, only because it hands the BuildPlan the engine returns straight to the
            // explainer; it never imports or uses the plan itself (checked in cliNeverUsesThePlanItselfOnlyPassesItOn).
            Map.entry("cli", Set.of("engine", "explain", "config", "graph", "scan", "exec", "plan")));

    private static final Pattern FORGEGRAPH_REFERENCE = Pattern.compile("com/forgegraph/([a-z]+)/");

    private static Path classesRoot() throws URISyntaxException {
        Path anyMainClass = Path.of(Cli.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return anyMainClass.resolve("com/forgegraph");
    }

    private static List<Path> classFiles(String packageName) throws IOException, URISyntaxException {
        try (Stream<Path> files = Files.list(classesRoot().resolve(packageName))) {
            return files.filter(p -> p.toString().endsWith(".class")).sorted().toList();
        }
    }

    /** The text of the class file; a constant pool stores class names as plain ASCII, so this finds every reference. */
    private static String text(Path classFile) throws IOException {
        return new String(Files.readAllBytes(classFile), StandardCharsets.ISO_8859_1);
    }

    private static Set<String> packagesReferencedBy(String packageName) throws Exception {
        Set<String> referenced = new TreeSet<>();
        for (Path classFile : classFiles(packageName)) {
            Matcher matcher = FORGEGRAPH_REFERENCE.matcher(text(classFile));
            while (matcher.find()) {
                referenced.add(matcher.group(1));
            }
        }
        referenced.remove(packageName);
        return referenced;
    }

    @Test
    void everyPackageUsesOnlyThePackagesItIsAllowedToUse() throws Exception {
        Set<String> packages = new TreeSet<>();
        try (Stream<Path> dirs = Files.list(classesRoot())) {
            dirs.filter(Files::isDirectory).forEach(d -> packages.add(d.getFileName().toString()));
        }
        assertEquals(new TreeSet<>(ALLOWED.keySet()), packages, "a package was added or removed: update the architecture table");

        for (String packageName : packages) {
            Set<String> illegal = new TreeSet<>(packagesReferencedBy(packageName));
            illegal.removeAll(ALLOWED.get(packageName));
            assertEquals(Set.of(), illegal, "package '" + packageName + "' depends on packages it must not know about");
        }
    }

    @Test
    void theIndependentPackagesReallyAreIndependentOfEverything() throws Exception {
        for (String packageName : List.of("config", "graph", "scan", "cache", "compile", "exec")) {
            assertEquals(Set.of(), packagesReferencedBy(packageName), packageName + " must stand on its own");
        }
    }

    @Test
    void nothingDependsOnTheEngineExceptTheCommandLine() throws Exception {
        for (String packageName : ALLOWED.keySet()) {
            if (!packageName.equals("cli")) {
                assertFalse(packagesReferencedBy(packageName).contains("engine"), packageName + " must not use the engine");
            }
        }
        assertFalse(packagesReferencedBy("engine").contains("cli"));
    }

    @Test
    void theDependencyGraphOfThePackagesIsAcyclic() throws Exception {
        for (String start : ALLOWED.keySet()) {
            Set<String> reachable = new TreeSet<>();
            ArrayDeque<String> queue = new ArrayDeque<>(packagesReferencedBy(start));
            while (!queue.isEmpty()) {
                String next = queue.poll();
                if (reachable.add(next)) {
                    queue.addAll(packagesReferencedBy(next));
                }
            }
            assertFalse(reachable.contains(start), "package " + start + " can reach itself through " + reachable);
        }
    }

    // ---- what the JVM's facilities may be used for, and by whom ----

    private static Set<String> packagesReferencing(String marker) throws Exception {
        Set<String> users = new TreeSet<>();
        for (String packageName : ALLOWED.keySet()) {
            for (Path classFile : classFiles(packageName)) {
                if (text(classFile).contains(marker)) {
                    users.add(packageName);
                }
            }
        }
        return users;
    }

    @Test
    void nothingStartsProcessesBecauseTheCompilerRunsInProcess() throws Exception {
        assertEquals(Set.of(), packagesReferencing("java/lang/ProcessBuilder"));
    }

    @Test
    void onlyTheCompilerWrapperUsesJavaxAndOnlyTheCompilerApi() throws Exception {
        assertEquals(Set.of("compile"), packagesReferencing("javax/"));
        Pattern javaxPackage = Pattern.compile("javax/[a-z]+/");
        for (Path classFile : classFiles("compile")) {
            Matcher matcher = javaxPackage.matcher(text(classFile));
            while (matcher.find()) {
                assertEquals("javax/tools/", matcher.group(), classFile + " uses a javax package other than javax.tools");
            }
        }
    }

    @Test
    void onlyTheSchedulerAndItsUsersTouchConcurrencyPrimitives() throws Exception {
        assertEquals(Set.of("exec", "engine"), packagesReferencing("java/util/concurrent/"));
        assertEquals(Set.of("exec"), packagesReferencing("java/util/concurrent/ExecutorService"));
        assertEquals(Set.of("exec"), packagesReferencing("java/util/concurrent/Executors"));
    }

    @Test
    void nothingReachesTheNetworkADatabaseOrJvmInternals() throws Exception {
        // javax/ is checked separately: the compiler wrapper may use javax.tools and nothing else.
        for (String marker : List.of("java/net/", "java/sql/", "sun/", "jdk/internal", "java/lang/reflect/")) {
            assertEquals(Set.of(), packagesReferencing(marker), "'" + marker + "' must not be used anywhere");
        }
    }

    @Test
    void onlyMainEverExitsTheJvmOrWritesToTheConsole() throws Exception {
        Path sources = Path.of("src/main/java/com/forgegraph");
        try (Stream<Path> files = Files.walk(sources)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                String code = Files.readString(file);
                boolean isMain = file.getFileName().toString().equals("Main.java");
                assertEquals(isMain, code.contains("System.exit("), file + ": System.exit belongs in Main and nowhere else");
                if (!isMain) {
                    assertFalse(code.contains("System.out") || code.contains("System.err"), file + " must not print directly");
                    assertFalse(code.contains("printStackTrace"), file + " must not print stack traces");
                }
                assertFalse(code.contains("Thread.sleep"), file + ": production code must not sleep");
            }
        }
    }

    @Test
    void cliNeverUsesThePlanItselfOnlyPassesItOn() throws IOException {
        String source = Files.readString(Path.of("src/main/java/com/forgegraph/cli/Cli.java"));
        for (String forbidden : List.of("com.forgegraph.plan", "com.forgegraph.cache", "com.forgegraph.compile",
                "com.forgegraph.fingerprint")) {
            assertFalse(source.contains("import " + forbidden), "Cli must not import " + forbidden);
        }
        assertFalse(source.contains("Decision") || source.contains("Reason.") || source.contains("PlanAction"),
                "Cli must not look inside a plan");
    }

    @Test
    void theOutputStreamsAreInjectedNotHardWired() {
        // Cli takes its streams as constructor arguments, which is what lets every command be tested in-process.
        assertEquals(3, Cli.class.getConstructors()[0].getParameterCount());
        assertTrue(BuildEngine.class.getConstructors().length >= 1);
    }

    @Test
    void theNameRuleIsTheSameInTheConfigurationAndInTheCache() {
        // The configuration is the gatekeeper for names; the cache derives directories from them and re-checks. If
        // the two rules ever drift apart, an accepted name could fail deep inside a build, or a rejected one slip in.
        List<String> names = List.of("a", "A", "core", "core-2", "core_2", "core.2", "1core", "a..b", "a-", "z9", "x.Y_z-0",
                "", " ", ".", "..", "-a", "_a", ".a", "a b", "a/b", "a\\b", "a:b", "a*b", "é", "a b", "../x", "a\n");
        ArtifactCache cache = new ArtifactCache(Path.of("/tmp/forgegraph-name-rule-check"));
        for (String name : names) {
            boolean configAccepts;
            try {
                ConfigLoader.parse("{\"targets\": [{\"name\": " + JsonParser.parseString("\"" + escape(name) + "\"")
                        + ", \"sourceDirs\": [\"s\"]}]}");
                configAccepts = true;
            } catch (ConfigException e) {
                configAccepts = false;
            }
            boolean cacheAccepts;
            try {
                cache.artifactDir(name);
                cacheAccepts = true;
            } catch (IllegalArgumentException e) {
                cacheAccepts = false;
            }
            assertEquals(configAccepts, cacheAccepts, "the two name rules disagree about [" + name.replace("\n", "\\n") + "]");
        }
    }

    private static String escape(String name) {
        StringBuilder out = new StringBuilder();
        for (char c : name.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 32) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    @Test
    void theClassesUnderTestAreTheOnesInTheBuildOutput() {
        // Guards the guards: the inspection above reads target/classes, so make sure it is looking at the real thing.
        assertTrue(SourceScanner.class.getProtectionDomain().getCodeSource().getLocation().toString().contains("classes"));
        assertTrue(Explainer.class.getProtectionDomain().getCodeSource().getLocation().toString().contains("classes"));
    }
}
