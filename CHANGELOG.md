# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/2.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- A benchmark that compares ForgeGraph with Maven and Gradle on the same generated project
  (`bench/run.sh tools`), with recorded results in `BENCHMARKS.md`.

### Changed

- The usage text calls the program `forgegraph` instead of `build`.
- `bench/run.sh` uses `JAVA_HOME` when it is set, instead of always using Homebrew's JDK 21 path.

### Removed

- `PROJECT_SPEC.md`, the brief the first version was built from. It no longer matched the code;
  `README.md` and `docs/DESIGN.md` describe what ForgeGraph does now.

## [1.0.0] - 2026-12-07

The first release.

### Added

- Incremental builds for Java projects described in `build.json`: a target is rebuilt only when its sources,
  compiler flags or a dependency changed, and everything else reuses validated cached output.
- SHA-256 content fingerprints per target, chained through dependencies, so an upstream change reaches every
  dependent and a reverted file is a cache hit again.
- A persistent cache in `.forgegraph/`. Compiles write to a staging directory and replace an artifact only
  after succeeding, and `state.json` is replaced atomically.
- Parallel builds on a bounded thread pool. A failed target blocks everything downstream of it, and
  independent targets still build.
- Six commands: `init`, `run`, `status`, `explain <target>`, `affected <target>` and `clean`, with a stated
  reason for every target in the run report and fixed exit codes.
- In-process compiling through `javax.tools`, instead of one `javac` process per target. This cut a clean
  build of 200 generated targets from 32.7 s to 1.6 s.
- A benchmark suite (`bench/run.sh`) with recorded results in `BENCHMARKS.md`.
- An example project in `examples/demo`.
- A GitHub Actions workflow that runs `mvn -B verify` on JDK 21.

[unreleased]: https://github.com/NamanKejriwal/ForgeGraph/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/NamanKejriwal/ForgeGraph/releases/tag/v1.0.0
