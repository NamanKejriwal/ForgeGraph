# PROJECT SPECIFICATION: Incremental Build Engine (ForgeGraph)

## 1. PROJECT OVERVIEW & PROBLEM STATEMENT
The **Incremental Build Engine** (ForgeGraph) is a Java 21 command-line build system. 

**The Core Problem:** Given a project with defined modules (targets) and dependencies, determine the absolute minimum correct work required after a source code or configuration change occurs, reuse valid previous compilation results, and execute the remaining necessary work as efficiently as possible.

This is an educational systems-engineering project. It demonstrates how to orchestrate dependency resolution, graph algorithms, content-based caching, and parallel task scheduling.

## 2. TARGET USER & USE CASE
* **User:** A developer running the engine locally via a terminal.
* **Use Case:** Building a multi-target Java project. 
* **Scenario:** If a project has the dependency chain `core → model → service → cli`, and a file in `model` is modified, the engine must correctly skip `core`, rebuild `model`, and transitively invalidate and rebuild `service` and `cli`. It must then explain exactly why each decision was made.

## 3. ARCHITECTURE BOUNDARIES

To prevent feature creep and over-engineering, the exact responsibilities of the system are strictly defined.

**ForgeGraph IS responsible for:**
* determining target dependencies
* determining whether targets are stale
* computing fingerprints
* planning the minimum required work
* scheduling valid work
* invoking `javac`
* storing and validating build artifacts
* explaining build decisions

**ForgeGraph is NOT responsible for:**
* parsing Java semantics
* understanding Java types
* resolving Maven dependencies
* implementing `javac`
* optimizing Java compilation
* distributed execution
* IDE integration

## 4. GOALS & NON-GOALS

### Goals
* Maximize engineering signal and interview defensibility.
* Demonstrate mastery of core Data Structures and Algorithms (DAGs, Topological Sort, Cycle Detection, Hashing).
* Demonstrate mastery of Java concurrency paradigms (Dependency-aware scheduling, `ExecutorService`).
* Provide a deterministic, explainable, and correct build planner.

### Non-Goals
* **NOT** a replacement for Maven, Gradle, or Bazel.
* **NOT** a distributed build system or cloud architecture.
* **NOT** a custom compiler, AST parser, or bytecode analyzer.
* **NOT** a multi-language build tool.

## 5. TECHNOLOGY CONSTRAINTS
* **Language:** Java 21.
* **Build Tool (for the engine):** Maven.
* **Testing:** JUnit 5.
* **Concurrency:** Java `java.util.concurrent.ExecutorService` (Bounded pool).
* **Compilation:** System `javac` executed via `ProcessBuilder`.
* **Hashing:** `java.security.MessageDigest` (SHA-256).
* **Storage/Persistence:** Local filesystem (standard Java NIO).
* **Configuration/Metadata:** JSON (using a lightweight library like Jackson or Gson).
* **Interface:** Command Line Interface (CLI).

---

## 6. FUNCTIONAL REQUIREMENTS & CORE FEATURES

### 6.1 JSON Build Configuration
The engine reads a simple JSON file (e.g., `build.json`) defining logical build targets, their source directories, their specific dependencies, and compiler flags. No custom DSL will be parsed.

### 6.2 Directory / Source Scanner
The engine traverses the specified source directories for each target to discover all `.java` files. This file list acts as the input for fingerprinting and the argument list for `javac`.

### 6.3 Dependency DAG
Target relationships are loaded into a Directed Acyclic Graph (DAG) using an adjacency list. The graph must support rapid lookup of a target's dependencies and dependents.

### 6.4 Cycle Detection
The engine must detect invalid dependency loops (e.g., A → B → C → A) using a DFS three-color algorithm (White/Gray/Black). Upon detecting a cycle (encountering a Gray node), the build must abort immediately with a clear error path.

### 6.5 Topological Sorting
The engine applies Kahn's Algorithm (in-degree counting) or DFS-based topological sorting to determine a valid execution sequence. A target must mathematically never be scheduled before its prerequisites.

### 6.6 Reverse Dependency Index
The engine builds a reverse adjacency list to answer: *"Which targets depend directly or indirectly on Target X?"* This is required to propagate invalidations.

### 6.7 Content Fingerprinting
The engine computes a deterministic SHA-256 hash for every target. To guarantee determinism, source files **must be sorted by normalized relative path** before their contents are incorporated into the fingerprint. The fingerprint must also include the relative file path/name (not just contents) to prevent collisions from identical contents in different layouts.

Explicitly, the model is:
```text
Target fingerprint
    = sorted source file paths & contents
    + compiler configuration
    + direct dependency fingerprints
```

### 6.8 Incremental Planner & Change Propagation
The planner compares the newly computed target fingerprints against the persisted fingerprints. The invalidation flow must work as follows:
1. Compare target fingerprint vs cache.
2. If fingerprint changes → mark target as `BUILD`.
3. Perform reverse dependency traversal via the Reverse Dependency Index.
4. Mark all dependent targets as `BUILD`.

### 6.9 Clean Build
The engine supports a `clean` command that ignores previous incremental state and acts as a correctness baseline. This must be a precise deletion of:
* The `.forgegraph/` directory (including `state.json`, `artifacts/`, and `metadata/`).
* Generated target output directories (if ForgeGraph owns them).

### 6.10 `javac` Integration
The engine executes actual compilation by invoking the system's `javac` binary via Java's `ProcessBuilder`. 

**Critical Boundary:** ForgeGraph orchestrates compilation; it does *not* reproduce Java's classpath/module resolution semantics. It simply passes the required source paths, classpaths, output directories, and compiler arguments to the system compiler.

---

## 7. CONCURRENCY & SCHEDULING REQUIREMENTS

### 7.1 Build Task Model
Each build target is wrapped in a Task object containing its identity, input paths, output paths, dependencies, and execution state (`PENDING`, `RUNNING`, `SUCCESS`, `FAILED`, `SKIPPED`).

### 7.2 Bounded Concurrency
The engine uses a Java `ExecutorService` configured with a bounded thread pool (e.g., sized to CPU cores). Unlimited thread creation is strictly prohibited to prevent resource exhaustion.

### 7.3 Parallel Task Execution
Independent tasks within the DAG must execute concurrently.
* **Mechanism:** Tasks with an in-degree of 0 (no unmet dependencies) are submitted to the thread pool.
* As a task completes successfully, an `AtomicInteger` representing the in-degree of its dependent tasks is safely decremented. 
* Any dependent task whose in-degree reaches 0 is immediately submitted to the pool.

### 7.4 Failure Propagation
If a task fails (e.g., a compilation error):
1. The failure is recorded, and its logs are preserved.
2. All downstream dependent tasks are permanently blocked from execution for that run.
3. The engine explains that the dependents were skipped due to an upstream failure.

---

## 8. CACHE & STATE REQUIREMENTS

### 8.1 Persistent Local Artifact Cache
Successfully compiled `.class` files (or `.jar` outputs) are stored locally. The engine reuses these files across executions if the target's fingerprint remains unchanged.

### 8.2 Persistent Build Metadata
The engine persists a structured JSON file (e.g., `.forgegraph/state.json`) containing:
* Target name.
* Target SHA-256 fingerprint.
* Path to the cached artifact.
* Last build status.

### 8.3 Cache Validation & Hit/Miss Detection
Before classifying a target as `SKIP` (Cache Hit), the engine must verify that:
1. The metadata fingerprint matches the computed fingerprint.
2. The physical artifact actually exists on the filesystem.
If either condition fails, the target falls back to a Cache Miss (`BUILD`).

---

## 9. CLI & EXPLAINABILITY REQUIREMENTS

### 9.1 Build Explanation Engine
Every target processed must output a clear reason for its final state.
* `REBUILT`: Source fingerprint changed.
* `REBUILT`: Dependency [X] changed.
* `SKIPPED`: Fingerprint unchanged (Cache Hit).
* `BLOCKED`: Dependency [Y] failed to compile.
* `FAILED`: Target compilation threw an error.

### 9.2 CLI Commands
The interface must be a strict command-line application supporting:
* `build init` (Generate a scaffold `build.json`).
* `build run` (Execute the incremental build).
* `build clean` (Delete `.forgegraph/` cache and outputs).
* `build status` (Show current cache size and metadata overview).
* `build explain <target>` (Trace the exact reason a target is marked for rebuild or skip).
* `build affected <target>` (List all downstream targets impacted by this target).

---

## 10. FAILURE SCENARIOS & HANDLING

* **Invalid JSON Config:** Abort build immediately with a parsing error.
* **Missing Source Directory:** Mark target as `FAILED`, abort build planning.
* **Cyclic Dependency:** Abort build planning, print the exact cycle path.
* **Missing Dependency Target:** Abort build planning with "Unknown Target" error.
* **Compilation Failure:** Mark target `FAILED`, print `javac` stderr, mark dependents `BLOCKED`. Complete all other independent branches of the DAG.
* **Corrupted Metadata/Cache:** Treat as a Cache Miss. Rebuild the target and overwrite the corrupted metadata.
* **Interrupted Build (SIGINT):** Tasks currently in the thread pool may finish or die; metadata is only written for successfully completed tasks. Next run safely recalculates.

---

## 11. TESTING REQUIREMENTS
Testing is a core architectural requirement. Tests must be deterministic.

* **Graph Tests:** Validate cycle detection, topological ordering, and reverse dependency indexing on mocked graphs (linear, disconnected, diamond, cyclic).
* **Incremental Tests:** Simulate source changes and verify the planner correctly flags the exact subset of targets to rebuild.
* **Cache Tests:** Verify cache hits bypass execution and that manually deleting an artifact forces a cache miss despite valid metadata.
* **Scheduler Tests:** Use mock tasks with sleep delays to prove parallel execution of independent nodes and sequential execution of dependent nodes.
* **Determinism Tests:** Run the same build plan twice without altering files; verify the second run results in 100% cache hits.

---

## 12. BENCHMARKING REQUIREMENTS (DEFERRED TO V2)
Benchmarking is **not part of V1**. V1 correctness, architecture and the success criteria in §15 do not depend on benchmark data, and V1 makes no claim of measured speedup. Benchmark infrastructure is a V2 item (§14.2, item 3).

When it is built, the system should generate measurable runtime data:
* Compare execution time of `build clean` vs. `build run` (incremental).
* Compare execution time using a single-threaded executor vs. a multi-threaded executor on a wide DAG.
* Report cache-hit ratio: `(Skipped Targets / Total Targets) * 100`.

---

## 13. SYSTEM INVARIANTS
These mathematical truths must never be violated by the engine:
1. A task **cannot** execute before its dependencies successfully complete.
2. A cyclic dependency graph **cannot** produce a valid build plan.
3. An unchanged target **must not** rebuild unless its inputs or a transitive dependency changed.
4. A cached artifact **cannot** be reused if its corresponding SHA-256 fingerprint differs from the current computation.
5. Failed tasks **must not** silently pass or allow dependent tasks to execute.
6. The incremental planner **must** produce identical plans given identical filesystem states, regardless of how concurrent threads execute.

---

## 14. SCOPE DEFINITION

### 14.1 MVP (Minimum Viable Product)
The smallest, highly impressive, complete version:
1. JSON Target parsing.
2. Source directory scanning.
3. Dependency DAG construction.
4. DFS Cycle detection.
5. Kahn's Topological Sort.
6. Reverse Dependency indexing.
7. SHA-256 target fingerprinting (canonical sorting).
8. Incremental Planner (hash comparison + traversal).
9. Sequential execution of `javac`.
10. Dependency-aware scheduler (Sequential for MVP).
11. Bounded Thread Pool setup.
12. Local JSON cache persistence.
13. Explanation engine (`REBUILT` / `SKIPPED`).
14. Failure propagation.
15. CLI application wrapper.
16. Comprehensive JUnit suite.

### 14.2 V2 Boundary (Strong Additions)
Enhancements that materially improve technical depth without feature bloat:
1. **Parallel Execution:** Activate the `ExecutorService` with `AtomicInteger` in-degree tracking for concurrent compilation.
2. **Reverse-Dependency Query:** Implementing `build affected <target>`.
3. **Cache Statistics & Benchmarks:** Measurable console output (Hit ratios, time saved), as specified in §12. Not part of V1.
4. **Better Failure Reporting:** Rich CLI diagnostic outputs.

> **Scope as delivered.** Items 1 and 2 were pulled forward into V1: the scheduler runs independent targets concurrently (§7) and `build affected` is a V1 command (§9.2). Item 3 (benchmarks and cache statistics, §12) is not part of V1.

### 14.3 V3 Boundary (Optional / If Time Permits)
1. **Critical-Path Analysis:** DP algorithm to find the longest path in the DAG based on compile times.
2. **Cache Garbage Collection:** CLI command to delete orphaned artifacts from previous, no-longer-existing targets.
3. **Graph Export:** Export the DAG to DOT format for Graphviz visual rendering.

### 14.4 DO NOT BUILD (Strictly Out of Scope)
* **Distributed Systems:** Remote caching, distributed workers, cluster execution.
* **Compiler Tech:** Custom Java parsing, AST inspection, bytecode analysis, Annotation Processors.
* **Custom DSLs:** No Gradle/Groovy/Kotlin script parsers.
* **Infrastructure:** No Docker, Kubernetes, Redis, SQL, or Message Queues.
* **UI/Web:** No React dashboards, REST APIs, or IDE plugins.
* **Ecosystem:** No plugin system, multi-language support, or transitive package downloading.
* **Live Features:** No background file-watchers or live reload daemons.

---

## 15. SUCCESS CRITERIA
The project is considered complete when:
1. The engine successfully orchestrates compilation of a configured multi-target Java project by invoking the system `javac` with the required source paths, classpaths, output directories, and compiler arguments.
2. Modifying a target rebuilds that target and every transitive dependent that can be affected, while unaffected branches remain cached.
3. It detects and gracefully rejects circular dependencies.
4. It safely executes independent targets concurrently without race conditions.
5. The `--explain` output allows a user (or interviewer) to completely understand the engine's logical decisions.
6. The developer can fully defend every data structure, concurrency primitive, and graph algorithm used in an interview setting.

---

## 16. ENGINEERING PRINCIPLES
* **Simplicity over Sophistication:** Prefer clear, standard CS algorithms over black-box optimizations.
* **Correctness over Speed:** It is better to unnecessarily rebuild a target than to incorrectly use a stale cache.
* **Explainability:** The system must never make a decision it cannot justify to the user.
* **Maximum Signal:** Focus purely on systems engineering, caching, graphs, and concurrency. Avoid UI, networking, and boilerplate infrastructure.

> **Project Philosophy:** The goal is not to build the most sophisticated build system possible. The goal is to build the smallest system that demonstrates real engineering understanding of dependency analysis, incremental computation, caching, scheduling, concurrency, and failure handling.
