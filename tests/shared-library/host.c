// A host process for Scala Native shared libraries, the way a plugin host (a DAW) uses them: it loads one or two
// libraries with dlopen/LoadLibrary, calls their @exported functions from the loading thread and from 4 threads of
// its own that the libraries never saw before, unloads them, and loads one again.
//
//   host <library> [<library>]    runs the test, prints "shared library ok"
//   host --threads-first <library> [<library>]
//                                 the same, but the first calls come from the 4 threads at once: with the
//                                 runtime not started yet (Windows, or SCALANATIVE_NO_DYLIB_CTOR=1), they race
//                                 to start it
//   host --crash <library>        loads the library, calls it, then dereferences NULL in its own code
//
// Both libraries export sl_work, sl_collect, sl_check and sl_name (tests/shared-library/one and two): the host
// tells which one answered from what sl_work returns.
#ifdef _WIN32
#include <windows.h>
#else
#ifndef _GNU_SOURCE
#define _GNU_SOURCE // dladdr
#endif
#include <dlfcn.h>
#include <pthread.h>
#include <signal.h>
#include <unistd.h>
#endif
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define THREADS 4
#define CALLS 20000
#define N 100

typedef long long (*work_fn)(int, int);
typedef int (*int_fn)(void);
typedef const char *(*name_fn)(void);

typedef struct {
    const char *path;
    void *handle;
    work_fn work;
    int_fn collect;
    int_fn check;
    name_fn name;
} Library;

static Library libs[2];
static int nlibs;

static void fail(const char *what) {
    fprintf(stderr, "FAILED: %s\n", what);
    exit(1);
}

#ifdef _WIN32
static void *openLibrary(const char *path) { return (void *)LoadLibraryA(path); }
static void *symbol(void *h, const char *name) { return (void *)GetProcAddress((HMODULE)h, name); }
static int definedIn(void *h, void *known, const char *name) {
    (void)known;
    return symbol(h, name) != NULL;
}
static void closeLibrary(void *h) { FreeLibrary((HMODULE)h); }
static const char *loadError(void) {
    static char buf[64];
    snprintf(buf, sizeof buf, "error %lu", GetLastError());
    return buf;
}
// Still mapped once the host has let go of it: the library pinned itself
static int stillLoaded(const char *path) {
    const char *base = strrchr(path, '\\');
    const char *slash = strrchr(path, '/');
    if (slash > base) base = slash;
    return GetModuleHandleA(base ? base + 1 : path) != NULL;
}
#else
static void *openLibrary(const char *path) { return dlopen(path, RTLD_NOW | RTLD_LOCAL); }
static void *symbol(void *h, const char *name) { return dlsym(h, name); }
// dlsym also finds what the library's dependencies (libc, libSystem) define
static int definedIn(void *h, void *known, const char *name) {
    void *p = dlsym(h, name);
    Dl_info a, b;
    return p != NULL && dladdr(p, &a) && dladdr(known, &b) && a.dli_fbase == b.dli_fbase;
}
static void closeLibrary(void *h) { dlclose(h); }
static const char *loadError(void) { return dlerror(); }
static int stillLoaded(const char *path) {
    void *h = dlopen(path, RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
    if (h != NULL) dlclose(h);
    return h != NULL;
}
#endif

static void load(Library *lib) {
    lib->handle = openLibrary(lib->path);
    if (lib->handle == NULL) {
        fprintf(stderr, "cannot load %s: %s\n", lib->path, loadError());
        exit(1);
    }
    lib->work = (work_fn)symbol(lib->handle, "sl_work");
    lib->collect = (int_fn)symbol(lib->handle, "sl_collect");
    lib->check = (int_fn)symbol(lib->handle, "sl_check");
    lib->name = (name_fn)symbol(lib->handle, "sl_name");
    if (!lib->work || !lib->collect || !lib->check || !lib->name) fail("an sl_* export is missing");
    // the runtime stays inside: no Scala Native or unwinder internals, no main
    const char *internal[] = {"scalanative_GC_init", "scalanative_externalThread_adopt", "_Unwind_RaiseException",
                              "unw_getcontext", "main", NULL};
    for (int i = 0; internal[i]; i++)
        if (definedIn(lib->handle, (void *)lib->work, internal[i])) {
            fprintf(stderr, "FAILED: %s exports %s\n", lib->path, internal[i]);
            exit(1);
        }
}

// What `lib` returns for sl_work(i, N)
static long long expected(const Library *lib, int i) {
    long long k = (long long)N * (N - 1) / 2;
    return strcmp(lib->name(), "one") == 0 ? k + (long long)N * i : 2 * k + (long long)N * i;
}

static void callAll(const char *who, int i) {
    for (int l = 0; l < nlibs; l++) {
        long long got = libs[l].work(i, N);
        if (got != expected(&libs[l], i)) {
            fprintf(stderr, "FAILED: %s: %s sl_work(%d, %d) = %lld, expected %lld\n", who, libs[l].name(), i, N, got,
                    expected(&libs[l], i));
            exit(1);
        }
    }
}

static void *run(void *arg) {
    long id = (long)arg;
    char who[32];
    snprintf(who, sizeof who, "thread %ld", id);
    for (int i = 0; i < CALLS; i++) {
        callAll(who, i);
        // a collection asked for while the other threads allocate, by each thread in turn
        if (i % 5000 == (int)id * 1000) libs[i / 5000 % nlibs].collect();
    }
    return NULL;
}

#ifdef _WIN32
static DWORD WINAPI runWin(LPVOID arg) {
    run(arg);
    return 0;
}
#endif

static void runThreads(void) {
#ifdef _WIN32
    HANDLE t[THREADS];
    for (long i = 0; i < THREADS; i++) t[i] = CreateThread(NULL, 0, runWin, (LPVOID)i, 0, NULL);
    WaitForMultipleObjects(THREADS, t, TRUE, INFINITE);
    for (int i = 0; i < THREADS; i++) CloseHandle(t[i]);
#else
    pthread_t t[THREADS];
    for (long i = 0; i < THREADS; i++) pthread_create(&t[i], NULL, run, (void *)i);
    for (int i = 0; i < THREADS; i++) pthread_join(t[i], NULL);
#endif
}

#ifndef _WIN32
// A crash reporter the host installs after loading the libraries: any fault the libraries raise themselves
// (a GC safepoint trap, a stack guard) would land here first.
static void hostHandler(int sig) {
    const char msg[] = "FAILED: the host's own signal handler ran\n";
    (void)!write(2, msg, sizeof msg - 1);
    _exit(3);
}
#endif

int main(int argc, char **argv) {
    int crash = argc > 1 && strcmp(argv[1], "--crash") == 0;
    int threadsFirst = argc > 1 && strcmp(argv[1], "--threads-first") == 0;
    for (int i = 1 + crash + threadsFirst; i < argc && nlibs < 2; i++) libs[nlibs++].path = argv[i];
    if (nlibs == 0) {
        fprintf(stderr, "usage: host [--crash|--threads-first] <library> [<library>]\n");
        return 2;
    }
    for (int l = 0; l < nlibs; l++) load(&libs[l]);
    if (threadsFirst) runThreads();
    if (nlibs == 2 && strcmp(libs[0].name(), libs[1].name()) == 0) fail("both libraries answer with the same code");

    if (crash) {
        callAll("main", 1);
        // the host's own bug: the libraries must not report it, the process dies of it as without them
        fprintf(stderr, "host: dereferencing NULL\n");
        fflush(stderr);
        volatile int *p = NULL;
        return *p;
    }

#ifndef _WIN32
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = hostHandler;
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    sigaction(SIGTRAP, &sa, NULL);
#endif

    for (int i = 0; i < 100; i++) callAll("main", i);
    runThreads();
    for (int i = 0; i < 100; i++) callAll("main", i);
    for (int l = 0; l < nlibs; l++) {
        int kept = libs[l].check();
        if (kept <= 0) fail("objects kept by a library did not survive its collections");
        printf("%s: %d threads x %d calls, %d objects kept across collections\n", libs[l].name(), THREADS, CALLS, kept);
    }

    // Unload: the libraries pinned themselves, so they stay mapped and work when loaded again
    for (int l = 0; l < nlibs; l++) closeLibrary(libs[l].handle);
    for (int l = 0; l < nlibs; l++)
        if (!stillLoaded(libs[l].path)) fail("a library was unloaded although it pinned itself");
    load(&libs[0]);
    callAll("main", 7);
    runThreads();
    closeLibrary(libs[0].handle);

    printf("shared library ok\n");
    return 0;
}
