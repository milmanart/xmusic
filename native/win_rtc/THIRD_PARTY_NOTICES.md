# Third-party notices — Windows RTC worker

The Windows `xmusic-rtc-worker.exe` build links an owner-approved, externally installed
[libdatachannel](https://github.com/paullouisageneau/libdatachannel) package (via vcpkg `x64-windows-static-md`)
when built with `XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=ON`.

- **libdatachannel** — MPL-2.0 (source: https://github.com/paullouisageneau/libdatachannel). MPL-2.0 requires
  preserving notices and making corresponding source available for the MPL-covered files; static linking is permitted.
- Transitive dependencies installed by the vcpkg `libdatachannel` port as applicable to the selected build:
  OpenSSL (Apache-2.0), libjuice (MPL-2.0), libsrtp (BSD-3-Clause), usrsctp (BSD-3-Clause), plog (MPL-2.0),
  nlohmann/json (MIT). Exact versions are those installed by the pinned vcpkg baseline used in CI.

The portable/no-dependency build (`XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=OFF`) links none of these libraries and
reports `BACKEND_UNAVAILABLE` honestly.
