package com.forgegraph.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Adds Maven or Gradle build files to a generated project, so that those tools can build the same sources with the
 * same module dependencies as ForgeGraph's {@code build.json}.
 */
final class BuildFiles {

    /** The version ForgeGraph's own pom uses, so a machine that has built ForgeGraph already has it. */
    static final String MAVEN_COMPILER_PLUGIN = "3.13.0";

    private static final String GROUP = "bench";

    private BuildFiles() {
    }

    /** Writes a parent pom that lists every module, and one pom per module with its dependencies. */
    static void writeMaven(ProjectGenerator.Project project) throws IOException {
        Path root = project.root();
        Files.writeString(root.resolve("pom.xml"), parentPom(project.dependencies().keySet()));
        for (Map.Entry<String, List<String>> entry : project.dependencies().entrySet()) {
            Files.writeString(root.resolve(entry.getKey()).resolve("pom.xml"),
                    modulePom(entry.getKey(), entry.getValue()));
        }
    }

    /** Writes settings.gradle, a root build.gradle shared by all modules, and one build.gradle per module. */
    static void writeGradle(ProjectGenerator.Project project) throws IOException {
        Path root = project.root();
        Files.writeString(root.resolve("settings.gradle"), settingsGradle(project.dependencies().keySet()));
        Files.writeString(root.resolve("build.gradle"), rootBuildGradle());
        for (Map.Entry<String, List<String>> entry : project.dependencies().entrySet()) {
            Files.writeString(root.resolve(entry.getKey()).resolve("build.gradle"),
                    moduleBuildGradle(entry.getValue()));
        }
    }

    static String parentPom(Collection<String> modules) {
        String moduleLines = modules.stream()
                .map(module -> "    <module>" + module + "</module>\n")
                .collect(Collectors.joining());
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                    <maven.compiler.release>21</maven.compiler.release>
                    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                  </properties>
                  <build>
                    <pluginManagement>
                      <plugins>
                        <plugin>
                          <groupId>org.apache.maven.plugins</groupId>
                          <artifactId>maven-compiler-plugin</artifactId>
                          <version>%s</version>
                        </plugin>
                      </plugins>
                    </pluginManagement>
                  </build>
                  <modules>
                %s  </modules>
                </project>
                """.formatted(GROUP, MAVEN_COMPILER_PLUGIN, moduleLines);
    }

    /** The module's sources are in {@code src}, not in Maven's default {@code src/main/java}. */
    static String modulePom(String module, List<String> dependencies) {
        String dependencyLines = dependencies.stream()
                .map(dependency -> "    <dependency><groupId>" + GROUP + "</groupId><artifactId>" + dependency
                        + "</artifactId><version>1</version></dependency>\n")
                .collect(Collectors.joining());
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>%s</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                  </parent>
                  <artifactId>%s</artifactId>
                  <dependencies>
                %s  </dependencies>
                  <build>
                    <sourceDirectory>src</sourceDirectory>
                  </build>
                </project>
                """.formatted(GROUP, module, dependencyLines);
    }

    static String settingsGradle(Collection<String> modules) {
        String includes = modules.stream()
                .map(module -> "include '" + module + "'\n")
                .collect(Collectors.joining());
        return "rootProject.name = 'bench'\n" + includes;
    }

    /** Every module is a java-library whose sources are in {@code src}, compiled for Java 21. */
    static String rootBuildGradle() {
        return """
                subprojects {
                    apply plugin: 'java-library'

                    sourceSets {
                        main {
                            java {
                                srcDirs = ['src']
                            }
                        }
                    }

                    tasks.withType(JavaCompile).configureEach {
                        options.release = 21
                    }
                }
                """;
    }

    /**
     * The generated code only calls a dependency inside method bodies, so {@code implementation} is the right
     * scope: nothing of a dependency shows in a module's own public signatures.
     */
    static String moduleBuildGradle(List<String> dependencies) {
        String dependencyLines = dependencies.stream()
                .map(dependency -> "    implementation project(':" + dependency + "')\n")
                .collect(Collectors.joining());
        return "dependencies {\n" + dependencyLines + "}\n";
    }
}
