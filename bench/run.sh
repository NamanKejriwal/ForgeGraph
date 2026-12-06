#!/usr/bin/env bash
# Runs the ForgeGraph benchmark on JDK 21.
# Usage: bench/run.sh <outDir> <size> [size...]     e.g. bench/run.sh bench/results/before 10 50 200
set -euo pipefail

if [ $# -lt 2 ]; then
  echo "Usage: bench/run.sh <outDir> <size> [size...]" >&2
  exit 2
fi
OUT="$1"
shift

# Every timed run uses JDK 21: the runner, ForgeGraph itself (which compiles with its own JVM's compiler),
# and the javac command used as the baseline.
export JAVA_HOME="${JAVA_HOME_21:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:$PATH"

cd "$(dirname "$0")/.."
mkdir -p "$OUT"

# Build the jar and the benchmark classes. Tests are skipped here; run 'mvn verify' separately.
mvn -q package -DskipTests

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
  java -cp target/test-classes:target/classes com.forgegraph.bench.Benchmark "$OUT" "$@"
} 2>&1 | tee "$OUT/output.txt"
exit "${PIPESTATUS[0]}"
