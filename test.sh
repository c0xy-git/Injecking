#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
sh ./build.sh
mkdir -p build/test-classes
find src/test/java -name '*.java' -print | sort > build/test-sources.list
javac --release 17 -encoding UTF-8 -cp build/classes -d build/test-classes @build/test-sources.list
java -Djava.awt.headless=true -ea -cp build/classes:build/test-classes io.injacking.AnalyzerTests
