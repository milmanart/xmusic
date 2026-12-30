#pragma once

#include "frame_source.h"

namespace xmv {

/**
 * Windows Media Foundation + bounded WinHTTP download backend.
 * Portable builds never include this header (all Windows API use is behind _WIN32 in the .cpp).
 */
class WindowsFrameSourceFactory : public FrameSourceFactory {
public:
    std::unique_ptr<FrameSource> create() override;
    uint32_t capabilities() override;
    uint16_t backendId() const override { return 1; }
};

}  // namespace xmv
