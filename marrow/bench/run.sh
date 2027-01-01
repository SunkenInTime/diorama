#!/bin/sh
# Builds the kernel benchmark and runs it: bench/run.sh <scene.bin> [rounds] [folder for pictures]
# BLOOD_DB is where the compiler keeps its cache.
set -e
here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$here/build/src" && rm -rf "$here/build/src/"*
cp "$here/package.blood" "$here/main.blood" "$here/../mod/bake/"*.blood "$here/build/src/"
cd "$here/build/src" && blood --no-color --db "${BLOOD_DB:-$here/build/db}" build diorama.bench.main --opt=3 -o "$here/build/bench"
exec "$here/build/bench" "$@"
