#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
command -v javac >/dev/null 2>&1 || { echo 'JDK 17 이상을 설치하고 javac를 PATH에 추가하세요.' >&2; exit 1; }
rm -rf build/classes
mkdir -p build/classes
find src/main/java -name '*.java' -print | sort > build/sources.list
javac --release 17 -encoding UTF-8 -d build/classes @build/sources.list
cp -R src/main/resources/. build/classes/
jar --create --file build/injacking.jar --main-class io.injacking.Main -C build/classes .
echo '빌드 완료: build/injacking.jar'
echo '실행: java -jar build/injacking.jar'
