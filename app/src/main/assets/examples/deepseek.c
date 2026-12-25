#include <feiyu_http.h>
#include <stdio.h>
#include <string.h>
#include <termios.h>
#include <unistd.h>

static int read_key(char *key, size_t capacity) {
    struct termios saved, hidden;
    if (tcgetattr(STDIN_FILENO, &saved) != 0) return 0;
    hidden = saved;
    hidden.c_lflag &= (tcflag_t) ~(ECHO | ECHONL);
    if (tcsetattr(STDIN_FILENO, TCSANOW, &hidden) != 0) return 0;
    fputs("DeepSeek API Key: ", stdout);
    fflush(stdout);
    char *line = fgets(key, (int) capacity, stdin);
    int restored = tcsetattr(STDIN_FILENO, TCSANOW, &saved);
    fputc('\n', stdout);
    if (!line || restored != 0) return 0;
    size_t end = strcspn(key, "\r\n");
    if (end == 0 || key[end] == '\0') return 0;
    for (size_t i = 0; i < end; i++) {
        if ((unsigned char) key[i] < 33 || (unsigned char) key[i] > 126) return 0;
    }
    key[end] = '\0';
    return 1;
}

static size_t print_body(const void *bytes, size_t count, void *context) {
    (void) context;
    return fwrite(bytes, 1, count, stdout);
}

int main(void) {
    const char *url = "https://api.deepseek.com/chat/completions";
    const char *json = "{\"model\":\"deepseek-flash\",\"messages\":["
            "{\"role\":\"user\",\"content\":\"What does printf do in C?\"}],"
            "\"thinking\":{\"type\":\"disabled\"},\"max_tokens\":256}";
    char key[512];
    if (!read_key(key, sizeof(key))) {
        fputs("No API key read from a private terminal.\n", stderr);
        return 1;
    }

    char authorization[sizeof(key) + 7];
    snprintf(authorization, sizeof(authorization), "Bearer %s", key);
    const feiyu_http_header headers[] = {
        {"Content-Type", "application/json"},
        {"Authorization", authorization}
    };
    const feiyu_http_options request = {
        .method = "POST", .url = url, .headers = headers, .header_count = 2,
        .body = json, .body_size = strlen(json), .timeout_ms = 60000
    };
    int status = 0;
    int result = feiyu_http_request(&request, print_body, NULL, &status);
    if (result != 0) {
        fprintf(stderr, "HTTPS: %s\n", feiyu_http_strerror(result));
        return 1;
    }
    printf("\nHTTP %d\n", status);
    return status >= 200 && status < 300 ? 0 : 1;
}
