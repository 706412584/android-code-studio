/*
 * Stand-in for the radare2 6.2.6 header that "make install" generates from
 * libr/include/r_version.h.in. The source tree only ships the .in template,
 * so the values mirror what r2's top-level Makefile writes for a release
 * tarball (R2_VERSION_NUMBER = major*10000 + minor*100 + patch). The
 * Makefile-generated header deliberately does NOT define R_MESON_VERSION:
 * r_userconf.h uses it to pick between meson-style and configure-style path
 * macros, and the official Android build is a configure (ACR) build.
 */
#ifndef R_VERSION_H
#define R_VERSION_H 1
#define R2_VERSION_MAJOR 6
#define R2_VERSION_MINOR 2
#define R2_VERSION_PATCH 6
#define R2_VERSION_NUMBER 60206
#define R2_VERSION_COMMIT 0
#define R2_VERSION "6.2.6"
#define R2_GITTAP "6.2.6"
#define R2_GITTIP "6.2.6"
#define R2_BIRTH "2026-11-05"
#endif
