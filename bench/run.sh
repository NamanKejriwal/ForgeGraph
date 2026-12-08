#!/usr/bin/env bash
# Runs the ForgeGraph benchmarks on JDK 21.
# Usage:
#   bench/run.sh <outDir> <size> [size...]   target-count benchmark, e.g. bench/run.sh bench/results/before 10 50 200
#   bench/run.sh sweep [day] [tools]         "% changed" sweep, "a day of coding" and/or the comparison with
#                                            Maven and Gradle, on 100 modules; results go to
#                                            bench/results/sweep, bench/results/day and bench/results/tools.
#                                            'tools' needs mvn and gradle on the PATH.
set -euo pipefail

usage() {
  echo "Usage: bench/run.sh <outDir> <size> [size...]" >&2
  echo "       bench/run.sh sweep [day] [tools]" >&2
  exit 2
}

# Decide the mode first, so a typo fails before the slow build.
case "${1:-}" in
  sweep|day|tools)
    for part in "$@"; do
      [ "$part" = "sweep" ] || [ "$part" = "day" ] || [ "$part" = "tools" ] || usage
    done
    ;;
  *)
    [ $# -ge 2 ] || usage
    ;;
esac

# Every timed run uses one JDK: the runner, ForgeGraph itself (which compiles with its own JVM's compiler),
# and the javac command used as the baseline. The JDK is JAVA_HOME_21 if set, else JAVA_HOME if set,
# else Homebrew's JDK 21 if it is installed, else whatever java is on the PATH. The recorded results used JDK 21.
HOMEBREW_JDK_21=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home
if [ -n "${JAVA_HOME_21:-}" ]; then
  export JAVA_HOME="$JAVA_HOME_21"
elif [ -z "${JAVA_HOME:-}" ] && [ -d "$HOMEBREW_JDK_21" ]; then
  export JAVA_HOME="$HOMEBREW_JDK_21"
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi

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
    if [ "$(uname -s)" = "Darwin" ]; then
      echo "CPU:   $(sysctl -n machdep.cpu.brand_string), $(sysctl -n hw.ncpu) cores"
      echo "RAM:   $(( $(sysctl -n hw.memsize) / 1024 / 1024 / 1024 )) GB"
      echo "OS:    macOS $(sw_vers -productVersion)"
    else
      echo "CPU:   $(getconf _NPROCESSORS_ONLN) cores"
      echo "OS:    $(uname -sr)"
    fi
    echo "java:  $(command -v java)"
    java -version 2>&1 | sed 's/^/       /'
    echo "javac: $(command -v javac) ($(javac -version 2>&1))"
    echo "Date:  $(date '+%Y-%m-%d %H:%M')"
    echo
    java -cp target/test-classes:target/classes "com.forgegraph.bench.$main" "$out" "$@"
  } 2>&1 | tee "$out/output.txt"
}

case "$1" in
  sweep|day|tools)
    # Keep going if one part reports WRONG, so the other still runs; the script still exits non-zero.
    status=0
    for part in "$@"; do
      case "$part" in
        sweep) run_one bench/results/sweep SweepBenchmark || status=1 ;;
        day)   run_one bench/results/day DayBenchmark || status=1 ;;
        tools) run_one bench/results/tools ToolsBenchmark || status=1 ;;
      esac
    done
    exit "$status"
    ;;
  *)
    OUT="$1"
    shift
    run_one "$OUT" Benchmark "$@"
    ;;
esac
