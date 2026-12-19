#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

/* Linux amd64. Linked only into the disposable layout training executable. */
extern char __executable_start, etext;
static volatile sig_atomic_t layout_fd;

static void layout_sample(int signal_number, siginfo_t *info, void *context) {
    int saved = errno;
    uintptr_t pc = ((ucontext_t *)context)->uc_mcontext.gregs[REG_RIP];
    if (pc >= (uintptr_t)&__executable_start && pc < (uintptr_t)&etext) {
        uint64_t offset = pc - (uintptr_t)&__executable_start;
        if (write(layout_fd, &offset, sizeof(offset)) != sizeof(offset)) {
            _exit(125);
        }
    }
    errno = saved;
}

__attribute__((constructor)) static void layout_start(void) {
    int fd = open("layout.samples", O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (fd == -1) {
        _exit(126);
    }
    layout_fd = fd;
    struct sigaction action = {.sa_sigaction = layout_sample, .sa_flags = SA_SIGINFO | SA_RESTART};
    sigemptyset(&action.sa_mask);
    struct sigevent event = {.sigev_notify = SIGEV_SIGNAL, .sigev_signo = SIGPROF};
    struct itimerspec tick = {{0, LAYOUT_PERIOD_NS}, {0, LAYOUT_PERIOD_NS}};
    timer_t timer;
    if (sigaction(SIGPROF, &action, NULL) || timer_create(CLOCK_MONOTONIC, &event, &timer) ||
                    timer_settime(timer, 0, &tick, NULL)) {
        _exit(127);
    }
}
