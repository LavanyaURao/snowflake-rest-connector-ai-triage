#!/usr/bin/env bash
set -euo pipefail

# End-to-End Demo Runner for Java REST Connector for Snowflake + AI Incident Triage
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${PROJECT_DIR}"

if [ -d "/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home" ]; then
  export JAVA_HOME="/Library/Java/JavaVirtualMachines/openjdk-17.jdk/Contents/Home"
  export PATH="${JAVA_HOME}/bin:${PATH}"
fi

if [ -f ".env" ]; then
  echo "Loading local .env credentials (Snowflake + Gemini)..."
  set -a
  # shellcheck disable=SC1091
  source ".env"
  set +a
fi

echo ""
echo ">>> Step 1/2: Running full JUnit 5 test suite..."
mvn test

echo ""
echo ">>> Step 2/2: Running End-to-End Live Connector + Snowflake + AI Triage Demo..."
mvn compile exec:java -Dexec.mainClass=com.ordersync.FinalDemoMain
