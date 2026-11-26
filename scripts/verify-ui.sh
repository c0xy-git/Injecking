#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
sh ./test.sh
if [ "$#" -eq 0 ]; then set -- work/verification/ui; fi
java -ea -Djava.awt.headless=false -cp build/classes:build/test-classes io.injacking.ui.UiSmokeTests "$@"
