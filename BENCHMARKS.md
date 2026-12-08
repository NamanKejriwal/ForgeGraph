# Benchmarks

I wanted real numbers for ForgeGraph before saying anything about speed, so I built a small benchmark, measured, made one change, and measured again with exactly the same setup. Every number below comes from `bench/run.sh`. The raw output of each session is in [`bench/results/before/`](bench/results/before/output.txt) and [`bench/results/after/`](bench/results/after/output.txt). The sweep and the day of coding are in [`bench/results/sweep/`](bench/results/sweep/output.txt) and [`bench/results/day/`](bench/results/day/output.txt), and the comparison with Maven and Gradle is in [`bench/results/tools/`](bench/results/tools/output.txt).

## In plain English: how much can change before ForgeGraph stops helping?

ForgeGraph is a build tool. It recompiles a Java project, but only the parts that changed and the parts that depend on them, and it reuses saved results for everything else. I compare it with plain `javac`, a single command that recompiles every file every time.

For this part I generated one project of 100 modules in 5 layers. Each module uses two modules from the layer below, so a change in a low layer ripples up and rebuilds a lot, while a change in the top layer rebuilds only itself. I changed 0, 1, 5, 10, 25, 50 and 100 modules, in two ways.

In the best case I changed the modules that the fewest other modules depend on, starting at the top layer and working down. The top layer holds only 20 modules, so from 25 changed modules upward the changes have to reach into lower layers. In the realistic case I picked modules at random. The picks are repeatable: the random seed is 42, and a bigger level keeps the picks of the smaller ones.

Each cell is the median of 7 timed runs, in seconds. The exact milliseconds, with min and max, are in [`sweep.csv`](bench/results/sweep/sweep.csv).

| Modules changed | Best case: modules rebuilt | Best case: ForgeGraph (s) | Best case: plain javac (s) | Realistic case: modules rebuilt | Realistic case: ForgeGraph (s) | Realistic case: plain javac (s) |
|---:|---:|---:|---:|---:|---:|---:|
| 0 | 0 | 0.18 | 0.75 | 0 | 0.17 | 0.71 |
| 1 | 1 | 0.35 | 0.73 | 1 | 0.35 | 0.72 |
| 5 | 5 | 0.42 | 0.72 | 11 | 0.48 | 0.71 |
| 10 | 10 | 0.48 | 0.72 | 27 | 0.61 | 0.72 |
| 25 | 25 | 0.59 | 0.72 | 70 | 0.88 | 0.70 |
| 50 | 50 | 0.75 | 0.72 | 84 | 0.99 | 0.75 |
| 100 | 100 | 1.01 | 0.71 | 100 | 1.03 | 0.72 |

- With nothing changed, ForgeGraph needs 0.18 s and plain `javac` 0.75 s. That 0.18 s is the price of starting up and checking that nothing changed.
- ForgeGraph stays faster than plain `javac` until somewhere between 25% and 50% of the modules change in the best case, and between 10% and 25% in the realistic case. Each is a range between two measured levels; I did not interpolate a single number. At 50% in the best case the two are about 5% apart (0.75 s against 0.72 s), which is inside the noise, so I read that row as a tie.
- The realistic case breaks even sooner because every rebuilt module drags its dependents along. Changing 10 random modules rebuilt 27, and changing 25 rebuilt 70 of the 100.
- When everything changes, ForgeGraph takes about 40% longer than plain `javac` (1.01 s against 0.71 s in the best case). It still hashes every file, makes one compiler call per module and saves its records after each one.

### A day of coding

I also wrote a fixed list of 50 rebuilds on the same project, meant to look like one workday: 10 builds with nothing changed (rebuilding out of habit), 27 that edit one to three modules in the top two layers, 10 that edit one module in the middle layer, and 3 that edit one module in the bottom layer. Five percent of 50 is 2.5. I rounded up to 3, which is the harsher choice for ForgeGraph because a bottom-layer edit rebuilds the most. The list is seeded, so it is the same every time. I ran the whole day three times, once with ForgeGraph and once with a full plain `javac` per build, and took the median total.

```text
50 builds: ForgeGraph 21.2 s total vs plain javac 41.9 s total (2.0× / 20.7 s saved)
```

Per build, ForgeGraph's median was 0.20 s when nothing changed, 0.46 s for top-layer edits, 0.51 s for a middle-layer edit and 0.62 s for a bottom-layer edit. Plain `javac` took about 0.8 s every time. All 150 ForgeGraph builds (50 builds on 3 days) passed every check.

The three days did not take the same time. ForgeGraph needed 20.0, 21.2 and 26.3 s; plain `javac` needed 37.8, 41.9 and 52.0 s. Plain `javac` never changed, so the computer itself must have slowed down during the run. I did not find out why. The ratio stayed between 1.9 and 2.0 on every day, so I trust the ratio more than the seconds. [`day.csv`](bench/results/day/day.csv) has one row per build with the median of the three days, and [`day-raw.csv`](bench/results/day/day-raw.csv) has every build.

### What this part does not show

- Real code. The modules are generated and tiny. Real classes take longer to compile, which would shrink ForgeGraph's own overhead as a share of the time.
- Other machines. One M2 laptop, one JDK, and the machine slowed by about a third during the day run.
- Other build tools. That comparison is in the next part, [Compared with Maven and Gradle](#compared-with-maven-and-gradle).
- Other dependency shapes. Every generated module depends on two modules in the layer below. A real project where most modules depend on one core module could rebuild far more per edit and break even sooner.
- Other random draws. The realistic case is one draw with seed 42. A different seed picks other modules, rebuilds a different number of them, and could move the break-even range.
- A measured workday. The mix in the day of coding is my guess at how people work, not data from real developers.

## Compared with Maven and Gradle

Plain `javac` is a baseline nobody uses on a 100-module project, so I also ran Maven and Gradle on the same generated project. Each tool gets its own copy of the sources. Every edit is made in every copy, and then the tools are timed one after another, so all of them build the same change at about the same moment. The raw output is in [`bench/results/tools/`](bench/results/tools/output.txt).

The six columns:

| Column | Command |
|---|---|
| Plain javac | `javac -d out @all-sources.txt`, as everywhere else in this document |
| ForgeGraph | `java -jar target/forgegraph.jar run` |
| Maven | `mvn -o -q compile` (Maven 3.9.16, compiler plugin 3.13.0) |
| Maven, parallel | `mvn -o -q -T 1C compile`, one thread per core |
| Gradle | `gradle --offline -q classes` (Gradle 9.9.3, with its daemon, which is Gradle's default) |
| Gradle, tuned | the same with `--parallel --configuration-cache` |

`BuildFiles` writes the poms and the Gradle files from the generator's own dependency map. Every tool runs on the same JDK 21 and stops after compiling: no tests and no jars.

### Five scenarios

Each cell is the median of 7 timed runs after 2 warm-up runs, in seconds. Every run, with min and max, is in [`scenarios-raw.csv`](bench/results/tools/scenarios-raw.csv) and [`scenarios.csv`](bench/results/tools/scenarios.csv).

| Scenario | Plain javac | ForgeGraph | Maven | Maven, parallel | Gradle | Gradle, tuned |
|---|---:|---:|---:|---:|---:|---:|
| Clean build | 0.72 | 1.06 | 2.99 | 2.07 | 1.87 | 0.93 |
| Nothing changed | 0.72 | 0.18 | 1.19 | 1.03 | 0.50 | 0.40 |
| 1 top-layer module edited | 0.72 | 0.35 | 1.40 | 1.25 | 0.52 | 0.41 |
| 1 middle-layer module edited | 0.82 | 0.53 | 1.73 | 1.46 | 0.57 | 0.44 |
| 1 bottom-layer module edited | 0.81 | 0.63 | 1.91 | 1.62 | 0.56 | 0.42 |

How many modules each tool recompiled:

| Scenario | ForgeGraph | Maven | Gradle |
|---|---:|---:|---:|
| 1 top-layer module edited | 1 | 1 | 1 |
| 1 middle-layer module edited | 6 | 6 | 1 |
| 1 bottom-layer module edited | 15 | 15 | 1 |

### The same 50 builds

This is the day of coding from above, with the same seed and so the same 50 builds, run on 3 fresh projects. Each number is the median of the three day totals, in seconds. [`day-raw.csv`](bench/results/tools/day-raw.csv) has every build.

| Tool | 50 builds (s) | The three days (s) | Modules recompiled per day |
|---|---:|---|---:|
| Maven | 77.2 | 75.7, 77.2, 93.7 | 200 |
| Maven, parallel | 65.2 | 63.5, 65.2, 80.5 | 200 |
| Plain javac | 37.6 | 37.4, 37.6, 46.8 | 5000 |
| Gradle | 25.9 | 25.4, 25.9, 32.0 | 65 |
| ForgeGraph | 20.7 | 20.4, 20.7, 25.1 | 200 |
| Gradle, tuned | 19.9 | 19.9, 19.5, 23.7 | 65 |

### What this says

- Tuned Gradle is the fastest over the 50 builds, 19.9 s against ForgeGraph's 20.7 s, and it was ahead on each of the three days. It is also faster on a clean build (0.93 s against 1.06 s) and on middle-layer and bottom-layer edits.
- Gradle does a third of the work. The day edits 65 modules. Gradle recompiled exactly those 65; ForgeGraph and Maven recompiled 200, because they also rebuild everything above each edited module. Every edit in this benchmark changes only a method body, and Gradle's compile avoidance knows that such a change cannot affect the modules that depend on it. ForgeGraph hashes raw source bytes and cannot tell.
- ForgeGraph is ahead of Gradle with default settings over the day (20.7 s against 25.9 s), and ahead of both Gradle columns when nothing changed (0.18 s against 0.40 s) and on a top-layer edit (0.35 s against 0.41 s). It starts a new JVM for every build; Gradle answers from a daemon that is already running.
- ForgeGraph is 3.1 to 3.7 times faster than Maven over the day. Plain `javac` also beats Maven in every row, even when Maven has nothing to compile. So that gap is mostly Maven's fixed cost per run and per module, which matters a lot when modules are this small and would matter less on real ones.
- Against plain `javac` the day came out at 1.8 times here (37.6 s against 20.7 s), not the 2.0 times of the earlier session (41.9 s against 21.2 s). Plain `javac` took about 0.75 s per build this time and about 0.84 s then. I trust neither number to more than that.
- The third day was about a quarter slower for every tool, as in the earlier day run. I still have not found out why. The order of the six columns is the same on all three days.

### What this part does not show

- Real code. The modules are tiny, so each tool's fixed costs dominate. ForgeGraph cannot put library jars on the classpath, so it cannot build a real Maven or Gradle project yet, and I could not run this comparison on one.
- Edits that change a signature. With those, Gradle has to recompile the modules that use the changed class, and its lead in modules recompiled would shrink.
- The checks behind the earlier numbers. Here a ForgeGraph build must rebuild exactly the expected modules; Maven and Gradle must exit with 0 and write new class files in every edited module. The byte-for-byte comparison with a clean build is in the day of coding above, not here.
- Tuning beyond what is listed. No Maven daemon (`mvnd`), no Gradle build cache, default JVM settings for every tool.
- Cold starts. Gradle's daemon is already running for every timed build. The first Gradle build of a session, which has to start the daemon, is not timed.

## Rerun it

You need JDK 21 and Maven. Point `JAVA_HOME` (or `JAVA_HOME_21`) at the JDK. I have only run the script on macOS.

```bash
bench/run.sh bench/results/after 10 50 200
```

This builds the jar, generates the test projects, runs every scenario and writes `results.md`, `raw.csv` and `output.txt` into the folder you name. It exits non-zero if any check fails. It took under 3 minutes after the change; before the change it took about 12.

To rerun the sweep and the day of coding on the 100-module project:

```bash
bench/run.sh sweep day
```

This writes `sweep.csv` into `bench/results/sweep/` and `day.csv`, `day-raw.csv` and `summary.txt` into `bench/results/day/`, with the full console output next to them. It took about 11 minutes here: roughly 4 for the sweep and 7 for the day.

To rerun the comparison with Maven and Gradle (`mvn` and `gradle` must be on the `PATH`):

```bash
bench/run.sh tools
```

This writes `scenarios.csv`, `scenarios-raw.csv`, `day-raw.csv` and `summary.txt` into `bench/results/tools/`. It took about 20 minutes here. Gradle keeps its daemon and caches in a temporary folder that is deleted at the end, so the run does not touch `~/.gradle`.

## Machine

- Apple M2, 8 cores, 16 GB RAM, macOS 27.2.1
- OpenJDK 21.0.11 for everything that is timed: the benchmark runner, ForgeGraph itself and the plain `javac` baseline. `bench/run.sh` picks the JDK itself: `JAVA_HOME_21` if it is set, otherwise `JAVA_HOME`, otherwise Homebrew's JDK 21 if it is installed.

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

### The sweep and the day of coding

Both use the timing described above and the checks described below. Every run is a separate `java -jar target/forgegraph.jar run` process, started from an up-to-date project after a real one-line code edit in each chosen module.

In the sweep, each level gets 2 warm-up runs and 7 measured runs. Plain `javac` is timed the same way right before each level, so every row has a baseline taken at the same moment; that is why the plain `javac` column moves a little from row to row. `modules_rebuilt` in `sweep.csv` is the size of the expected set. Every run checks that exactly that set was rebuilt, so a mismatch would have made the row `WRONG`, and none did.

The day has no warm-up runs, because each day starts on a fresh project and the three days are the repetitions. After every one of the 50 builds the artifacts are compared byte for byte with a clean build of a copy, outside the timer. The edit for build N writes the number N into the edited line, so every edit really changes the file. In `day.csv`, each time is the median of that build over the three days.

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
- Other build tools. The before-and-after sessions have no Maven or Gradle; that comparison is in [Compared with Maven and Gradle](#compared-with-maven-and-gradle). Gradle can tell that a change inside a method body does not affect the classes that depend on it, and skip them. ForgeGraph cannot: changing `t000` rebuilds everything above it.
- Other project shapes. In my generator, a change in `t000` reaches only 15 of 200 targets. A project where most targets depend on one core module would look worse for ForgeGraph.
- The `state.json` cost on its own. After every rebuilt target ForgeGraph re-reads, re-parses and rewrites all of `state.json`, and parsing it is O(n²) because each record copies the whole map. That cost is inside the clean-build numbers, but I did not measure it separately and did not fix it.
- Memory use. I did not measure it.
- A long-running daemon. Every run starts a new JVM, so JVM start-up (about 0.1 s here) is in every number.
