#!/bin/bash
# Builds the native library on macOS or Linux and puts it where Gradle's -PnativeDir expects it.
#   scripts/build-native.sh OUTPUT OPENSSL_PREFIX [arm64|x86_64]    needs JAVA_HOME
set -euo pipefail
output=$1 openssl=$2
root=$(cd "$(dirname "$0")/.." && pwd)
machine=${3:-$(uname -m)}
arguments=()
if [ "$(uname)" = Darwin ]; then
	export MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-13.0}
	arguments+=("-DCMAKE_OSX_ARCHITECTURES=$machine")
	system=osx library=libfourd_jdbc.dylib
else
	system=linux library=libfourd_jdbc.so
fi
[ "$machine" = arm64 ] && machine=aarch64
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
cmake -S "$root/native" -B "$build" -DCMAKE_BUILD_TYPE=Release -DJAVA_HOME="$JAVA_HOME" \
	-DOPENSSL_ROOT_DIR="$openssl" ${arguments[@]+"${arguments[@]}"}
cmake --build "$build" --target fourd_jdbc --parallel 4
mkdir -p "$output/$system-$machine"
cp "$build/$library" "$output/$system-$machine/"
if [ "$system" = osx ]; then
	strip -x "$output/$system-$machine/$library"
	exported=$(nm -gU "$output/$system-$machine/$library" | awk '{print $3}')
else
	strip --strip-unneeded "$output/$system-$machine/$library"
	exported=$(nm -D --defined-only "$output/$system-$machine/$library" | awk '{print $3}')
fi
# Another OpenSSL in the same process must not meet ours.
if echo "$exported" | grep -v -E '^_?(Java_io_github_miyako_fourd_Native_|JNI_OnLoad)'; then
	echo "these names must not be exported" >&2
	exit 1
fi
