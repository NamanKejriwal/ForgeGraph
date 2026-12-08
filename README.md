# ForgeGraph

[![build](https://github.com/NamanKejriwal/ForgeGraph/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/NamanKejriwal/ForgeGraph/actions/workflows/build.yml)

An incremental build engine for Java projects: given targets and the dependencies between them, it works out which targets actually need recompiling, runs `javac` on those, and reuses validated cached output for the rest.

| | |
|---|---|
| Language | Java 21 |
| Build | Maven |
| Compiler | the JDK's compiler, run in-process through `javax.tools` |
| Cache | local, persistent (`.forgegraph/`) |
| Fingerprint | deterministic SHA-256 |
| Scheduling | bounded, dependency-aware DAG execution |
| Interface | command line, six commands |
| Tests | 952 (0 failures, 0 errors, 0 skipped) |
| Runtime dependency | Gson |
| License | MIT |

[Quick start](#quick-start) · [Example session](#example-session) · [Usage](#usage) · [How it works](#how-it-works) · [Benchmarks](#benchmarks) · [Limitations](#known-limitations) · [Project structure](#project-structure) · [Tests](#running-the-tests) · [Design notes](docs/DESIGN.md)

## Why ForgeGraph?

- Recompiling everything after every change is wasteful when only part of a dependency graph changed.
- Skipping work is only useful if it is never wrong, so every skip has to be justified, not assumed.
- ForgeGraph is small enough to read end to end, and it states a reason for every decision it makes (`explain`, and the reason on each line of a run report).
- It is a study of incremental computation and cache correctness: deterministic hashing and caching, failure-aware scheduling, concurrent execution with a simple ownership model, and filesystem correctness (atomic replacement, staging, symbolic links, interrupted writes). It is not a general-purpose build tool; see [Design boundaries](docs/DESIGN.md#design-boundaries-and-non-goals).

## What it does

ForgeGraph decides, per target, whether the previous build can be reused. A change rebuilds the changed target and everything downstream of it, and leaves the rest alone.

Arrows point from a dependency to the targets that depend on it. Here `A` has changed:

```mermaid
flowchart LR
    A["A<br/>source changed<br/>REBUILD"] --> B["B<br/>REBUILD<br/>dependency [A] rebuilt"] --> C["C<br/>REBUILD<br/>dependency [B] rebuilt"]
    D["D<br/>no dependency on A<br/>SKIP (cache hit)"]
    classDef changed fill:#ffd9d9,stroke:#c0392b,color:#111
    class A changed
```

| What changed | What is recompiled |
|---|---|
| nothing | nothing; all four targets are cache hits |
| a source file in `A` | `A`, then `B`, then `C`. `D` is untouched. |
| a source file in `B` | `B`, then `C`. `A` and `D` are untouched. |
| a source file in `D` | `D` only |

## Quick start

You need:

- JDK 21 or newer to run ForgeGraph. A JRE is not enough, because it has no compiler. Your targets are compiled by the compiler of the JDK that runs ForgeGraph, not by whichever `javac` is on the `PATH`.
- Maven, to build ForgeGraph itself

```bash
git clone https://github.com/NamanKejriwal/ForgeGraph.git
cd ForgeGraph
mvn clean package
```

This runs the test suite (about a minute) and produces a runnable jar at `target/forgegraph.jar`.

The repository includes a small project to try it on, [`examples/demo`](examples/demo), with four targets: `service` depends on `model`, `model` depends on `core`, and `extra` stands alone. Run ForgeGraph from the directory that holds `build.json`. The session below abbreviates the jar as `forgegraph`:

```bash
cd examples/demo
alias forgegraph="java -jar $PWD/../../target/forgegraph.jar"
forgegraph run
```

## Example session

```
$ forgegraph run
REBUILT  core     no previous build
REBUILT  extra    no previous build
REBUILT  model    no previous build
REBUILT  service  no previous build

Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked

$ forgegraph run
SKIPPED  core     fingerprint unchanged (cache hit)
SKIPPED  extra    fingerprint unchanged (cache hit)
SKIPPED  model    fingerprint unchanged (cache hit)
SKIPPED  service  fingerprint unchanged (cache hit)

Summary: 0 rebuilt, 4 skipped, 0 failed, 0 blocked
```

After editing a file in `core` (adding a comment to `core/src/demo/core/Money.java` is enough):

```
$ forgegraph explain service
Target:   service
Decision: REBUILD
Reason:   dependency [model] will be rebuilt
Trace:
  service: dependency [model] will be rebuilt
  model: dependency [core] will be rebuilt
  core: source fingerprint changed (sources or compiler flags)

$ forgegraph affected core
Targets affected by 'core':
  model
  service

$ forgegraph run
REBUILT  core     source fingerprint changed (sources or compiler flags)
SKIPPED  extra    fingerprint unchanged (cache hit)
REBUILT  model    dependency [core] was rebuilt
REBUILT  service  dependency [model] was rebuilt

Summary: 3 rebuilt, 1 skipped, 0 failed, 0 blocked

$ forgegraph status
Cache directory: .forgegraph
Cache size: 6143 bytes in 9 files
Recorded targets: 4
  core     SUCCESS  artifact ok  fingerprint eb9641ab9567
  extra    SUCCESS  artifact ok  fingerprint 0031cc5c5951
  model    SUCCESS  artifact ok  fingerprint 622773101604
  service  SUCCESS  artifact ok  fingerprint 02a8019e5d34
```

Your fingerprints depend on the exact edit, and the cache size on the JDK. `forgegraph clean` deletes the cache. A dependency cycle is rejected before anything runs, with the exact path:

```
$ forgegraph run
Error: Cyclic dependency detected: core -> service -> model -> core
```

## Usage

Commands (this is the complete list; the CLI has no options):

| Command | Effect |
|---|---|
| `init` | Write a scaffold `build.json`. Refuses to overwrite an existing one. |
| `run` | Plan and execute an incremental build. |
| `status` | Show cache size and the recorded state, and whether each recorded artifact is still valid. |
| `explain <target>` | Say why the target would be rebuilt or skipped by the next `run`. Writes nothing. |
| `affected <target>` | List the targets that depend on `<target>`, directly or transitively. Reads only `build.json`. |
| `clean` | Delete the `.forgegraph/` directory. Nothing else is touched. |

Running with no command prints the usage text and exits with code 2. The usage text calls the program `build`, which is the name used in `PROJECT_SPEC.md`; the packaged program is the jar. Reports go to standard output and errors to standard error. The run report is deterministic: it contains no timings or thread names, and no absolute path of the project.

| Exit code | Meaning |
|---|---|
| `0` | Success |
| `1` | A target failed or was blocked |
| `2` | Invalid configuration, usage, cycle, unknown target or unusable source directory |
| `3` | Unexpected I/O or internal error |
| `130` | Interrupted |

### Configuration

`build.json` in the project root (this is [`examples/demo/build.json`](examples/demo/build.json)):

```json
{
  "targets": [
    { "name": "core",    "sourceDirs": ["core/src"] },
    { "name": "model",   "sourceDirs": ["model/src"],   "dependencies": ["core"] },
    { "name": "service", "sourceDirs": ["service/src"], "dependencies": ["model"] },
    { "name": "extra",   "sourceDirs": ["extra/src"] }
  ]
}
```

| Field | Required | Meaning |
|---|---|---|
| `name` | yes | Letters, digits, `.`, `_`, `-`, starting with a letter or digit. Also used as a directory name, so names differing only by case are rejected. |
| `sourceDirs` | yes | Directories, relative to the project root and inside it, searched recursively for `.java` files. |
| `dependencies` | no | Names of other targets. Dependencies are declared, not inferred from imports. |
| `compilerFlags` | no | Passed to `javac` as given, and part of the fingerprint. ForgeGraph's own `-d` and `-cp` always take precedence. |

Each target is compiled with the artifact directories of all its direct and transitive dependencies on the classpath.

## How it works

It does this with:

- a **dependency DAG** built from an explicit `build.json`
- **deterministic content fingerprints** (SHA-256), not file timestamps
- an **incremental planner** that turns fingerprints plus cache state into a BUILD/SKIP decision with a stated reason for every target
- a **persistent local cache**: artifacts and a small JSON state file under `.forgegraph/`
- a **dependency-aware scheduler** that runs independent targets on a bounded thread pool
- the JDK's **Java compiler**, called inside the ForgeGraph JVM through `javax.tools` (no separate `javac` process per target). ForgeGraph orchestrates compilation; it does not interpret Java.

A compile writes into a staging directory, and only a successful one, whose sources still match the planned fingerprint, replaces the cached artifact. A target that fails is `FAILED`, everything downstream of it is `BLOCKED`, and independent targets still build.

[`docs/DESIGN.md`](docs/DESIGN.md) covers the internals: the architecture and its packages, the fingerprint layout, the concurrency model, the full cache-hit check, failure and recovery, the test suite, and the non-goals. [`PROJECT_SPEC.md`](PROJECT_SPEC.md) is the full specification the implementation follows; the design notes list [where they differ](docs/DESIGN.md#where-this-differs-from-project_specmd).

## Benchmarks

Measured on one M2 laptop with generated projects, against a single plain `javac` call over every file and, in one part, against Maven and Gradle. Full method, tables and caveats are in [BENCHMARKS.md](BENCHMARKS.md).

- On 200 targets, a build with one top-layer target changed took 0.40 s against 1.00 s for plain `javac`, and a build with nothing changed took 0.21 s.
- A clean build of 200 targets is slower: 1.57 s against 1.00 s.
- The biggest gain came from compiling in-process. Moving from one `javac` process per target to `javax.tools` cut the 200-target clean build from 32.7 s to 1.6 s.
- On 100 modules, ForgeGraph stays faster until 25% to 50% of the modules change when the changes sit at the top of the graph, and until 10% to 25% when they are picked at random.
- A scripted day of 50 seeded rebuilds took 21.2 s with ForgeGraph against 41.9 s with plain `javac`.
- On the same 50 rebuilds in a later session, ForgeGraph took 20.7 s, plain `javac` 37.6 s, Maven 65.2 s at best and Gradle 19.9 s at best. Gradle recompiled 65 modules where ForgeGraph recompiled 200.

## Known limitations

- **No library jars.** A target can depend only on other targets in the same `build.json`. There is no field for an external jar, and ForgeGraph sets the compiler's classpath itself, so it cannot build a project that uses third-party libraries.
- **Everything downstream of a change is rebuilt.** This happens even when the change is inside a method body and cannot affect the targets that depend on it. Gradle skips those targets; [BENCHMARKS.md](BENCHMARKS.md#compared-with-maven-and-gradle) shows the difference.
- **One ForgeGraph process per project at a time.** There is no lock file. Two processes sharing one `.forgegraph/` directory are unsupported; they share per-target staging directories, so overlapping builds of the same target can mix the output of two compiles into one artifact.
- **Artifact contents are not hashed.** A cache hit checks the fingerprint stamp, not the class files themselves, so hand-edited or damaged files inside an otherwise intact artifact directory are not detected. `clean` resets the cache.
- **The JDK version and environment are not part of the fingerprint.** Upgrading the JDK does not invalidate the cache. Flags such as `--release` are part of the fingerprint because they are configured per target; the content of files that flags refer to is not.
- **Logs are not persisted.** Compiler diagnostics are printed in the run report only, and are not stored as build metadata.
- **No timeout on compiling, and a compile cannot be killed on its own.** The compiler runs inside the ForgeGraph JVM, so a compile that hangs (in an annotation processor, say) hangs the build. A separate `javac` process could have been killed by itself; an in-process compile can only be stopped by stopping ForgeGraph (Ctrl-C exits with code 130, and the compile stops with the process). It writes only into staging, which the next run clears.
- **Compiles share ForgeGraph's memory.** Up to one compile per processor runs at the same time in one JVM heap. The JVM's default heap size is used; a very large target might need a larger `-Xmx` when starting ForgeGraph.
- **State loading is not tuned for very large projects.** Loading `state.json` takes time that grows faster than linearly with the number of recorded targets, and it is read once per rebuilt target. This is not noticeable for ordinary project sizes and has not been benchmarked.

## Project structure

```
ForgeGraph/
├── src/main/java/com/forgegraph/
│   ├── cli/           command line, exit codes
│   ├── config/        reads and validates build.json
│   ├── graph/         dependency graph, cycle detection, topological sort
│   ├── scan/          finds the .java files of each target
│   ├── fingerprint/   one SHA-256 per target
│   ├── cache/         state.json and the artifact store
│   ├── plan/          the incremental planner (no I/O)
│   ├── exec/          the bounded parallel scheduler
│   ├── engine/        wires the stages together and builds one target
│   ├── compile/       the in-process compiler (javax.tools)
│   └── explain/       run reports, explain and affected output
├── src/test/java/com/forgegraph/   unit, integration, audit and benchmark tests
├── examples/demo/     a four-target project to try ForgeGraph on
├── bench/             benchmark runner (run.sh) and recorded results
├── docs/DESIGN.md     design notes
├── BENCHMARKS.md
├── PROJECT_SPEC.md
└── pom.xml
```

## Running the tests

```bash
mvn clean verify
```

This runs all 952 tests in about a minute. Tests that call the real `javac` are skipped when no `javac` is available. GitHub Actions runs the same command on JDK 21 for every push to `main` and every pull request. What the suite covers, from unit tests to model-based, concurrency and interrupt tests, is described in [docs/DESIGN.md](docs/DESIGN.md#testing).

## License

ForgeGraph is released under the [MIT License](LICENSE). Copyright (c) 2026 Naman Kejriwal.
