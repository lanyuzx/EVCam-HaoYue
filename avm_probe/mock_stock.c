// mock_stock.c — tiny bench-only stand-in for evsrenderengine / evsapp.
// Copy the built binary to /data/local/tmp/evsrenderengine and /data/local/tmp/evsapp;
// process name (comm) is the executable name, so pidof/killall semantics match.
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static volatile sig_atomic_t gRunning = 1;

static void on_signal(int sig) {
    (void)sig;
    gRunning = 0;
}

int main(int argc, char** argv) {
    (void)argc;
    (void)argv;
    signal(SIGTERM, on_signal);
    signal(SIGINT, on_signal);
    signal(SIGPIPE, SIG_IGN);
    while (gRunning) {
        sleep(1);
    }
    return 0;
}
