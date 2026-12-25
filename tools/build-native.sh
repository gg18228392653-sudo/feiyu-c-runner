#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
root=$PWD
ndk=${ANDROID_NDK_HOME:-$HOME/workspace/c-runner-toolchain/android-ndk-r27c}
archive=${1:-$HOME/workspace/c-runner-toolchain/tinycc.zip}
llvm=$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin
cc=$llvm/aarch64-linux-android26-clang
libs=$root/app/src/main/jniLibs/arm64-v8a
assets=$root/app/src/main/assets/tcc
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
unzip -q "$archive" -d "$work"
cd "$work/tinycc-mob"
./configure --cc="$cc" --ar="$llvm/llvm-ar" --cpu=arm64 --targetos=Android \
    --enable-static --extra-cflags='-O2 -fPIE -DCONFIG_RUNMEM_RO=1' \
    --extra-ldflags='-pie -Wl,-z,max-page-size=16384' \
    --sysincludepaths='{B}/../include:{B}/../include/aarch64-linux-android' \
    --libpaths='{B}:/system/lib64' --crtprefix='{B}' \
    --tcc-switches=-D__ANDROID_API__=26
python3 - <<'PY'
from pathlib import Path
p = Path('tccrun.c')
s = p.read_text()
old = '    fflush(stdout);\n    fflush(stderr);'
assert s.count(old) == 1
p.write_text(s.replace(old, old + '\n    setvbuf(stdout, NULL, _IONBF, 0);'))
PY
# The header generator is run on the build host.
cc -DC2STR conftest.c -o c2str.exe
./c2str.exe include/tccdefs.h tccdefs_.h
make -j2 tcc LIBS="-lm -ldl"
"$llvm/llvm-strip" --strip-debug tcc
install -m 755 tcc "$libs/libtcc.so"
"$cc" -O2 -fPIC -fno-stack-protector -c lib/runmain.c -o "$assets/lib/runmain.o"
for header in stdarg.h stddef.h stdbool.h stdalign.h stdnoreturn.h float.h; do
    install -m 644 "include/$header" "$assets/include/$header"
done
"$cc" -Wall -Wextra -Werror -O2 -shared -fPIC -Wl,-z,max-page-size=16384 \
    "$root/app/src/main/c/pty.c" -o "$libs/libpty.so"
