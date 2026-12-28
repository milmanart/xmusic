# stb_vorbis provenance

- Upstream: https://github.com/nothings/stb
- Pinned commit: `21866938dc8288aec83f31bb02e655a0d3847cd7`
- Original filename: `stb_vorbis.c` (renamed locally to `stb_vorbis.h`; single include from `vorbis_backend.cpp`, no content changes)
- File SHA-256 (`stb_vorbis.h`): `97a8febc738e6a29fafc8d8bc557c7f17ad3db7ba6544485f59395cc6008b764`
- Size: 199,371 bytes; version header: v1.25
- License: dual MIT / Unlicense (see `LICENSE`, SHA-256 `eb36e45c704dd0b59730115523e089b051852625b4db0a6fe76c991900af20e7`)
- Local changes: none. Compiled once in the Windows local decoder backend with `STB_VORBIS_NO_STDIO`; no FetchContent, package resolution, or network access during build.

Reviewed exception: this is the Wave 3 vendored single-header backend for Ogg Vorbis on Windows only.
