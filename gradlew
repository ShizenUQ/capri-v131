#!/bin/sh
# Fallback Gradle wrapper script (uses preinstalled gradle if wrapper jar is absent)
APP_HOME=$(cd "$(dirname "$0")" && pwd)
if [ -f "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" ]; then
  exec java -Xmx64m -Xms64m -jar "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" "$@"
elif command -v gradle >/dev/null 2>&1; then
  exec gradle "$@"
else
  echo "Gradle wrapper JAR not found and 'gradle' is not installed on PATH." >&2
  exit 1
fi
