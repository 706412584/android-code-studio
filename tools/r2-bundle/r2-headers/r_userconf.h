/*
 * Stand-in for the radare2 6.2.6 header that ./configure generates from
 * libr/include/r_userconf.h.acr.
 *
 * The plugin is compiled against these headers, so every macro that changes a
 * struct layout or an inline function MUST have the same value the official
 * Android aarch64 build of radare2 6.2.6 was compiled with, otherwise the
 * plugin reads garbage from r2's objects.
 *
 * The official build is produced by sys/android-build.sh, i.e.
 *   ./configure --with-compiler=android --with-ostype=android \
 *               --prefix=/data/data/org.radare.radare2installer/radare2
 * with every other option left at its default. The values below follow
 * configure.acr for USEROSTYPE=android. Evidence taken from the shipped
 * libraries (their import tables) is marked [binary].
 *
 * Layout-relevant macros and why:
 *   DEBUGGER=1, HAVE_PTRACE=1    RIOBind has ptrace/ptrace_func members; r_io.h
 *                                includes <sys/ptrace.h>       [binary: libr_debug/libr_io import ptrace]
 *   USE_PTRACE_WRAP=1            RIO has the ptrace_wrap member (configure.acr
 *                                forces it to 1 for android)
 *   WANT_THREADS=1               RThread & friends are the pthread variants
 *                                                             [binary: libr_io/libr_util import pthread_create]
 *   HAVE_SIGACTION=1             RCorePriv stores struct sigaction instead of
 *                                function pointers              [binary: libr_core/libr_util import sigaction]
 *   HAVE_LIB_SSL=0               RSocket has no SSL_CTX/SSL/BIO members
 *                                                             [binary: no libssl in any NEEDED list]
 *   R2__WINDOWS__=0              auto-detected by r_types.h (not set here)
 */
#ifndef R2_CONFIGURE_H
#define R2_CONFIGURE_H

#ifdef __cplusplus
extern "C" {
#endif

#include "r_version.h"

#define R_CHECKS_LEVEL 2

#if R_CHECKS_LEVEL == 0
#define WANT_DEBUGSTUFF 0
#else
#define WANT_DEBUGSTUFF 1
#endif
#define R_CRITICAL_ENABLED 0
#define DEBUGGER 1
#define R2_NETWORK 1
#if defined(__wasi__)
#define WANT_ZIP 0
#else
#define WANT_ZIP 1
#endif
#define HAVE_DECL_ADDR_NO_RANDOMIZE 1
#ifdef __EMSCRIPTEN__
#define HAVE_ARC4RANDOM_UNIFORM 0
#else
#define HAVE_ARC4RANDOM_UNIFORM 1
#endif
#define HAVE_EXPLICIT_BZERO 1
#define HAVE_EXPLICIT_MEMSET 0
#define HAVE_MEMMEM 1
#define HAVE_POLL 1
#define HAVE_CLOCK_NANOSLEEP 1
#define HAVE_SIGACTION 1
#define WANT_THREADS 1
#define WANT_QJS 1
#define WANT_V35 0
#define WANT_CAPSTONE 1
#define WANT_ZYDIS 1
#define USE_SYS_ZYDIS 0
#define HAVE_LINUX_CAN_H 1
#define R2_USE_BUNDLE_PREFIX 0
#define R2_USE_SQSH 0
#ifndef R2_WASM_BROWSER
#define R2_WASM_BROWSER 0
#endif

#define R_BUILDSYSTEM "make"
#if !WANT_CAPSTONE
#define R2_CSVERSION 0
#elif 0 == 1
#define R2_CSVERSION 4
#elif 0 == 1
#define R2_CSVERSION 6
#else
#define R2_CSVERSION 5
#endif

#define WITH_STATIC_THEMES 0

#define HAVE_GPERF 0
#if (HAVE_GPERF) == 1
#define HAVE_GPERF 1
#else
#define HAVE_GPERF 0
#endif

/* Non-meson (ACR) build: paths are absolute, rooted at the official prefix. */
#define R2_PREFIX "/data/data/org.radare.radare2installer/radare2"
#define R2_ETCDIR "/data/data/org.radare.radare2installer/radare2/etc"
#define R2_LIBDIR "/data/data/org.radare.radare2installer/radare2/lib"
#define R2_BINDIR "/data/data/org.radare.radare2installer/radare2/bin"
#define R2_MANDIR "/data/data/org.radare.radare2installer/radare2/share/man"
#define R2_DOCDIR "/data/data/org.radare.radare2installer/radare2/share/doc"
#define R2_INCDIR "/data/data/org.radare.radare2installer/radare2/include/libr"
#define R2_DATDIR "/data/data/org.radare.radare2installer/radare2/share"
#define R2_WWWROOT R2_DATDIR "/radare2/" R2_VERSION "/www"
#define R2_PLUGINS "lib/radare2/" R2_VERSION
#define R2_EXTRAS "lib/radare2-extras/" R2_VERSION
#define R2_BINDINGS "lib/radare2-bindings/" R2_VERSION

#if R2_USE_BUNDLE_PREFIX
#define R2_DATDIR_R2        ""
#define R2_SDB              ""

#define R2_PLATFORM         "platform"
#define R2_ZIGNS            "zigns"
#define R2_THEMES           "cons"
#define R2_FLAGS            "flag"
#define R2_FORTUNES         "doc"
#define R2_HUD              "hud"

#define R2_SDB_FCNSIGN      "fcnsign"
#define R2_SDB_OPCODES      "opcodes"
#define R2_SDB_MAGIC        "magic"
#define R2_SDB_FORMAT       "format"

#define R2_GLOBAL_RC        "radare2rc"
#else
#define R2_DATDIR_R2        R_JOIN_2_PATHS ("share", "radare2")
#define R2_SDB              R_JOIN_3_PATHS ("share", "radare2", R2_VERSION)
#define R2_PLATFORM         R_JOIN_4_PATHS ("share", "radare2", R2_VERSION, "platform")
#define R2_ZIGNS            R_JOIN_4_PATHS ("share", "radare2", R2_VERSION, "zigns")
#define R2_THEMES           R_JOIN_4_PATHS ("share", "radare2", R2_VERSION, "cons")
#define R2_FLAGS            R_JOIN_4_PATHS ("share", "radare2", R2_VERSION, "flag")
#define R2_FORTUNES         R_JOIN_3_PATHS ("share", "doc", "radare2")
#define R2_HUD              R_JOIN_4_PATHS ("share", "radare2", R2_VERSION, "hud")

#define R2_SDB_FCNSIGN      R_JOIN_2_PATHS (R2_SDB, "fcnsign")
#define R2_SDB_OPCODES      R_JOIN_2_PATHS (R2_SDB, "opcodes")
#define R2_SDB_MAGIC        R_JOIN_2_PATHS (R2_SDB, "magic")
#define R2_SDB_FORMAT       R_JOIN_2_PATHS (R2_SDB, "format")

#define R2_GLOBAL_RC        R_JOIN_2_PATHS (R2_DATDIR_R2, "radare2rc")
#endif

#define HAVE_LIB_MAGIC 1
#define USE_LIB_MAGIC 0
#define HAVE_LIB_XXHASH 0
#define USE_LIB_XXHASH 0

#ifndef HAVE_LIB_SSL
#define HAVE_LIB_SSL 0
#endif

#ifndef WANT_SSL_CRYPTO
#define WANT_SSL_CRYPTO 0
#endif

#define HAVE_LIBUV 0

#if __MINGW32__
#define HAVE_PTRACE 0
#else
#define HAVE_PTRACE 1
#endif

#define USE_PTRACE_WRAP 1
#define HAVE_FORK 1
#define WANT_DYLINK 1
#define WITH_GPL 1

#if __APPLE__ && __POWERPC__
#define HAVE_JEMALLOC 0
#else
#define HAVE_JEMALLOC 0
#endif

#ifdef __cplusplus
}
#endif

#endif
