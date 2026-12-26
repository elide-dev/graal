#include <stdint.h>
#ifdef _WIN32
#define TLS __declspec(thread)
#define EXPORT __declspec(dllexport)
#else
#define TLS _Thread_local
#define EXPORT __attribute__((visibility("default")))
#endif

static TLS int32_t owner;
static TLS int32_t depth;

typedef int32_t (*callback_t)(int32_t, int32_t);

EXPORT int32_t invoke_guest(callback_t callback, int32_t cookie, int32_t value, int32_t level) {
    if (owner == 0 && level == 1) {
        owner = cookie;
    }
    if (owner != cookie || depth + 1 != level) {
        return -1;
    }
    ++depth;
    int32_t result = callback(value, level);
    if (owner != cookie || depth != level) {
        return -2;
    }
    --depth;
    return result;
}
