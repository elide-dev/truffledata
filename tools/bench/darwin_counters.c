// Build on Apple silicon with cc -O2 -Wall -Wextra darwin_counters.c -o darwin_counters.
// TD_PERF_DIR must contain FixedWork's ctl and ack FIFOs. Run as
// darwin_counters -- <image> <args...>. The image retains its stdout.
//
// proc_pid_rusage covers the target's threads, including system instructions.
// Like the Linux perf gate, the interval includes the inner halves of the two
// handshakes. wait4 reports the child's lifetime peak RSS in bytes on Darwin.

#include <errno.h>
#include <fcntl.h>
#include <inttypes.h>
#include <libproc.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static int fifo(int dir, const char *name) {
  // Keep both ends open across FixedWork's close and reopen between gates.
  int fd = openat(dir, name, O_RDWR | O_CLOEXEC | O_NOFOLLOW);
  struct stat st;
  if (fd < 0 || fstat(fd, &st) != 0 || !S_ISFIFO(st.st_mode)) {
    fprintf(stderr, "Expected a FIFO for %s in TD_PERF_DIR\n", name);
    exit(1);
  }
  return fd;
}

static int gates(pid_t pid, int ctl, int ack, struct rusage_info_v6 info[2]) {
  int queue = kqueue();
  struct kevent events[2];
  EV_SET(&events[0], ctl, EVFILT_READ, EV_ADD, 0, 0, NULL);
  EV_SET(&events[1], pid, EVFILT_PROC, EV_ADD, NOTE_EXIT, 0, NULL);
  if (queue < 0 || kevent(queue, events, 2, NULL, 0, NULL) < 0) {
    perror("register control FIFO and child");
    return 1;
  }

  const char *commands[] = {"enable\n", "disable\n"};
  int step = 0;
  for (;;) {
    struct kevent event;
    struct timespec timeout = {.tv_sec = 120};
    int ready = kevent(queue, NULL, 0, &event, 1, &timeout);
    if (ready < 0 && errno == EINTR) continue;
    if (ready < 0) {
      perror("kevent");
      return 1;
    }
    if (!ready) {
      fprintf(stderr, "Timeout waiting for FixedWork step %d\n", step);
      return 1;
    }
    if (event.filter == EVFILT_PROC) {
      if (step == 2) return 0;
      fprintf(stderr, "Child exited after %d FixedWork gates\n", step);
      return 1;
    }
    char message[16];
    ssize_t n = read(ctl, message, sizeof(message));
    if (step == 2 || n != (ssize_t)strlen(commands[step]) ||
        memcmp(message, commands[step], n)) {
      fprintf(stderr, "Unexpected FixedWork message at step %d\n", step);
      return 1;
    }
    if (proc_pid_rusage(pid, RUSAGE_INFO_V6, (rusage_info_t *)&info[step])) {
      perror("proc_pid_rusage");
      return 1;
    }
    if (write(ack, "ack\n", 4) != 4) {
      perror("write ack");
      return 1;
    }
    ++step;
  }

}

static int report(const struct rusage_info_v6 info[2], long peak_bytes) {
  if (info[1].ri_instructions <= info[0].ri_instructions ||
      info[1].ri_cycles <= info[0].ri_cycles || peak_bytes <= 0 ||
      !info[0].ri_resident_size || !info[1].ri_resident_size ||
      !info[0].ri_phys_footprint || !info[1].ri_phys_footprint ||
      info[1].ri_pinstructions < info[0].ri_pinstructions ||
      info[1].ri_pcycles < info[0].ri_pcycles) {
    fprintf(stderr, "Missing or non-monotonic Darwin counters\n");
    return 1;
  }
  fprintf(stderr,
          "td-counters={\"instructions\":%" PRIu64 ",\"cycles\":%" PRIu64
          ",\"pinstructions\":%" PRIu64 ",\"pcycles\":%" PRIu64
          ",\"rss_before_kib\":%" PRIu64 ",\"rss_after_kib\":%" PRIu64
          ",\"footprint_before_kib\":%" PRIu64 ",\"footprint_after_kib\":%" PRIu64
          ",\"peak_rss_kib\":%ld}\n",
          info[1].ri_instructions - info[0].ri_instructions,
          info[1].ri_cycles - info[0].ri_cycles,
          info[1].ri_pinstructions - info[0].ri_pinstructions,
          info[1].ri_pcycles - info[0].ri_pcycles,
          info[0].ri_resident_size / 1024, info[1].ri_resident_size / 1024,
          info[0].ri_phys_footprint / 1024, info[1].ri_phys_footprint / 1024,
          peak_bytes / 1024);
  return 0;
}

int main(int argc, char **argv) {
  const char *path = getenv("TD_PERF_DIR");
  if (!path || argc < 3 || strcmp(argv[1], "--")) {
    fprintf(stderr, "Usage: TD_PERF_DIR=... %s -- <image> <args...>\n", argv[0]);
    return 2;
  }
  int dir = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
  int ctl = fifo(dir, "ctl");
  int ack = fifo(dir, "ack");
  pid_t pid = fork();
  if (pid < 0) {
    perror("fork");
    return 1;
  }
  if (pid == 0) {
    execvp(argv[2], &argv[2]);
    perror(argv[2]);
    _exit(127);
  }
  struct rusage_info_v6 info[2];
  if (gates(pid, ctl, ack, info)) {
    kill(pid, SIGKILL);
    waitpid(pid, NULL, 0);
    return 1;
  }
  int status;
  struct rusage usage;
  if (wait4(pid, &status, 0, &usage) != pid) {
    perror("wait4");
    return 1;
  }
  if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) {
    fprintf(stderr, "Failed FixedWork child (wait status %d)\n", status);
    return 1;
  }
  return report(info, usage.ru_maxrss);
}
