# Benchmarks

I wanted real numbers for ForgeGraph before saying anything about speed, so I built a small benchmark, measured, made one change, and measured again with exactly the same setup. Every number below comes from `bench/run.sh`. The raw output of each session is in [`bench/results/before/`](bench/results/before/output.txt) and [`bench/results/after/`](bench/results/after/output.txt).

## Rerun it

```bash
bench/run.sh bench/results/after 10 50 200
```

This builds the jar, generates the test projects, runs every scenario and writes `results.md`, `raw.csv` and `output.txt` into the folder you name. It exits non-zero if any check fails. It took under 3 minutes after the change; before the change it took about 12.

## Machine

- Apple M2, 8 cores, 16 GB RAM, macOS 27.2.1
- OpenJDK 21.0.11 for everything that is timed: the benchmark runner, ForgeGraph itself and the plain `javac` baseline. `bench/run.sh` sets `JAVA_HOME` so this does not depend on what is on the `PATH`.

## What is measured

### Test projects

`ProjectGenerator` writes fake projects with 10, 50 and 200 targets. The targets sit in 5 layers. Each target in a layer depends on two targets in the layer below, and its code really calls into them, so it cannot compile without them. Every target has 5 small classes. Target `t000` is at the bottom; the last target is at the top, and nothing depends on it.

### Scenarios

For each size:

1. Clean build: the `.forgegraph` cache is deleted first.
2. No change: run again with nothing edited.
3. A one-line code change in a top-layer target: exactly 1 target should rebuild.
4. A one-line code change in `t000`: `t000` and everything above it should rebuild.
5. A comment-only change in `t000`: ForgeGraph hashes the raw bytes of the source files, so this rebuilds the same targets as scenario 4. That is by design.

Each run makes a fresh edit (a new number or a new comment), so no run can be a cache hit by accident.

### Baseline

One `javac -d out @all-sources.txt` over every source file in the project. It is what you would do with no build tool at all: one JVM start, one compiler call, and it does not care what changed, so its time is the same for every scenario. ForgeGraph has no switch to turn caching off; its clean-build row is the "no cache" number.

### Timing

Every run is a separate `java -jar target/forgegraph.jar run` process, timed from outside with `System.nanoTime()` from start to exit. So each number includes starting the JVM. Edits and deleting the cache happen before the timer starts. Each scenario gets 2 warm-up runs that are thrown away, then 7 measured runs. I report the median, with min and max in the result files.

### Correctness

A fast build that is sometimes wrong is a failure, so every run is checked:

- After every run: the exit code must be 0, and the targets on the `REBUILT` lines must be exactly the expected set. The expected set comes from the generator's own dependency map, never from ForgeGraph's `affected` command, so ForgeGraph is not grading itself.
- After every scenario: the sources are copied to a new folder and built from scratch, and every file in the two `.forgegraph/artifacts` folders must match byte for byte.
- If any check fails, the row says `WRONG` and the script exits with an error.

All 30 rows (15 before, 15 after) passed every check. `BenchScenariosTest` runs the same scenarios as a normal JUnit test on a 10-target project, using the real compiler.

## The change between the two sessions

Before, ForgeGraph started a separate `javac` process for every target it rebuilt. Each one is a new JVM that has to start up and load the compiler from scratch, about 0.27 s on this machine even for a tiny file.

After, ForgeGraph calls the JDK's compiler inside its own JVM through `javax.tools` (`ToolProvider.getSystemJavaCompiler()` and `JavaCompiler.getTask(...)`), which is also what Maven's compiler plugin does by default. Nothing else changed: same fingerprints, cache checks, planner, scheduler, flags, classpath and staging folder.

### Threads

Up to 8 compiles run at the same time on the worker threads. The `javax.tools` docs do not say a compiler object or a file manager is safe to share between threads; they only say a `JavaFileManager` "is not required to support multi-threaded access". So I do not share anything. Every compile asks `getSystemJavaCompiler()` for its compiler, makes its own file manager and closes it at the end. On JDK 21 each call to `getSystemJavaCompiler()` returns a new compiler object (I checked; the docs do not promise it). A test compiles 8 files on 8 threads at the same moment and checks that each result and each error message belongs to the right file.

### Memory

All compiles now share one JVM heap. I did not add `-Xmx` or any other setting. The 200-target runs used the default heap and none of them ran out of memory. I did not measure peak memory.

## Results: before and after

Times are medians in milliseconds. The plain `javac` baseline was measured in both sessions, so both numbers are shown (before / after).

| Scenario | Targets | Before | After | Plain `javac` (before / after) | Rebuilt |
|---|---:|---:|---:|---:|---:|
| clean build | 10 | 1895 | 457 | 390 / 354 | 100% |
| no change | 10 | 115 | 117 | 390 / 354 | 0% |
| code edit, top-layer target | 10 | 387 | 326 | 390 / 354 | 10% |
| code edit, `t000` | 10 | 1667 | 468 | 390 / 354 | 90% |
| comment edit, `t000` | 10 | 1513 | 462 | 390 / 354 | 90% |
| clean build | 50 | 8135 | 696 | 534 / 555 | 100% |
| no change | 50 | 161 | 149 | 534 / 555 | 0% |
| code edit, top-layer target | 50 | 533 | 331 | 534 / 555 | 2% |
| code edit, `t000` | 50 | 2642 | 512 | 534 / 555 | 30% |
| comment edit, `t000` | 50 | 2988 | 516 | 534 / 555 | 30% |
| clean build | 200 | 32685 | 1565 | 1224 / 1004 | 100% |
| no change | 200 | 269 | 206 | 1224 / 1004 | 0% |
| code edit, top-layer target | 200 | 649 | 402 | 1224 / 1004 | 1% |
| code edit, `t000` | 200 | 2885 | 605 | 1224 / 1004 | 8% |
| comment edit, `t000` | 200 | 3062 | 607 | 1224 / 1004 | 8% |

Min and max for every row are in `bench/results/*/results.md`.

## What the numbers say

### Clean builds: ForgeGraph still loses

After the change, a clean build of 200 targets takes 1565 ms against 1004 ms for one plain `javac` call. At 10 targets it is 457 against 354, and at 50 it is 696 against 555. It has to hash every file, compile 200 targets as 200 separate compiler tasks (a target cannot start until its two dependencies are done, so the work comes in 5 waves), and write `state.json` after every target. One `javac` call over everything does none of that.

### Small changes: ForgeGraph mostly wins

Compared with the after-session baseline:

- No change: 117 vs 354 ms at 10 targets, 149 vs 555 at 50, 206 vs 1004 at 200.
- One top-layer target changed: 326 vs 354, 331 vs 555, 402 vs 1004.
- `t000` changed (8% of the targets rebuilt at 200): 605 vs 1004. At 50 targets (30% rebuilt) it is 512 vs 555, too close to call. At 10 targets, where `t000` drags in 90% of the project, it loses: 468 vs 354.

### Why in-process compiling helped

The 200-target clean build went from 32.7 s to 1.6 s, and the `t000` edits got 3.3 to 5.8 times faster. My explanation, which I did not measure piece by piece: before, every rebuilt target paid for a fresh JVM that loaded the compiler cold, and up to 8 of those JVMs started at once on 8 cores and competed for the CPU. Now the compiler is loaded once per ForgeGraph run. The JVM compiles the busy parts of `javac` to machine code once, and every later target in the same run reuses that.

### Comment edits cost the same as code edits

At 200 targets a comment edit took 607 ms and a code edit 605 ms. The fingerprint is a hash of the raw file bytes, so ForgeGraph cannot tell a comment from code. I chose this on purpose: an extra rebuild only costs time, while reusing a stale artifact would give a wrong build.

### The one slower row, and how big the noise is

No change at 10 targets went from 115 to 117 ms. The ranges overlap (107 to 126 ms before, 117 to 120 ms after), so this is within the noise. A no-change run compiles nothing, but it does now load 5 `javax.tools` classes it never uses, because the compiler wrapper is created at start-up. In the JVM's class-load log those loads, together with the wrapper and its lambda, all happen within about 4 ms (0.027 s to 0.031 s), so they can cost at most a few milliseconds. The plain `javac` baseline, whose code did not change at all, moved by 4 to 18% between the two sessions (390 to 354, 534 to 555, 1224 to 1004 ms). Read differences of that size between sessions as noise.

## What this benchmark does not show

- Real projects. The code is generated and tiny: 5 small classes per target. Real classes take longer to compile, which would make the compiler's share of the time bigger and ForgeGraph's own overhead smaller.
- Other machines. One M2 laptop and one JDK. Runs happen back to back, so the operating system's file cache is warm. I did not close other apps or control for them.
- Other build tools. There is no comparison with Maven or Gradle. Gradle, for example, can tell that a change inside a method body does not affect the classes that depend on it, and skip them. ForgeGraph cannot: changing `t000` rebuilds everything above it.
- Other project shapes. In my generator, a change in `t000` reaches only 15 of 200 targets. A project where most targets depend on one core module would look worse for ForgeGraph.
- The `state.json` cost on its own. After every rebuilt target ForgeGraph re-reads, re-parses and rewrites all of `state.json`, and parsing it is O(n²) because each record copies the whole map. That cost is inside the clean-build numbers, but I did not measure it separately and did not fix it.
- Memory use. I did not measure it.
- A long-running daemon. Every run starts a new JVM, so JVM start-up (about 0.1 s here) is in every number.
