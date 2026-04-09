#!/bin/bash
set -euo pipefail

# Build K/N framework and compile Swift host against it.
# Usage: ./run-with-swift.sh [debug|release]

BUILD_TYPE="${1:-debug}"
# Capitalize first letter (macOS-compatible)
FIRST="$(echo "${BUILD_TYPE:0:1}" | tr '[:lower:]' '[:upper:]')"
BUILD_TYPE_CAP="${FIRST}${BUILD_TYPE:1}"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

echo "=== Building K/N framework (${BUILD_TYPE}) ==="
./gradlew "link${BUILD_TYPE_CAP}FrameworkNative" --quiet

FRAMEWORK_DIR="build/bin/native/${BUILD_TYPE}Framework"
FRAMEWORK_PATH="${FRAMEWORK_DIR}/KNGCRepro.framework"

if [ ! -d "$FRAMEWORK_PATH" ]; then
    echo "ERROR: Framework not found at $FRAMEWORK_PATH"
    echo "Available builds:"
    ls -la build/bin/native/ 2>/dev/null || echo "  (none)"
    exit 1
fi

echo "Framework built: $FRAMEWORK_PATH"

echo ""
echo "=== Compiling Swift host ==="
swiftc \
    -F "$FRAMEWORK_DIR" \
    -framework KNGCRepro \
    -Xlinker -rpath -Xlinker "@executable_path" \
    -Xlinker -rpath -Xlinker "$(cd "$FRAMEWORK_DIR" && pwd)" \
    -o swift-host/reproducer \
    swift-host/main.swift

echo "Swift host compiled: swift-host/reproducer"

echo ""
echo "=== Running reproducer (framework + Swift host) ==="
echo "Press Ctrl+C to stop."
echo ""

export DYLD_FRAMEWORK_PATH="$(cd "$FRAMEWORK_DIR" && pwd)"
exec swift-host/reproducer
