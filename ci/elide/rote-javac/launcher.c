/*
 * Run the unmodified SDK compiler with its own plugin module. Only javac's VM sees the
 * service provider. The application module path, class path and processor paths are unchanged.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define MODULE "-J--add-modules=dev.elide.javac"
#define API "-J--add-exports=jdk.compiler/com.sun.tools.javac.api=dev.elide.javac"
#define UTIL "-J--add-exports=jdk.compiler/com.sun.tools.javac.util=dev.elide.javac"

#ifdef _WIN32
#include <windows.h>
#include <wchar.h>
#define WIDEN1(s) L##s
#define WIDEN(s) WIDEN1(s)
#define CAPACITY 32768

static int compatible(int argc, wchar_t **argv) {
    for (int i = 1; i < argc; i++) {
        if (wcscmp(argv[i], L"-proc:none") == 0 || wcscmp(argv[i], L"-proc:only") == 0 ||
                wcsncmp(argv[i], L"-J--module-path", 15) == 0 || wcsncmp(argv[i], L"-J-p", 4) == 0 ||
                wcsncmp(argv[i], L"-J--limit-modules", 17) == 0 || wcscmp(argv[i], L"-J-Dsvm.rote.javac=false") == 0) {
            return 0;
        }
    }
    return 1;
}

static int plugin_file(const wchar_t *path) {
    DWORD attributes = GetFileAttributesW(path);
    return attributes != INVALID_FILE_ATTRIBUTES && !(attributes & FILE_ATTRIBUTE_DIRECTORY);
}

int wmain(int argc, wchar_t **argv) {
    static wchar_t directory[CAPACITY], compiler[CAPACITY], module[CAPACITY], command[CAPACITY];
    DWORD count = GetModuleFileNameW(NULL, directory, CAPACITY);
    if (count == 0 || count >= CAPACITY) {
        return 1;
    }
    wchar_t *slash = wcsrchr(directory, L'\\');
    if (!slash) {
        return 1;
    }
    *slash = 0;
    if (swprintf(compiler, CAPACITY, L"%ls\\javac-sdk.exe", directory) < 0) {
        return 1;
    }
    /* Keep the caller's exact quoting, including empty strings and escaped quotes. */
    const wchar_t *args = GetCommandLineW();
    int quoted = 0;
    while (*args && (quoted || (*args != L' ' && *args != L'\t'))) {
        if (*args == L'"') {
            quoted = !quoted;
        }
        ++args;
    }
    int size = -1;
    if (compatible(argc, argv) && !wcschr(directory, L';') &&
            swprintf(module, CAPACITY, L"%ls\\..\\lib\\svm\\rote-javac.jar", directory) >= 0 &&
            plugin_file(module)) {
        size = swprintf(command, CAPACITY, L"\"%ls\" \"-J--module-path=%ls\" " WIDEN(MODULE) L" "
                        WIDEN(API) L" " WIDEN(UTIL) L"%ls", compiler, module, args);
    }
    if (size < 0 && swprintf(command, CAPACITY, L"\"%ls\"%ls", compiler, args) < 0) {
        fwprintf(stderr, L"javac arguments exceed the Windows command line limit\n");
        return 1;
    }
    STARTUPINFOW startup = {0};
    PROCESS_INFORMATION process = {0};
    startup.cb = sizeof(startup);
    if (!CreateProcessW(compiler, command, NULL, NULL, TRUE, 0, NULL, NULL, &startup, &process)) {
        fwprintf(stderr, L"Cannot launch %ls (error %lu)\n", compiler, GetLastError());
        return 1;
    }
    CloseHandle(process.hThread);
    DWORD status = 1;
    if (WaitForSingleObject(process.hProcess, INFINITE) == WAIT_OBJECT_0) {
        GetExitCodeProcess(process.hProcess, &status);
    }
    CloseHandle(process.hProcess);
    return (int)status;
}
#else
#include <limits.h>
#include <sys/stat.h>
#include <unistd.h>
#ifdef __APPLE__
#include <mach-o/dyld.h>
#endif

static int compatible(int argc, char **argv) {
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-proc:none") == 0 || strcmp(argv[i], "-proc:only") == 0 ||
                strncmp(argv[i], "-J--module-path", 15) == 0 || strncmp(argv[i], "-J-p", 4) == 0 ||
                strncmp(argv[i], "-J--limit-modules", 17) == 0 || strcmp(argv[i], "-J-Dsvm.rote.javac=false") == 0) {
            return 0;
        }
    }
    return 1;
}

int main(int argc, char **argv) {
    char directory[PATH_MAX], compiler[PATH_MAX + 32], module[PATH_MAX + 64];
#ifdef __APPLE__
    char path[PATH_MAX];
    uint32_t length = sizeof(path);
    if (_NSGetExecutablePath(path, &length) || !realpath(path, directory)) {
        return 1;
    }
#else
    ssize_t length = readlink("/proc/self/exe", directory, sizeof(directory));
    if (length < 0 || (size_t)length == sizeof(directory)) {
        perror("Cannot locate javac");
        return 1;
    }
    directory[length] = '\0';
#endif
    char *slash = strrchr(directory, '/');
    if (!slash) {
        return 1;
    }
    *slash = '\0';
    snprintf(compiler, sizeof(compiler), "%s/javac-sdk", directory);
    const char *prefix = "-J--module-path=";
    snprintf(module, sizeof(module), "%s%s/../lib/svm/rote-javac.jar", prefix, directory);
    struct stat info;
    const char *jar = module + strlen(prefix);
    if (compatible(argc, argv) && !strchr(directory, ':') && stat(jar, &info) == 0 && S_ISREG(info.st_mode) && access(jar, R_OK) == 0) {
        char **args = calloc((size_t)argc + 5, sizeof(*args));
        if (args) {
            args[0] = argv[0];
            args[1] = module;
            args[2] = MODULE;
            args[3] = API;
            args[4] = UTIL;
            memcpy(args + 5, argv + 1, ((size_t)argc - 1) * sizeof(*args));
            execv(compiler, args);
        }
    }
    execv(compiler, argv);
    perror(compiler);
    return 1;
}
#endif
