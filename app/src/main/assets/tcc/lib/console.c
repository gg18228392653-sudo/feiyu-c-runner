#include <dlfcn.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <strings.h>

static int horizontal_space(char value)
{
    return value == ' ' || value == '\t';
}

static int hex_digit(char c)
{
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
}

/* Only a standalone COLOR command belongs to the output window. */
static int console_color(const char *command, int *status)
{
    const char *p = command;
    while (horizontal_space(*p)) ++p;
    if (strncasecmp(p, "color", 5) != 0) return 0;
    p += 5;
    if (*p && !horizontal_space(*p)) return 0;
    while (horizontal_space(*p)) ++p;

    if (!*p) {
        *status = fputs("\033]FYCLR;-\007", stdout) < 0 || fflush(stdout) != 0 ? -1 : 0;
        return 1;
    }
    int first = hex_digit(*p++);
    if (first < 0) return 0;
    int second = hex_digit(*p);
    int bg = 0, fg = first;
    if (second >= 0) {
        bg = first;
        fg = second;
        ++p;
    }
    while (horizontal_space(*p)) ++p;
    if (*p) return 0;
    if (bg == fg) {
        *status = 1 << 8;
        return 1;
    }
    *status = fprintf(stdout, "\033]FYCLR;%X%X\007", bg, fg) < 0 || fflush(stdout) != 0 ? -1 : 0;
    return 1;
}

__attribute__((weak)) int system(const char *command)
{
    int status;
    if (command && console_color(command, &status)) return status;

    /* TinyCC's in-memory program is outside the dynamic linker's symbol table. */
    int (*libc_system)(const char *) = dlsym(RTLD_DEFAULT, "system");
    if (!libc_system) {
        errno = ENOSYS;
        return -1;
    }
    return libc_system(command);
}
