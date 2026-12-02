#!/usr/bin/env bash
# Starts the visionkit debug console on http://127.0.0.1:8080 (or $1).
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
TASKS_JAR="$HOME/.m2/repository/com/wgh/visionkit/visionkit-tasks/0.1.0/visionkit-tasks-0.1.0.jar"

if [ ! -f "$TASKS_JAR" ]; then
  echo "[demo] visionkit artifacts not found, installing them from ../visionkit ..."
  (cd "$DIR/../visionkit" && mvn -q -DskipTests install)
fi

cd "$DIR"
mvn -q -DskipTests compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt

exec java -cp "target/classes:$(cat target/cp.txt)" com.wgh.visionkit.demo.DemoServer "${1:-8080}"
