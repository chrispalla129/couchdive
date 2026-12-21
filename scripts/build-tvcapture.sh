#!/bin/sh
# Rebuilds the capture helper that ships in app/src/main/jniLibs. Needs clang and Android Build Tools, not the NDK.
set -eu
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
lld=$(ls "$ANDROID_HOME"/build-tools/*/lld-bin/lld | tail -1)
out=app/src/main/jniLibs/armeabi-v7a/libtvcapture.so
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
ln -s "$lld" "$work/ld.lld"
# 32-bit only, like the TCL library it loads.
flags="--target=armv7a-linux-androideabi33 -marm -Os -fPIE -fno-stack-protector -fno-builtin -ffile-prefix-map=$PWD=."
# Stand-ins for the TV's libraries: linking only needs the names.
stub() {
    name=$1; shift
    for symbol in "$@"; do echo "void $symbol(void) {}"; done > "$work/$name.c"
    clang $flags -fPIC -w -c "$work/$name.c" -o "$work/$name.o"
    "$work/ld.lld" -shared -soname "$name.so" -o "$work/$name.so" "$work/$name.o"
}
stub libc __libc_init atoi strlen puts socket connect read write alarm
stub libdl dlopen dlsym
clang $flags -Wall -Werror -c kernel/tvcapture/tvcapture.c -o "$work/tvcapture.o"
"$work/ld.lld" -pie --strip-all --hash-style=both -z noexecstack -z max-page-size=16384 --build-id=none \
    -dynamic-linker /system/bin/linker -o "$out" "$work/tvcapture.o" "$work/libc.so" "$work/libdl.so"
ls -l "$out"
