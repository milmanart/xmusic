#include "worker_main.h"

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <thread>
#include <utility>
#include <vector>

#include "protocol.h"

namespace xrtc {
namespace {

constexpr size_t kMaxOutboundQueuedBytes = 256 * 1024;

class OutboundWriter {
public:
    explicit OutboundWriter(std::ostream& out) : out_(out) {
        thread_ = std::thread([this]() { run(); });
    }

    ~OutboundWriter() { finish(); }

    bool push(const std::vector<uint8_t>& body) {
        std::lock_guard<std::mutex> lock(mu_);
        if (finished_ || failed_) return false;
        if (body.empty() || body.size() > kMaxFrameBody) return false;
        if (queued_bytes_ + body.size() + 4 > kMaxOutboundQueuedBytes) return false;
        queue_.push_back(body);
        queued_bytes_ += body.size() + 4;
        cv_.notify_one();
        return true;
    }

    bool failed() const {
        std::lock_guard<std::mutex> lock(mu_);
        return failed_;
    }

    void finish() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (finished_) return;
            finished_ = true;
        }
        cv_.notify_all();
        if (thread_.joinable()) thread_.join();
    }

private:
    void run() {
        for (;;) {
            std::vector<uint8_t> body;
            {
                std::unique_lock<std::mutex> lock(mu_);
                cv_.wait(lock, [this]() { return !queue_.empty() || finished_; });
                if (queue_.empty()) {
                    if (finished_) return;
                    continue;
                }
                body = std::move(queue_.front());
                queue_.pop_front();
                queued_bytes_ -= body.size() + 4;
            }
            const uint32_t len = static_cast<uint32_t>(body.size());
            const char header[4] = {
                static_cast<char>((len >> 24) & 0xFF),
                static_cast<char>((len >> 16) & 0xFF),
                static_cast<char>((len >> 8) & 0xFF),
                static_cast<char>(len & 0xFF),
            };
            out_.write(header, 4);
            out_.write(reinterpret_cast<const char*>(body.data()), static_cast<std::streamsize>(body.size()));
            out_.flush();
            if (!out_) {
                std::lock_guard<std::mutex> lock(mu_);
                failed_ = true;
                queue_.clear();
                queued_bytes_ = 0;
                return;
            }
        }
    }

    std::ostream& out_;
    mutable std::mutex mu_;
    std::condition_variable cv_;
    std::deque<std::vector<uint8_t>> queue_;
    size_t queued_bytes_ = 0;
    bool finished_ = false;
    bool failed_ = false;
    std::thread thread_;
};

bool read_exact(std::istream& in, uint8_t* dst, size_t n) {
    in.read(reinterpret_cast<char*>(dst), static_cast<std::streamsize>(n));
    return in.gcount() == static_cast<std::streamsize>(n);
}

}  // namespace

int run_worker_stream(std::istream& in, std::ostream& out, std::unique_ptr<RtcBackend> backend, LogFn log) {
    OutboundWriter writer(out);
    WorkerCore core(std::move(backend), [&writer](const std::vector<uint8_t>& body) { return writer.push(body); },
                    std::move(log));

    std::atomic<bool> done{false};
    std::mutex poll_mu;
    std::condition_variable poll_cv;
    std::thread poller([&]() {
        for (;;) {
            {
                std::unique_lock<std::mutex> lock(poll_mu);
                if (poll_cv.wait_for(lock, std::chrono::milliseconds(20), [&]() { return done.load(); })) return;
            }
            core.poll();
        }
    });

    while (!core.should_stop()) {
        uint8_t header[4];
        in.read(reinterpret_cast<char*>(header), 4);
        const std::streamsize got = in.gcount();
        if (got != 4) {
            core.on_transport_closed();
            break;
        }
        const uint32_t len = (static_cast<uint32_t>(header[0]) << 24) | (static_cast<uint32_t>(header[1]) << 16) |
                             (static_cast<uint32_t>(header[2]) << 8) | static_cast<uint32_t>(header[3]);
        if (len == 0 || len > kMaxFrameBody) {
            core.handle_bad_frame();
            break;
        }
        std::vector<uint8_t> body(len);
        if (!read_exact(in, body.data(), len)) {
            core.on_transport_closed();
            break;
        }
        if (!core.handle_frame(body)) break;
        core.poll();
    }

    {
        std::lock_guard<std::mutex> lock(poll_mu);
        done.store(true);
    }
    poll_cv.notify_all();
    if (poller.joinable()) poller.join();
    core.shutdown();
    writer.finish();
    return 0;
}

}  // namespace xrtc
