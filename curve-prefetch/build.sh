#!/bin/bash
set -euo pipefail
: "${1:?pass the mapped NeoForge server classpath including Create and Ponder}"
cd "$(dirname "$0")"
mkdir -p build
work=$(mktemp -d build/classes.XXXXXXXX)
trap 'rm -rf -- "$work"' EXIT
javac --release 21 -encoding UTF-8 -proc:none -cp "$1" -d "$work" src/dev/curves/prefetch/CurvePrefetch.java
jar --create --file build/Create-Curve-Prefetch.jar -C "$work" . -C resources .
sha256sum build/Create-Curve-Prefetch.jar
