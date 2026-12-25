#!/usr/bin/env python3
import errno
import os
import pty
import re
import select
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1] / 'app/src/main/assets/tcc'
HEADERS = 'stdio stdlib string math ctype time stdint stddef stdarg limits errno assert signal locale setjmp'.split()
INCLUDES = ''.join(f'#include <{header}.h>\n' for header in HEADERS)
PROGRAM = INCLUDES + r'''
struct Pair { int x, y; };
int main(void) {
    struct Pair p;
    printf("First: ");
    if (scanf("%d", &p.x) != 1) return 1;
    printf("Second: ");
    if (scanf("%d", &p.y) != 1) return 2;
    printf("Sum=%d sqrt=%.2f\n", p.x+p.y, sqrt((double)p.y));
    return 7;
}
'''


def verify_input(command, work, mode):
    master = slave = None
    if mode == 'PTY':
        master, slave = pty.openpty()
    channel = slave if slave is not None else subprocess.PIPE
    with subprocess.Popen(command, cwd=work, stdin=channel, stdout=channel,
                          stderr=subprocess.STDOUT) as child:
        if slave is not None:
            os.close(slave)
        reader = master if master is not None else child.stdout.fileno()
        writer = master if master is not None else child.stdin.fileno()
        transcript = b''

        def expect(token):
            nonlocal transcript
            deadline = time.monotonic() + 5
            while token not in transcript:
                if not select.select([reader], [], [], max(0, deadline-time.monotonic()))[0]:
                    raise AssertionError(f'{mode}: waiting for {token!r}: {transcript!r}')
                try:
                    block = os.read(reader, 4096)
                except OSError as error:
                    if error.errno != errno.EIO:
                        raise
                    block = b''
                if not block:
                    raise AssertionError(f'{mode}: missing {token!r}: {transcript!r}')
                transcript += block

        try:
            expect(b'First: ')
            os.write(writer, b'4\n')
            expect(b'Second: ')
            os.write(writer, b'9\n')
            expect(b'Sum=13 sqrt=3.00')
            assert child.wait(timeout=5) == 7
            print(f'{mode}: both prompts preceded input, sum and math matched, exit 7')
        finally:
            if child.poll() is None:
                child.kill()
            if master is not None:
                os.close(master)


with tempfile.TemporaryDirectory() as work:
    work = Path(work)
    (work/'active.c').write_text(PROGRAM)
    compiler = sys.argv[2:]
    if sys.argv[1] == 'android':
        include, lib = ROOT/'include', ROOT/'lib'
        compiler += [f'-I{include}', f'-I{include / "aarch64-linux-android"}',
                     f'-B{lib}', f'-L{lib}', '-L/system/lib64']
        (work/'headers.c').write_text(INCLUDES)
        subprocess.run(compiler + ['-E', '-o', os.devnull, 'headers.c'], cwd=work, check=True)
        print(f'{len(HEADERS)} packaged headers and active transitive includes preprocess successfully')
    verify_input(compiler + ['-lm', '-run', 'active.c'], work, 'PTY')
    if sys.argv[1] == 'android':
        verify_input(compiler + ['-lm', '-run', 'active.c'], work, 'pipes')
    (work/'active.c').write_text('int main(void) {\n    return missing;\n}\n')
    bad = subprocess.run(compiler + ['-lm', '-run', 'active.c'], cwd=work,
                         text=True, capture_output=True, timeout=5)
    assert bad.returncode != 0 and re.search(r'^active\.c:2:(?:\d+:)?\s*error:', bad.stderr, re.M), bad.stderr
    print('Compile error: active.c line 2, nonzero exit')
