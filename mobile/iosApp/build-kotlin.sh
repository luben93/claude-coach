#!/usr/bin/env bash
# Xcode build phase: compiles the shared Kotlin code into SharedUI.framework.
set -euo pipefail

if [ "${OVERRIDE_KOTLIN_BUILD_IDE_SUPPORTED:-}" = "YES" ]; then
  exit 0 # the IDE has already built it
fi

# Xcode doesn't read the shell profile, so look up a JDK if none is set.
if [ -z "${JAVA_HOME:-}" ]; then
  JAVA_HOME="$(/usr/libexec/java_home -v 21+ 2>/dev/null || true)"
  if [ -z "$JAVA_HOME" ]; then
    for jdk in "$HOME"/.local/share/mise/installs/java/temurin-2[1-9]*; do
      if [ -x "$jdk/bin/java" ]; then JAVA_HOME="$jdk"; fi
    done
  fi
  if [ -z "$JAVA_HOME" ]; then
    echo "error: no JDK 21 or newer found; set JAVA_HOME" >&2
    exit 1
  fi
  export JAVA_HOME
fi

cd "$SRCROOT/.."
./gradlew :sharedUI:embedAndSignAppleFrameworkForXcode
