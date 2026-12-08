package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Maven and Gradle build files must describe the same modules and dependencies as build.json. */
class BuildFilesTest {

    @Test
    void theParentPomListsEveryModuleInOrderAndPinsTheCompilerPlugin() {
        String pom = BuildFiles.parentPom(List.of("a", "b"));

        assertTrue(pom.contains("    <module>a</module>\n    <module>b</module>\n  </modules>"), pom);
        assertTrue(pom.contains("<artifactId>maven-compiler-plugin</artifactId>\n"
                + "          <version>" + BuildFiles.MAVEN_COMPILER_PLUGIN + "</version>"), pom);
        assertTrue(pom.contains("<maven.compiler.release>21</maven.compiler.release>"), pom);
    }

    @Test
    void aModulePomNamesItsDependenciesAndItsSourceFolder() {
        String pom = BuildFiles.modulePom("d", List.of("b", "c"));

        assertTrue(pom.contains("<artifactId>d</artifactId>"), pom);
        assertTrue(pom.contains("<artifactId>b</artifactId>"), pom);
        assertTrue(pom.contains("<artifactId>c</artifactId>"), pom);
        assertTrue(pom.contains("<sourceDirectory>src</sourceDirectory>"), pom);
    }

    @Test
    void aModuleWithoutDependenciesGetsAnEmptyDependencyList() {
        assertTrue(BuildFiles.modulePom("a", List.of()).contains("  <dependencies>\n  </dependencies>"));
        assertEquals("dependencies {\n}\n", BuildFiles.moduleBuildGradle(List.of()));
    }

    @Test
    void theGradleSettingsIncludeEveryModule() {
        assertEquals("rootProject.name = 'bench'\ninclude 'a'\ninclude 'b'\n",
                BuildFiles.settingsGradle(List.of("a", "b")));
    }

    @Test
    void aGradleModuleDependsOnItsDependenciesAsImplementation() {
        assertEquals("dependencies {\n    implementation project(':b')\n    implementation project(':c')\n}\n",
                BuildFiles.moduleBuildGradle(List.of("b", "c")));
    }

    @Test
    void everyGeneratedModuleGetsAPomAndAGradleFileWithItsOwnDependencies(@TempDir Path root) throws IOException {
        ProjectGenerator.Project project = ProjectGenerator.generate(root, 10);

        BuildFiles.writeMaven(project);
        BuildFiles.writeGradle(project);

        assertTrue(Files.isRegularFile(root.resolve("pom.xml")));
        assertTrue(Files.isRegularFile(root.resolve("settings.gradle")));
        assertTrue(Files.isRegularFile(root.resolve("build.gradle")));
        for (String module : project.dependencies().keySet()) {
            List<String> dependencies = project.dependencies().get(module);
            assertEquals(BuildFiles.modulePom(module, dependencies),
                    Files.readString(root.resolve(module).resolve("pom.xml")));
            assertEquals(BuildFiles.moduleBuildGradle(dependencies),
                    Files.readString(root.resolve(module).resolve("build.gradle")));
        }
    }
}
