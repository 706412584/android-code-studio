# ARCHIVED — not integrated into ACS

This Twoyi prototype is archived as an evaluation artifact. It is **not** built
into ACS, not registered as a shell backend, and not supported for product use.

See `docs/experiments/twoyi-2026-12.md` for the full findings:

- guest Android 8.1 boots, but `su` is a userspace/virtual root; the kernel UID
  remains the companion app UID;
- the closed loader requires the exact `/data/data/io.twoyi` path, so the
  companion must use applicationId `io.twoyi` and must not overwrite upstream;
- Android 8.1 EOL, no GMS, 64-bit only, weak app isolation, wildcard adbd;
- ROM/loader are closed and not redistributable; no App-testing integration.

Do not build or install this as a product feature. The source is kept for
reference and for the reusable audit/tar-link-remap tooling.
