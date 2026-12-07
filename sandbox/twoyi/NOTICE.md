# ACS Twoyi prototype — ARCHIVED

**Status: archived as an evaluation artifact; not integrated into ACS.**
See `docs/experiments/twoyi-2026-12.md` and `ARCHIVED.md`.

# Notices and scope

This directory contains a **private, local-only prototype** of an Android
user-space companion based on cyanmint/twoyi (MPL-2.0).

- Java/Rust source files retain their upstream MPL-2.0 headers. Modified
  files are marked in their header comments.
- The prototype does **not** include the Twoyi ROM, `libloader.so`,
  `libOpenglRender.so` or `libadb.so`. They are extracted from the pinned
  release APK on the developer machine by `tools/prepare_assets.py` and are
  excluded from git by `.gitignore`.
- The upstream release notes state that the ROM cannot yet be built from
  source and provide no ROM license. The release APK is signed with the
  public AOSP test key, so its signature does not establish publisher
  identity; integrity rests on the pinned SHA-256 in `tools/twoyi/assets.json`.
- Local evaluation only. Do not redistribute the ROM or the prebuilt native
  blobs, and do not treat this prototype as a hardware-isolated VM or as a
  host-root mechanism.
- **The companion must use applicationId `io.twoyi`.** Real-device testing on
  the Black Shark proved that the closed loader rejects any renamed app data
  path (`/data/data/io.tw...`): guest init exits immediately or enters a
  reboot loop. A host-root-created `/data/data/io.twoyi` alias makes a renamed
  package work, but that is not acceptable for a non-root product. Therefore
  the installer must detect an existing `io.twoyi` package and refuse to
  overwrite it; the user must uninstall/export upstream Twoyi first. The
  companion still runs under its own UID, separate from ACS.
- Guest `su -c id` reports uid 0, but `/proc/self/status` shows the real host
  Uid/Gid of the app (measured 10369). This is a userspace/virtual root, not
  kernel root; mount/setuid/iptables-style operations that require real
  capabilities are not available.
- The guest adbd binds `*:22122` with `ro.adb.secure=1` and a per-install RSA
  key. Authentication passed in testing, but the wildcard listener is a
  residual LAN exposure; a private UDS bridge or equivalent is still required
  before exposing arbitrary script execution in a product.
