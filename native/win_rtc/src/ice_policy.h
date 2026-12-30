// LAN-only ICE policy, matching the shared Kotlin IceFilter (offload/src/commonMain/.../IceFilter.kt):
// only `typ host` candidates on RFC1918 IPv4, link-local, IPv6 ULA fc00::/7 or `*.local` mDNS are kept.
// Loopback, unspecified, multicast, CGNAT (100.64.0.0/10) and public unicast are rejected; srflx/relay/prflx are
// always dropped. When a local address list is supplied, IPv4 host candidates must share a /24 and non-link-local
// IPv6 candidates must share a /64 with a local LAN address.
#pragma once

#include <string>
#include <vector>

namespace xrtc {

bool is_host_candidate(const std::string& candidate, const std::vector<std::string>* local_addrs = nullptr);

// Filters `a=candidate:` lines, normalizes line endings to CRLF and appends a trailing CRLF.
std::string lan_only_sdp(const std::string& sdp, const std::vector<std::string>* local_addrs = nullptr);

}  // namespace xrtc
