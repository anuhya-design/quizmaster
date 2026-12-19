#!/usr/bin/env sh
set -e

cd "$(dirname "$0")"
mkdir -p out
find src -name '*.java' -print > out/sources.txt
javac -encoding UTF-8 \
    -cp "resources:lib/sqlite-jdbc-3.50.3.0.jar:lib/slf4j-api-1.7.36.jar" \
    -d out @out/sources.txt
java --enable-native-access=ALL-UNNAMED \
    -cp "out:resources:lib/sqlite-jdbc-3.50.3.0.jar:lib/slf4j-api-1.7.36.jar:lib/slf4j-nop-1.7.36.jar" \
    quizmaster.QuizMasterApp
