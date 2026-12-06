#!/usr/bin/env bash
# Runs the ForgeGraph benchmarks on JDK 21.
# Usage:
#   bench/run.sh <outDir> <size> [size...]   target-count benchmark, e.g. bench/run.sh bench/results/before 10 50 200
#   bench/run.sh sweep [day]                 "% changed" sweep and/or "a day of coding", on 100 modules;
#                                            results go to bench/results/sweep and bench/results/day
set -euo pipefail

usage() {
  echo "Usage: bench/run.sh <outDir> <size> [size...]" >&2
  echo "       bench/run.sh sweep [day]" >&2
  exit 2
}

# Decide the mode first, so a typo fails before the slow build.
case "${1:-}" in
  sweep|day)
    for part in "$@"; do
      [ "$part" = "sweep" ] || [ "$part" = "day" ] || usage
    done
    ;;
  *)
    [ $# -ge 2 ] || usage
    ;;
esac

# Every timed run uses JDK 21: the runner, ForgeGraph itself (which compiles with its own JVM's compiler),
# and the javac command used as the baseline.
export JAVA_HOME="${JAVA_HOME_21:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$(dirname "$0")/.."

# Build the jar and the benchmark classes. Tests are skipped here; run 'mvn verify' separately.
mvn -q package -DskipTests

# run_one <outDir> <MainClass> [args...]: prints the machine, runs the class, keeps everything in <outDir>/output.txt.
run_one() {
  local out="$1" main="$2"
  shift 2
  mkdir -p "$out"
  {
    echo "== Machine"
    echo "CPU:   $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores"
    echo "RAM:   $(( $(sysctl -n hw.memsize) / 1024 / 1024 / 1024 )) GB"
    echo "OS:    macOS $(sw_vers -productVersion)"
    echo "java:  $(command -v java)"
    java -version 2>&1 | sed 's/^/       /'
    echo "javac: $(command -v javac) ($(javac -version 2>&1))"
    echo "Date:  $(date '+%Y-%m-%d %H:%M')"
    echo
    java -cp target/test-classes:target/classes "com.forgegraph.bench.$main" "$out" "$@"
  } 2>&1 | tee "$out/output.txt"
}

case "$1" in
  sweep|day)
    # Keep going if one part reports WRONG, so the other still runs; the script still exits non-zero.
    status=0
    for part in "$@"; do
      if [ "$part" = "sweep" ]; then
        run_one bench/results/sweep SweepBenchmark || status=1
      else
        run_one bench/results/day DayBenchmark || status=1
      fi
    done
    exit "$status"
    ;;
  *)
    OUT="$1"
    shift
    run_one "$OUT" Benchmark "$@"
    ;;
esac
