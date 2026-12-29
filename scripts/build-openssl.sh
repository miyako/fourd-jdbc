#!/bin/bash
# Builds static OpenSSL libraries on macOS or Linux.
#   scripts/build-openssl.sh PREFIX [arm64|x86_64]    the architecture is for macOS only
set -euo pipefail
version=3.5.10
sha256=809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03
prefix=$1
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
curl -fsSL "https://github.com/openssl/openssl/releases/download/openssl-$version/openssl-$version.tar.gz" -o openssl.tar.gz
if [ "$(uname)" = Darwin ]; then
	export MACOSX_DEPLOYMENT_TARGET=${MACOSX_DEPLOYMENT_TARGET:-13.0}
	echo "$sha256  openssl.tar.gz" | shasum -a 256 -c -
	target=darwin64-${2:-$(uname -m)}-cc
	jobs=$(sysctl -n hw.ncpu)
else
	echo "$sha256  openssl.tar.gz" | sha256sum -c -
	target=linux-$(uname -m)
	jobs=$(nproc)
fi
tar xzf openssl.tar.gz
cd "openssl-$version"
./Configure "$target" no-shared no-tests no-apps no-docs no-module no-legacy -fPIC \
	--prefix="$prefix" --libdir=lib --openssldir=/etc/ssl
make -j"$jobs" >/dev/null
make install_sw >/dev/null
ls -l "$prefix/lib"
