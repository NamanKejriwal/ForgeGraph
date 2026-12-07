# ForgeGraph

[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
![Java 21](https://img.shields.io/badge/Java-21-informational)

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
| Tests | 943 (0 failures, 0 errors, 0 skipped) |
| Runtime dependency | Gson |
| License | MIT |

[What it does](#what-it-does) · [Architecture](#architecture) · [Core ideas](#core-engineering-ideas) · [Usage](#usage) · [Incremental behaviour](#incremental-build-behaviour) · [Concurrency](#concurrency-model) · [Cache correctness](#cache-correctness) · [Failure and recovery](#failure-and-recovery) · [Testing](#testing) · [Non-goals](#design-boundaries-and-non-goals) · [Limitations](#known-limitations)

## Why ForgeGraph?

- Recompiling everything after every change is wasteful when only part of a dependency graph changed.
- Skipping work is only useful if it is never wrong, so every skip has to be justified, not assumed.
- ForgeGraph is small enough to read end to end, and it states a reason for every decision it makes (`explain`, and the reason on each line of a run report).
- It is a study of incremental computation and cache correctness. It is not a general-purpose build tool; see [Design boundaries](#design-boundaries-and-non-goals).

## What it does

ForgeGraph decides, per target, whether the previous build can be reused. A change rebuilds the changed target and everything downstream of it, and leaves the rest alone.

Arrows point from a dependency to the targets that depend on it. Here `A` has changed:

```mermaid
flowchart LR
    A["A<br/>source changed<br/>REBUILD"] --> B["B<br/>REBUILD<br/>dependency [A] rebuilt"] --> C["C<br/>REBUILD<br/>dependency [B] rebuilt"]
    D["D<br/>no dependency on A<br/>SKIP (cache hit)"]

    classDef rebuilt fill:#d9e8ff,stroke:#2c6fbb,color:#111
    classDef changed fill:#ffd9d9,stroke:#c0392b,color:#111
    classDef skipped fill:#e6e6e6,stroke:#777,color:#111
    class A changed
    class B,C rebuilt
    class D skipped
```

| What changed | What is recompiled |
|---|---|
| nothing | nothing; all four targets are cache hits |
| a source file in `A` | `A`, then `B`, then `C`. `D` is untouched. |
| a source file in `B` | `B`, then `C`. `A` and `D` are untouched. |
| a source file in `D` | `D` only |

It does this with:

- a **dependency DAG** built from an explicit `build.json`
- **deterministic content fingerprints** (SHA-256), not file timestamps
- an **incremental planner** that turns fingerprints plus cache state into a BUILD/SKIP decision with a stated reason for every target
- a **persistent local cache**: artifacts and a small JSON state file under `.forgegraph/`
- a **dependency-aware scheduler** that runs independent targets on a bounded thread pool
- the JDK's **Java compiler**, called inside the ForgeGraph JVM through `javax.tools` (no separate `javac` process per target). ForgeGraph orchestrates compilation; it does not interpret Java.

## Requirements and build

- JDK 21 or newer to run ForgeGraph. A JRE is not enough, because it has no compiler. Your targets are compiled by the compiler of the JDK that runs ForgeGraph, not by whichever `javac` is on the `PATH`.
- Maven, to build ForgeGraph itself

```bash
mvn clean package
```

This runs the test suite and produces a runnable jar at `target/forgegraph.jar`.

---

## Architecture

```mermaid
flowchart TD
    file(["build.json"]) --> config["Config<br/><i>config</i>"]
    config --> dag["Dependency Graph<br/><i>graph</i>"]
    dag --> scan["Source Scanner<br/><i>scan</i>"]
    scan --> fp["Fingerprinter<br/><i>fingerprint</i>"]
    fp --> cache[("Cache / State<br/><i>cache</i>")]
    cache --> planner["Incremental Planner<br/><i>plan</i>"]
    planner --> plan["Build Plan"]
    plan --> sched["Scheduler<br/><i>exec</i>"]
    sched --> builder["Target Builder<br/><i>engine</i>"]
    builder --> javac["javac<br/><i>compile</i>"]
    javac --> out["Artifact + State<br/><i>cache</i>"]
    out -.->|"persisted, consulted on the next run"| cache
```

| Stage | Package | Job |
|---|---|---|
| Config | `config` | Parse and strictly validate `build.json`. Unknown fields, duplicate keys, duplicate or case-colliding names are errors. |
| Dependency Graph | `graph` | Forward and reverse adjacency lists, cycle detection (iterative three-colour DFS, reports the exact path), deterministic topological sort (Kahn). |
| Source Scanner | `scan` | Finds `.java` files under a target's source directories. It reads file names only and never parses source. |
| Fingerprinter | `fingerprint` | One SHA-256 per target from the target's sources, compiler flags and direct dependencies' fingerprints. |
| Cache / State | `cache` | `state.json`, the artifact store, and the check that decides whether a cached artifact may be reused. |
| Planner | `plan` | Pure function: `(graph, fingerprints, cache lookups) → BuildPlan`. No I/O. |
| Scheduler | `exec` | Runs a task graph on a bounded pool. Knows nothing about `javac` or fingerprints. |
| Target Builder | `engine` | Builds one target: stage, compile, verify, promote, record. |
| `javac` | `compile` | The only place the compiler is called (`javax.tools`, in-process). |
| Explain / CLI | `explain`, `cli` | Wording of results, argument parsing, exit codes. |

`engine` wires the others together. Package dependencies are checked against a fixed table by a test that reads the compiled class files (`ArchitectureAuditTest`).

### How one target is decided and built

```mermaid
flowchart TD
    inputs["Inputs<br/>source files, compiler flags,<br/>dependency fingerprints"] --> fp["Fingerprint<br/>SHA-256"]
    fp --> valid{"Cache validation<br/>passes?"}
    valid -->|"yes: HIT"| dep{"Is a dependency<br/>being rebuilt?"}
    dep -->|"no"| skip(["SKIP<br/>cache hit"])
    dep -->|"yes"| build["BUILD"]
    valid -->|"no: no record, fingerprint changed,<br/>or artifact missing"| build
    build --> order["Wait for the dependencies<br/>that are being rebuilt"]
    order --> compile["javac compiles into<br/>staging/target"]
    compile --> ok{"Compiled?"}
    ok -->|"no"| drop["Staging discarded<br/>nothing recorded"]
    ok -->|"yes"| verify{"Sources still match the<br/>planned fingerprint?"}
    verify -->|"no"| drop
    verify -->|"yes"| promote["Promote staging to<br/>artifacts/target"]
    promote --> state["Record the target<br/>in state.json"]
    state --> done(["REBUILT"])

    classDef good fill:#d8f3dc,stroke:#2d8a4e,color:#111
    classDef bad fill:#ffd9d9,stroke:#c0392b,color:#111
    classDef neutral fill:#e6e6e6,stroke:#777,color:#111
    class skip neutral
    class done good
    class drop bad
```

---

## Core engineering ideas

### 1. Deterministic content fingerprints

- A target's fingerprint is the SHA-256 of a length-prefixed byte layout containing:
  - a format tag
  - its source files: project-relative path and raw bytes, sorted by path
  - its compiler flags, in order
  - its direct dependencies: name and fingerprint, sorted by name
- Length prefixes mean two different inputs cannot produce the same byte stream by shifting a boundary.
- Only relative paths are hashed, so the same project fingerprints identically wherever it is checked out. This is tested across separate JVMs and directories.
- Content, not modification time, decides: reverting a file to its earlier content is a cache hit.

### 2. Dependency-aware invalidation

- A target's fingerprint includes its dependencies' fingerprints, so a change anywhere upstream changes every downstream fingerprint. The fingerprints form a Merkle-style chain.
- No separate "did my dependency change" check is needed for source changes.

### 3. Reverse dependency index

- The graph keeps a target-to-dependents index.
- The planner walks it breadth-first from every target it must rebuild, so all transitive dependents are rebuilt too.
- For source changes the fingerprint chain already implies this. The walk additionally covers a dependency that is rebuilt only because its artifact is missing.
- The same index answers `affected`.

### 4. Persistent artifact cache

- Each successful build leaves a class-output directory at `.forgegraph/artifacts/<target>/`.
- It also leaves a record in `.forgegraph/state.json`: name, fingerprint, artifact path, last status.

### 5. Staged compilation and artifact promotion

- `javac` writes into `.forgegraph/staging/<target>/`, never into the artifact directory.
- Only after a successful compile, and after re-checking that the target's sources still match the fingerprint the plan was made with, is the staging directory renamed into place.
- A failed, partial or interrupted compile cannot replace a valid artifact.
- If a source file is edited during compilation, the result is discarded and reported as such rather than cached under the wrong fingerprint.

### 6. Bounded parallel DAG scheduling

- Independent targets compile concurrently on a fixed-size pool (one thread per available processor).
- A target is submitted only when everything it depends on, among the targets being rebuilt, has succeeded.
- See [Concurrency model](#concurrency-model).

### 7. Failure propagation

- A target that fails to compile is reported `FAILED` with the compiler's diagnostics.
- Everything downstream of it is `BLOCKED` and never started, including targets whose old artifacts still exist.
- Independent branches keep building.

### 8. Explanation and affected-target queries

- Every target in a run report carries the reason for its state.
- `explain <target>` shows the same reasoning for the next build without running it, following the chain of dependencies back to the target that started it.
- `affected <target>` lists everything downstream.

### 9. Crash-safe state persistence

- `state.json` is written to a fresh temporary file, flushed to disk, then atomically renamed over the old one.
- A crash leaves the old file or the new one, never a partial file.
- A missing or corrupt state file is treated as an empty state, which means a rebuild, not an error.

---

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

Run the jar from the project directory (the one holding `build.json`). The examples below abbreviate the invocation as `forgegraph`:

```bash
alias forgegraph='java -jar /path/to/ForgeGraph/target/forgegraph.jar'
```

Running with no command prints the usage text and exits with code 2. The usage text calls the program `build`, which is the name used in `PROJECT_SPEC.md`; the packaged program is the jar.

Reports go to standard output and errors to standard error. The run report is deterministic: it contains no timings or thread names, and no absolute path of the project.

| Exit code | Meaning |
|---|---|
| `0` | Success |
| `1` | A target failed or was blocked |
| `2` | Invalid configuration, usage, cycle, unknown target or unusable source directory |
| `3` | Unexpected I/O or internal error |
| `130` | Interrupted |

### Configuration

`build.json` in the project root:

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

### Example session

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

After editing a file in `core`:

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
Cache size: 2120 bytes in 9 files
Recorded targets: 4
  core     SUCCESS  artifact ok  fingerprint 308d64943264
  extra    SUCCESS  artifact ok  fingerprint 68b178b444f7
  model    SUCCESS  artifact ok  fingerprint e564e4d9cd06
  service  SUCCESS  artifact ok  fingerprint 8abc0e7b376e

$ forgegraph clean
Removed .forgegraph (9 files)
```

A dependency cycle is rejected before anything runs, with the exact path:

```
$ forgegraph run
Error: Cyclic dependency detected: core -> service -> model -> core
```

---

## Incremental build behaviour

- **First build.** No state exists, so every target is `REBUILT` with reason "no previous build".
- **Unchanged build.** Every fingerprint matches and every artifact validates: everything is `SKIPPED`.
- **Source change.** The changed target gets a new fingerprint and is rebuilt ("source fingerprint changed"). Its dependents get new fingerprints too and are rebuilt ("dependency [X] was rebuilt"). Everything else is skipped. Editing a compiler flag has the same effect as editing a source file.
- **Dependency change.** Same mechanism: only the transitive dependents of the changed target are rebuilt, and targets on other branches stay cached.
- **Missing artifact.** If a recorded artifact is deleted or fails validation, the target is rebuilt ("cached artifact missing or invalid") along with its dependents, even though its fingerprint still matches.
- **Compilation failure.** The target is `FAILED` and `javac`'s output is printed under it. Its dependents are `BLOCKED` ("dependency [X] failed"; for a target blocked by another blocked target, the failed root cause is named). Independent branches still build. The run exits with code 1.
- **Recovery.** Nothing is recorded for a failed target, and its previous artifact and record are left as they were. After fixing the source the next run rebuilds the target and unblocks its dependents. If the fix restores the exact previous content, the fingerprint matches the old record again and everything is a cache hit.

Missing or unreadable source directories, or a target with no `.java` files, are reported as planning errors (exit code 2) before any build starts, not as a failed target.

---

## Concurrency model

Consider two targets `A` and `B` with no dependencies, and a target `C` that depends on both:

```mermaid
flowchart LR
    A["A<br/>in-degree 0<br/>submitted at once"] --> C["C<br/>in-degree 2<br/>waits for A and B to succeed"]
    B["B<br/>in-degree 0<br/>submitted at once"] --> C
```

`A` and `B` can compile concurrently when the pool has at least two threads. `C` is submitted only when both have succeeded. The scheduler is organised like this:

```mermaid
flowchart LR
    coord["Coordinator<br/>the calling thread<br/>in-degrees, readiness, submission"]
    pool["Bounded worker pool<br/>fixed number of threads run the build action<br/>submitted tasks wait in the executor queue"]
    queue["Completion queue<br/>unbounded"]
    coord -->|"submit a ready target"| pool
    pool -->|"one completion per task"| queue
    queue -->|"take"| coord
```

One run of the three-target example:

```mermaid
sequenceDiagram
    participant Coord as Coordinator
    participant Pool as Worker pool
    participant Queue as Completion queue

    Coord->>Pool: submit A (in-degree 0)
    Coord->>Pool: submit B (in-degree 0)
    Note over Pool: A and B can compile concurrently
    Pool->>Queue: completion of A: success
    Queue->>Coord: take
    Note over Coord: in-degree of C goes 2 to 1, not ready
    Pool->>Queue: completion of B: success
    Queue->>Coord: take
    Note over Coord: in-degree of C goes 1 to 0, ready
    Coord->>Pool: submit C
    Pool->>Queue: completion of C: success
```

- Tasks run on a bounded `ExecutorService` with a fixed number of threads (one per available processor). Threads are never created beyond that bound.
- Only targets marked BUILD are scheduled. Edges are the direct dependencies that are also being rebuilt; a skipped dependency is a validated cache hit and needs no ordering.
- **One coordinator thread does all the bookkeeping.** The thread that calls the scheduler receives completions from a queue, decrements the in-degree of each dependent of a target that succeeded, and submits every dependent that reaches zero. Worker threads run the build action and post one completion record, including when the action throws.
- In-degrees are `AtomicInteger`s, as `PROJECT_SPEC.md` requires. Since only the coordinator touches them, the property the design relies on is the single bookkeeping thread, not lock-free atomics.
- **A failure blocks dependents by construction.** In-degrees are decremented only on success, so a dependent of a failed target never reaches zero and is never submitted. Blocking is transitive for the same reason.
- Workers do not wait on the scheduler or on each other. They may briefly contend on one lock in `TargetBuilder` that serializes the read-modify-write of `state.json`; it is held only around file I/O.
- What gets built, and the outcome of each target, does not depend on scheduling order or thread count; tests run the same scenarios at different concurrency levels and compare.

Whether parallel execution helps depends on the shape of the graph and the machine. Measured build times, with a plain `javac` baseline next to each one, are in [BENCHMARKS.md](BENCHMARKS.md).

---

## Cache correctness

A target is a cache hit (`SKIPPED`) only if every step of this chain holds:

```mermaid
flowchart TD
    s1{"State record<br/>exists?"} -->|"yes"| s2{"Recorded fingerprint equals<br/>the computed fingerprint?"}
    s2 -->|"yes"| s3{"Record points at this<br/>target's own artifact path?"}
    s3 -->|"yes"| s4{"Artifact directory exists and is a<br/>real directory, not a symbolic link?"}
    s4 -->|"yes"| s5{"Fingerprint stamp inside the<br/>artifact equals the fingerprint?"}
    s5 -->|"yes"| hit(["CACHE HIT<br/>skipped, unless a dependency is rebuilt"])
    s1 -->|"no"| miss(["CACHE MISS<br/>target is rebuilt"])
    s2 -->|"no"| miss
    s3 -->|"no"| miss
    s4 -->|"no"| miss
    s5 -->|"no"| miss

    classDef good fill:#d8f3dc,stroke:#2d8a4e,color:#111
    classDef bad fill:#ffd9d9,stroke:#c0392b,color:#111
    class hit good
    class miss bad
```

The stamp (`.forgegraph-fingerprint`, written when an artifact is promoted) means an artifact carries proof of which build produced it, independent of `state.json`. Without it, a crash between promoting a new artifact and saving its record could leave new classes beside an old record, and reverting the sources would wrongly hit the cache.

Any failure in the chain is a miss and the target is rebuilt. This follows the project's rule that an unnecessary rebuild is acceptable and reusing a stale artifact is not. A corrupt, unreadable or unexpectedly shaped `state.json` (unknown fields, wrong types, duplicate targets) is ignored as a whole and treated as empty.

---

## Failure and recovery

`A` fails to compile; `B` depends on `A`, `C` depends on `B`, and `D` is independent:

```mermaid
flowchart LR
    A["A<br/>FAILED<br/>javac error, output shown"] --> B["B<br/>BLOCKED<br/>never started"] --> C["C<br/>BLOCKED<br/>never started"]
    D["D<br/>independent<br/>builds normally"]

    classDef failed fill:#ffd9d9,stroke:#c0392b,color:#111
    classDef blocked fill:#fff1c9,stroke:#b8860b,color:#111
    classDef ok fill:#d8f3dc,stroke:#2d8a4e,color:#111
    class A failed
    class B,C blocked
    class D ok
```

The run exits with code 1. `A`'s previous artifact and record, if any, are left as they were. The run report for this case reads as follows (`D`'s source had been edited as well; unedited, it would be `SKIPPED`):

```
FAILED   A  compilation failed (javac exit code 1)
    a/src/A.java:1: error: incompatible types: String cannot be converted to int
    package a; public class A { int x = "s"; }
                                        ^
    1 error
BLOCKED  B  dependency [A] failed
BLOCKED  C  dependency [B] did not build (root cause: [A] failed)
REBUILT  D  source fingerprint changed (sources or compiler flags)

Summary: 1 rebuilt, 0 skipped, 1 failed, 2 blocked
```

- **Compilation failure:** the target is `FAILED`, its dependents `BLOCKED`, independent targets complete, exit code 1.
- **Staging cleanup:** a target's staging directory is removed when its build ends (best effort) and cleared again before its next build. A failed build leaves no partial artifact.
- **Artifact preservation:** compiler output goes only to staging, so a failed rebuild leaves the previous artifact intact. Dependents are still blocked, because the intact artifact is stale relative to the failed source.
- **State:** a record is written only for a successful build, after its artifact has been promoted, and is saved after each target so an interrupted build keeps the targets it finished.
- **Interruption:** on Ctrl-C the process exits with code 130 without modifying `state.json` or existing artifacts for the interrupted target. The next run recalculates from the sources.
- **Recovery:** fix the source and run again; see [Incremental build behaviour](#incremental-build-behaviour).

A crash in the short window between removing the old artifact and renaming the new one into place can lose the artifact. That shows up as a missing artifact on the next run, so it costs a rebuild and cannot cause wrong reuse.

---

## Testing

`mvn clean package` runs **943 tests: 0 failures, 0 errors, 0 skipped** (verified on macOS, with Maven running on JDK 26 and the pom pinning `release 21`; because compiling is in-process, the tests that compile Java use that JDK 26 compiler). The suite includes:

- **Unit tests** for each package: graph algorithms, config validation, fingerprints, scanner, cache, state store, planner, scheduler, explainer, CLI.
- **Integration and end-to-end tests** that drive `BuildEngine` and the CLI, including a test that launches the program in a separate JVM.
- **Real `javac` tests**, including builds in directories with spaces and non-ASCII names, and reports compared byte-for-byte across separate JVMs and project locations.
- **Concurrency tests** covering bounded parallelism, failure blocking, and that the thread count never changes what is built or what ends up on disk. Ordering and interruption are driven by latches and barriers rather than by timing; the two tests that prove independent targets really do overlap use a delay in a fake compiler, as `PROJECT_SPEC.md` section 11 asks for.
- **Model-based testing:** randomized project scenarios (edits, deletions, failures, varying concurrency) checked against an independent model of what should happen.
- **Property tests** for planner invariants.
- **Architecture and purity tests** that read compiled bytecode: the package dependency table, that no package starts processes, that only `compile` uses `javax.tools`, which packages use concurrency primitives, and that the planner does no I/O.
- **Path-safety tests:** symbolic links planted at the state file's temporary path, in place of an artifact or staging directory, inside an artifact, and in place of `.forgegraph` itself; unsafe target names.
- **Interrupt tests**, including a real `SIGINT` delivered to a JVM mid-compile. A tiny annotation processor holds the compile open so the signal arrives at a known moment (needs a POSIX system with `perl`; otherwise skipped).
- **Regression tests** for each defect found during adversarial review: names differing by case, a symlinked state temp file, edits during compilation, cycle detection on a 100,000-target ring, and duplicate JSON keys.

Mutation checking was done by hand during development: deliberately breaking behaviour (removing dependency gating, letting a dependent run after a failure, submitting a task twice, skipping executor shutdown, and others) and confirming a test fails. It is not automated in the build.

Tests that call the real `javac` are skipped when no `javac` is available.

---

## Design boundaries and non-goals

ForgeGraph intentionally does **not** provide:

- distributed builds, remote cache or cloud execution
- Docker or Kubernetes integration
- database-backed build state (state is one JSON file)
- a REST API, GUI or web dashboard, or an IDE plugin
- realtime file watching
- a plugin system
- package management or dependency download
- multi-language builds
- AST-based or bytecode-based dependency analysis
- a custom compiler (it calls the JDK's own compiler)
- AI or ML features
- speculative execution
- to be a replacement for Gradle, Bazel or Maven

### Dependencies are declared, not inferred

**V1 uses explicit target-level dependencies.** If a target uses another target's classes, you declare that in `build.json`. ForgeGraph does not read your source to work out who depends on whom. This is a deliberate scope decision, not an unfinished feature.

A target in ForgeGraph is a module, not a file, and every build system that works at module scale asks for the same declaration: Gradle has `implementation project(':core')`, Bazel has `deps = [...]`, Maven has `<dependency>`. Inferring edges is a different and much harder problem than it first looks:

- **Not every real dependency has an import.** Two targets can share a package, and then one uses the other's classes with no `import` line at all. Fully-qualified names (`com.app.core.Core x = ...`) need no import either.
- **Not every import is a dependency.** Wildcard imports name a package, not a target, and a package can be split across targets or come from the JDK.
- **Imports do not describe everything the compiler needs**: inherited members, annotations, generic bounds, and `static final` constants that javac inlines into the dependent's bytecode.
- Doing it soundly means real type analysis, which `PROJECT_SPEC.md` section 14.4 puts out of scope. Doing it with a regex over `import` lines looks convincing in a demo and is wrong in exactly the cases above.

A wrong graph is not a cosmetic problem here. If an edge is missed, the dependent is not rebuilt when its dependency changes, and ForgeGraph serves a stale artifact — which breaks the one guarantee the project exists to provide.

The declared graph is also **self-checking**, because it is the same object the compile classpath is built from: a target is compiled against exactly its declared transitive dependencies. So a missing declaration cannot be silent. It is a compile error on the next run:

```
$ forgegraph run          # b uses a's classes, but does not declare a
REBUILT  a  no previous build
FAILED   b  compilation failed (javac exit code 1)
    b/src/shared/B.java:1: error: cannot find symbol
    package shared; public class B { int x = A.v(); }
                                             ^
```

Over-declaring is safe in the other direction: an unnecessary dependency costs extra rebuilds, never a wrong answer. That asymmetry — under-declaring fails loudly, over-declaring only costs time — is why explicit declaration is the safe default for V1.

## Known limitations

- **One ForgeGraph process per project at a time.** There is no lock file. Two processes sharing one `.forgegraph/` directory are unsupported; they share per-target staging directories, so overlapping builds of the same target can mix the output of two compiles into one artifact.
- **Artifact contents are not hashed.** A cache hit checks the fingerprint stamp, not the class files themselves, so hand-edited or damaged files inside an otherwise intact artifact directory are not detected. `clean` resets the cache.
- **The JDK version and environment are not part of the fingerprint.** Upgrading the JDK does not invalidate the cache. Flags such as `--release` are part of the fingerprint because they are configured per target; the content of files that flags refer to is not.
- **Logs are not persisted.** Compiler diagnostics are printed in the run report only, and are not stored as build metadata.
- **No timeout on compiling, and a compile cannot be killed on its own.** The compiler runs inside the ForgeGraph JVM, so a compile that hangs (in an annotation processor, say) hangs the build. A separate `javac` process could have been killed by itself; an in-process compile can only be stopped by stopping ForgeGraph (Ctrl-C exits with code 130, and the compile stops with the process). It writes only into staging, which the next run clears.
- **Compiles share ForgeGraph's memory.** Up to one compile per processor runs at the same time in one JVM heap. The JVM's default heap size is used; a very large target might need a larger `-Xmx` when starting ForgeGraph.
- **State loading is not tuned for very large projects.** Loading `state.json` takes time that grows faster than linearly with the number of recorded targets, and it is read once per rebuilt target. This is not noticeable for ordinary project sizes and has not been benchmarked.
- **Benchmarks** are in [BENCHMARKS.md](BENCHMARKS.md): one machine, generated projects, plain `javac` as the baseline.

Where this differs from `PROJECT_SPEC.md`:

- The specification names the program `build`; the packaged program is `target/forgegraph.jar`.
- The specification runs the system `javac` through `ProcessBuilder`. ForgeGraph now calls the JDK's compiler in-process through `javax.tools`, which removes one JVM start per rebuilt target (see `BENCHMARKS.md`).
- An invalid or missing source directory aborts planning with exit code 2 instead of producing a `FAILED` target.
- Sections 12 and 14.2 leave benchmarking out of V1 and say V1 claims no measured speedup. ForgeGraph now has a benchmark, `bench/run.sh`, and [BENCHMARKS.md](BENCHMARKS.md) reports measured times against plain `javac`. Two items from section 12 are not done: comparing one worker thread with many, and printing a cache-hit ratio.
- The specification mentions a `metadata/` directory under `.forgegraph/`. Only `state.json`, `artifacts/` and `staging/` exist.
- Section 15 calls the explanation output `--explain`. It is the `explain <target>` subcommand of section 9.2, which is what is implemented; there is no such flag.

---

## Why this project exists

Rebuilding everything on every change is wasteful when only part of a dependency graph changed, but skipping work is only useful if it is never wrong. ForgeGraph is a small, complete system built around that trade-off: small enough to read end to end, strict enough that a cache hit can be justified.

It explores incremental computation over a DAG, deterministic hashing and caching, failure-aware scheduling, concurrent execution with a simple ownership model, and filesystem correctness (atomic replacement, staging, symbolic links, interrupted writes).

`PROJECT_SPEC.md` is the full specification the implementation follows.

## License

ForgeGraph is released under the [MIT License](LICENSE). Copyright (c) 2026 Naman Kejriwal.
