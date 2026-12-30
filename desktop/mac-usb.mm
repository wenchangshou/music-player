// Persistent CoreAudio Exclusive playback engine.
// Only the realtime audio callback consumes the lock-free ring buffer.
// Decoding/network I/O runs on a dedicated background thread so stdin commands
// (pause/resume/stop/volume/seek/queue_next/switch) execute in <5 ms even during
// a 30 s network stall.
#import <Foundation/Foundation.h>
#import <CoreAudio/CoreAudio.h>
#import <AudioToolbox/AudioToolbox.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <fcntl.h>
#include <memory>
#include <mutex>
#include <poll.h>
#include <signal.h>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>
#include "mac-source.hpp"

using namespace std;
using Format = AudioStreamBasicDescription;
using ID = AudioObjectID;
constexpr auto output = kAudioDevicePropertyScopeOutput;
constexpr auto globalScope = kAudioObjectPropertyScopeGlobal;
constexpr auto hog = kAudioDevicePropertyHogMode;
constexpr auto physical = kAudioStreamPropertyPhysicalFormat;
constexpr auto virt = kAudioStreamPropertyVirtualFormat;
constexpr auto nominal = kAudioDevicePropertyNominalSampleRate;

static std::mutex gStdoutMtx;
void sendState(NSDictionary *info) {
    NSData *data = [NSJSONSerialization dataWithJSONObject:info options:0 error:nil];
    if (!data) return;
    std::lock_guard<std::mutex> lock(gStdoutMtx);
    fwrite(data.bytes, 1, data.length, stdout);
    fputc('\n', stdout);
    fflush(stdout);
}
void check(OSStatus err) { if (err) throw "设备或音频格式不可用"; }
template<class T> T get(ID id, UInt32 key) {
    AudioObjectPropertyAddress a{key, globalScope, 0};
    T value{}; UInt32 n = sizeof(value);
    check(AudioObjectGetPropertyData(id, &a, 0, nullptr, &n, &value));
    return value;
}
template<class T> vector<T> listProp(ID id, UInt32 key, UInt32 scope = globalScope) {
    AudioObjectPropertyAddress a{key, scope, 0};
    UInt32 n = 0;
    check(AudioObjectGetPropertyDataSize(id, &a, 0, nullptr, &n));
    vector<T> v(n / sizeof(T));
    if (n) check(AudioObjectGetPropertyData(id, &a, 0, nullptr, &n, v.data()));
    v.resize(n / sizeof(T));
    return v;
}
template<class T> void setProp(ID id, UInt32 key, T value) {
    AudioObjectPropertyAddress a{key, globalScope, 0};
    check(AudioObjectSetPropertyData(id, &a, 0, nullptr, sizeof(value), &value));
}

static const char *transportLabel(UInt32 t, int &priority) {
    switch (t) {
        case kAudioDeviceTransportTypeUSB:         priority = 0; return "usb";
        case kAudioDeviceTransportTypeThunderbolt: priority = 1; return "thunderbolt";
        case kAudioDeviceTransportTypeFireWire:    priority = 2; return "firewire";
        case kAudioDeviceTransportTypePCI:         priority = 3; return "pci";
        case kAudioDeviceTransportTypeBuiltIn:     priority = 4; return "builtin";
        case kAudioDeviceTransportTypeHDMI:        priority = 5; return "hdmi";
        case kAudioDeviceTransportTypeDisplayPort: priority = 6; return "displayport";
        default:                                   priority = 99; return nullptr;
    }
}

static ID selectOutputStream(ID dev) {
    auto streams = listProp<ID>(dev, kAudioDevicePropertyStreams, output);
    if (streams.empty()) return 0;
    for (ID s : streams) {
        try {
            auto fmts = listProp<AudioStreamRangedDescription>(s, kAudioStreamPropertyAvailablePhysicalFormats);
            for (const auto &e : fmts) {
                if (e.mFormat.mFormatID == kAudioFormatLinearPCM && e.mFormat.mChannelsPerFrame == 2)
                    return s;
            }
        } catch (const char *) {}
    }
    return streams[0];
}

NSArray *devices() {
    struct Entry {
        int priority;
        string name;
        NSDictionary *dict;
    };
    vector<Entry> found;
    for (ID id : listProp<ID>(kAudioObjectSystemObject, kAudioHardwarePropertyDevices)) {
        try {
            int prio = 99;
            const char *tname = transportLabel(get<UInt32>(id, kAudioDevicePropertyTransportType), prio);
            if (!tname) continue;
            ID st = selectOutputStream(id);
            if (!st) continue;
            NSString *uid = CFBridgingRelease(get<CFStringRef>(id, kAudioDevicePropertyDeviceUID));
            NSString *name = CFBridgingRelease(get<CFStringRef>(id, kAudioObjectPropertyName));
            if (!uid || !name) continue;
            double maxRate = 0;
            bool dopCapable = false;
            bool integerCapable = false;
            try {
                for (const auto &e : listProp<AudioStreamRangedDescription>(st, kAudioStreamPropertyAvailablePhysicalFormats)) {
                    const auto &f = e.mFormat;
                    if (f.mFormatID != kAudioFormatLinearPCM || f.mChannelsPerFrame != 2) continue;
                    maxRate = max(maxRate, e.mSampleRateRange.mMaximum);
                    bool isInt = (f.mFormatFlags & kAudioFormatFlagIsSignedInteger) &&
                                 (f.mFormatFlags & kAudioFormatFlagIsNonMixable);
                    if (isInt) integerCapable = true;
                    if (isInt && f.mBitsPerChannel >= 24 && e.mSampleRateRange.mMaximum >= 176400.0)
                        dopCapable = true;
                }
            } catch (const char *) {}
            NSDictionary *d = @{
                @"id": uid,
                @"name": name,
                @"device": @(id),
                @"transport": @(tname),
                @"maxRate": @(maxRate),
                @"dopCapable": @(dopCapable),
                @"integerCapable": @(integerCapable),
            };
            found.push_back({prio, string(name.UTF8String ?: ""), d});
        } catch (const char *) {}
    }
    sort(found.begin(), found.end(), [](const Entry &a, const Entry &b) {
        if (a.priority != b.priority) return a.priority < b.priority;
        return a.name < b.name;
    });
    NSMutableArray *items = [NSMutableArray arrayWithCapacity:found.size()];
    for (const auto &e : found) [items addObject:e.dict];
    return items;
}

#include "mac-bridge.hpp"
#include "mac-volume.hpp"

struct OpenedTrack {
    Source source;
    DSD dsd;
    AudioFileID audio = nullptr;
    ExtAudioFileRef file = nullptr;
    string codec = "PCM";
    double rate = 0;
    SInt64 length = 0;
    UInt32 bits = 24;
    bool integerClient = false;

    void close() {
        if (file) { ExtAudioFileDispose(file); file = nullptr; }
        if (audio) { AudioFileClose(audio); audio = nullptr; }
        dsd.reset();
        codec = "PCM";
        rate = 0;
        length = 0;
        bits = 24;
        integerClient = false;
    }
    ~OpenedTrack() { close(); }
};

struct QueuedSpec {
    uint64_t trackId = 0;
    SInt64 size = 0;
    bool unbounded = false;
    bool valid = false;
};

struct SwitchSpec {
    uint64_t trackId = 0;
    SInt64 size = 0;
    double position = 0;
    bool paused = false;
    bool unbounded = false;
};

struct Session {
    HardwareVolume volume;
    void setVolume(double value, bool manual = false) {
        volume.rising = false;
        if (value > 0 && isfinite(value)) {
            volume.apply(dev, value, manual);
            mute = false;
        } else {
            mute = true;
        }
        sendState(@{
            @"muted": @(mute.load()),
            @"db": (isfinite(volume.level) ? (id)@(volume.level) : [NSNull null]),
            @"position": @(mute.load() ? 0 : volume.sliderPosition()),
            @"adjusting": @(volume.rising),
            @"volumeMode": @(volume.volumeMode()),
            @"fixedVolume": @(volume.isFixed),
        });
    }

    ID dev = 0, stream = 0;
    Format original{}, chosen{}, client{};
    bool integerMode = false;
    UInt32 hwBytesPerFrame = 8;
    UInt32 hwBitsPerChannel = 32;
    bool hwBigEndian = false;
    bool hwAlignedHigh = false;

    std::unique_ptr<OpenedTrack> track = std::make_unique<OpenedTrack>();
    // Buffered pending gapless next metadata (transferred once played >= gaplessBoundary)
    uint64_t pendingNextTrackId = 0;
    SInt64 pendingNextLength = 0;
    UInt32 pendingNextBits = 24;
    string pendingNextCodec;
    atomic<uint64_t> gaplessBoundary{0};

    // Pending format-change next track (waits for current track drain, then reconfigures)
    bool hasReconfigNext = false;
    QueuedSpec reconfigSpec{};

    // Ring buffers (only one used per active format mode)
    static constexpr size_t capacity = 131072;
    vector<float> samples = vector<float>(capacity * 2);
    vector<int32_t> intSamples = vector<int32_t>(capacity * 2);
    vector<uint16_t> payload = vector<uint16_t>(capacity * 2);

    bool odd = false;
    size_t lead = 0;
    float gain = 0;
    atomic<bool> draining{false}, quiet{false};

    AudioDeviceIOProcID io = nullptr;
    bool owns = false, changed = false, started = false;
    atomic<uint64_t> written{0}, played{0};
    atomic<bool> paused{false}, mute{false}, bad{false};
    atomic<bool> isDsdMode{false};
    atomic<bool> isIntMode{false};
    atomic<double> activeRate{44100.0};
    atomic<int64_t> activeLength{0};
    atomic<int64_t> activeBase{0};
    atomic<int64_t> activeTrackOrigin{0};
    atomic<bool> eof{false};

    // Background decoder synchronization
    int wakePipe[2] = {-1, -1};
    atomic<bool> abortRead{false};
    atomic<bool> stopDecoder{false};
    atomic<bool> parkRequest{false};
    atomic<bool> decoderParked{false};
    atomic<bool> decodeFailed{false};
    string decodeErrorMsg;
    mutex decodeMtx;
    condition_variable decodeCv;
    condition_variable parkCv;
    QueuedSpec queuedNext{};
    thread decoderThread;

    void wakeDecoder() {
        if (wakePipe[1] >= 0) {
            char b = 1;
            ssize_t ignored = ::write(wakePipe[1], &b, 1);
            (void)ignored;
        }
        decodeCv.notify_all();
    }

    void parkDecoder() {
        if (!decoderThread.joinable()) return;
        {
            unique_lock<mutex> lk(decodeMtx);
            parkRequest = true;
            abortRead = true;
        }
        wakeDecoder();
        unique_lock<mutex> lk(decodeMtx);
        parkCv.wait(lk, [&] { return decoderParked.load() || stopDecoder.load(); });
    }

    void resumeDecoder() {
        if (!decoderThread.joinable()) return;
        {
            unique_lock<mutex> lk(decodeMtx);
            abortRead = false;
            parkRequest = false;
            // Drain any leftover wake bytes
            if (wakePipe[0] >= 0) {
                char drainBuf[64];
                while (::read(wakePipe[0], drainBuf, sizeof(drainBuf)) > 0) {}
            }
        }
        decodeCv.notify_all();
    }

    void drain() {
        if (!started) return;
        draining = true;
        for (int i = 0; i < 35 && !quiet; i++) usleep(1000);
        usleep(12000);
    }

    static inline void writeIntSample(UInt8 *dst, int32_t v, UInt32 bytesPerSample,
                                      UInt32 bitsPerCh, bool bigEndian, bool alignedHigh) {
        if (bytesPerSample == 2) {
            uint16_t s16 = uint16_t(int16_t(v >> 16));
            if (bigEndian) { dst[0] = (s16 >> 8) & 0xff; dst[1] = s16 & 0xff; }
            else { dst[0] = s16 & 0xff; dst[1] = (s16 >> 8) & 0xff; }
        } else if (bytesPerSample == 3) {
            uint32_t u = uint32_t(v);
            if (bigEndian) {
                dst[0] = (u >> 24) & 0xff; dst[1] = (u >> 16) & 0xff; dst[2] = (u >> 8) & 0xff;
            } else {
                dst[0] = (u >> 8) & 0xff; dst[1] = (u >> 16) & 0xff; dst[2] = (u >> 24) & 0xff;
            }
        } else if (bytesPerSample == 4) {
            uint32_t u = (bitsPerCh == 24 && !alignedHigh) ? uint32_t(v >> 8) : uint32_t(v);
            if (bigEndian) {
                dst[0] = (u >> 24) & 0xff; dst[1] = (u >> 16) & 0xff;
                dst[2] = (u >> 8) & 0xff;  dst[3] = u & 0xff;
            } else {
                dst[0] = u & 0xff;         dst[1] = (u >> 8) & 0xff;
                dst[2] = (u >> 16) & 0xff; dst[3] = (u >> 24) & 0xff;
            }
        }
    }

    static inline void writeDopSample(UInt8 *dst, uint16_t bits, UInt8 marker,
                                      UInt32 bytesPerSample, UInt32 bitsPerCh,
                                      bool bigEndian, bool alignedHigh) {
        UInt8 lo = bits & 0xff;
        UInt8 hi = (bits >> 8) & 0xff;
        if (bytesPerSample == 3) {
            if (bigEndian) { dst[0] = marker; dst[1] = hi; dst[2] = lo; }
            else { dst[0] = lo; dst[1] = hi; dst[2] = marker; }
        } else if (bytesPerSample == 4) {
            bool high = (bitsPerCh == 32) || alignedHigh;
            if (high) {
                if (bigEndian) { dst[0] = marker; dst[1] = hi; dst[2] = lo; dst[3] = 0; }
                else { dst[0] = 0; dst[1] = lo; dst[2] = hi; dst[3] = marker; }
            } else {
                if (bigEndian) { dst[0] = 0; dst[1] = marker; dst[2] = hi; dst[3] = lo; }
                else { dst[0] = lo; dst[1] = hi; dst[2] = marker; dst[3] = 0; }
            }
        }
    }

    static OSStatus render(ID, const AudioTimeStamp *, const AudioBufferList *, const AudioTimeStamp *,
                           AudioBufferList *out, const AudioTimeStamp *, void *ctx) {
        auto &s = *static_cast<Session *>(ctx);
        for (UInt32 i = 0; i < out->mNumberBuffers; i++) {
            auto &b = out->mBuffers[i];
            if (b.mData) memset(b.mData, 0, b.mDataByteSize);
        }
        if (out->mNumberBuffers != 1 || out->mBuffers[0].mNumberChannels != 2 || !out->mBuffers[0].mData) {
            s.bad = true;
            return 0;
        }
        if (s.bad.load(memory_order_acquire)) return 0;

        auto &buf = out->mBuffers[0];
        const UInt32 frameBytes = s.hwBytesPerFrame;
        if (!frameBytes || (buf.mDataByteSize % frameBytes) != 0) {
            s.bad = true;
            return 0;
        }
        const size_t frames = buf.mDataByteSize / frameBytes;
        const uint64_t pos = s.played.load(memory_order_relaxed);
        const uint64_t wr = s.written.load(memory_order_acquire);
        const uint64_t availTotal = wr >= pos ? (wr - pos) : 0;

        if (s.isDsdMode.load(memory_order_acquire)) {
            const bool blocked = s.paused.load(memory_order_relaxed) ||
                                 s.draining.load(memory_order_relaxed) ||
                                 s.lead > 0;
            const size_t available = blocked ? 0 : min<uint64_t>(frames, availTotal);
            s.lead -= min(s.lead, frames);
            if (s.draining.load(memory_order_relaxed)) s.quiet = true;
            const bool muted = s.mute.load(memory_order_relaxed);
            const UInt32 bps = frameBytes / 2;
            auto *bytes = static_cast<UInt8 *>(buf.mData);
            for (size_t i = 0; i < frames; i++) {
                UInt8 marker = s.odd ? 0xfa : 0x05;
                s.odd = !s.odd;
                for (size_t c = 0; c < 2; c++) {
                    uint16_t bits = (!muted && i < available)
                        ? s.payload[2 * ((pos + i) % capacity) + c]
                        : 0x6969;
                    writeDopSample(bytes, bits, marker, bps, s.hwBitsPerChannel, s.hwBigEndian, s.hwAlignedHigh);
                    bytes += bps;
                }
            }
            s.played.store(pos + available, memory_order_release);
            return 0;
        }

        // PCM path: only the first/last 5 ms of a transition are attenuated.
        // Signed int64_t arithmetic clamped >= 0 prevents unsigned underflow wrap!
        const size_t count = min<size_t>(frames, availTotal);
        const bool fadeOut = s.paused.load(memory_order_relaxed) || s.draining.load(memory_order_relaxed);
        const bool muted = s.mute.load(memory_order_relaxed);
        const double curRate = max(8000.0, s.activeRate.load(memory_order_relaxed));
        const float step = 1.f / float(curRate * 0.005);
        const int64_t trackLen = s.activeLength.load(memory_order_acquire);
        const int64_t trackBase = s.activeBase.load(memory_order_acquire);
        const int64_t trackOrig = s.activeTrackOrigin.load(memory_order_acquire);
        const bool gaplessArmed = s.gaplessBoundary.load(memory_order_acquire) != 0;
        const bool intPath = s.isIntMode.load(memory_order_acquire);

        size_t i = 0;
        if (intPath) {
            const UInt32 bps = frameBytes / 2;
            auto *bytes = static_cast<UInt8 *>(buf.mData);
            for (; i < count; i++) {
                if (fadeOut && s.gain <= 0.f) break;
                s.gain = clamp(s.gain + (fadeOut ? -step : step), 0.f, 1.f);
                float tailGain = 1.f;
                if (trackLen > 0 && !gaplessArmed) {
                    int64_t rem = max<int64_t>(0, trackLen - trackBase - (int64_t(pos) - trackOrig) - int64_t(i));
                    tailGain = min(1.f, float(rem) * step);
                }
                float g = muted ? 0.f : min(s.gain, tailGain);
                auto index = 2 * ((pos + i) % capacity);
                for (size_t c = 0; c < 2; c++) {
                    int32_t v = s.intSamples[index + c];
                    if (g <= 0.f) v = 0;
                    else if (g < 1.f) v = int32_t(llround(double(v) * double(g)));
                    writeIntSample(bytes, v, bps, s.hwBitsPerChannel, s.hwBigEndian, s.hwAlignedHigh);
                    bytes += bps;
                }
            }
        } else {
            auto *outPCM = static_cast<float *>(buf.mData);
            for (; i < count; i++) {
                if (fadeOut && s.gain <= 0.f) break;
                s.gain = clamp(s.gain + (fadeOut ? -step : step), 0.f, 1.f);
                float tailGain = 1.f;
                if (trackLen > 0 && !gaplessArmed) {
                    int64_t rem = max<int64_t>(0, trackLen - trackBase - (int64_t(pos) - trackOrig) - int64_t(i));
                    tailGain = min(1.f, float(rem) * step);
                }
                float g = muted ? 0.f : min(s.gain, tailGain);
                auto index = 2 * ((pos + i) % capacity);
                outPCM[2 * i] = s.samples[index] * g;
                outPCM[2 * i + 1] = s.samples[index + 1] * g;
            }
        }
        if (i < frames) s.gain = 0.f;
        if (s.draining.load(memory_order_relaxed) && s.gain <= 0.f) s.quiet = true;
        s.played.store(pos + i, memory_order_release);
        return 0;
    }

    static OSStatus invalidate(ID, UInt32, const AudioObjectPropertyAddress *, void *ctx) {
        static_cast<Session *>(ctx)->bad = true;
        return 0;
    }
    AudioObjectPropertyAddress watched[4] = {
        {physical, globalScope, 0}, {virt, globalScope, 0},
        {hog, globalScope, 0}, {nominal, globalScope, 0},
    };
    int listeners = 0;

    Session() {
        if (pipe(wakePipe) == 0) {
            fcntl(wakePipe[0], F_SETFL, O_NONBLOCK);
            fcntl(wakePipe[1], F_SETFL, O_NONBLOCK);
        }
    }

    void stopDecoderThread() {
        if (decoderThread.joinable()) {
            {
                unique_lock<mutex> lk(decodeMtx);
                stopDecoder = true;
                abortRead = true;
            }
            wakeDecoder();
            decoderThread.join();
        }
    }

    void teardownAudioIO() {
        drain();
        if (started) { AudioDeviceStop(dev, io); started = false; }
        if (io) { AudioDeviceDestroyIOProcID(dev, io); io = nullptr; }
        for (int i = 0; i < listeners; i++)
            AudioObjectRemovePropertyListener(i < 2 ? stream : dev, &watched[i], invalidate, this);
        listeners = 0;
    }

    ~Session() {
        stopDecoderThread();
        teardownAudioIO();
        if (owns) {
            try {
                if (changed && get<pid_t>(dev, hog) == getpid()) {
                    setProp(stream, physical, original);
                    for (int i = 0; i < 60 && get<Format>(stream, physical).mSampleRate != original.mSampleRate; i++)
                        usleep(10000);
                }
            } catch (...) {}
            try { if (get<pid_t>(dev, hog) == getpid()) setProp(dev, hog, pid_t(-1)); } catch (...) {}
        }
        if (track) track->close();
        if (wakePipe[0] >= 0) close(wakePipe[0]);
        if (wakePipe[1] >= 0) close(wakePipe[1]);
    }

    bool matches() {
        auto f = get<Format>(stream, physical), v = get<Format>(stream, virt);
        double curRate = activeRate.load(memory_order_relaxed);
        bool dsdNow = isDsdMode.load(memory_order_relaxed);
        if (get<pid_t>(dev, hog) != getpid() || get<double>(dev, nominal) != curRate) return false;
        if (f.mSampleRate != curRate || f.mBitsPerChannel != chosen.mBitsPerChannel ||
            f.mFormatID != kAudioFormatLinearPCM || f.mChannelsPerFrame != 2) return false;
        if (v.mSampleRate != curRate || v.mFormatID != kAudioFormatLinearPCM ||
            v.mChannelsPerFrame != 2) return false;
        if (dsdNow) {
            return v.mBitsPerChannel == chosen.mBitsPerChannel &&
                   v.mBytesPerFrame == chosen.mBytesPerFrame &&
                   v.mFormatFlags == chosen.mFormatFlags &&
                   f.mFormatFlags == chosen.mFormatFlags &&
                   f.mBytesPerFrame == chosen.mBytesPerFrame;
        }
        if (integerMode) {
            return v.mBitsPerChannel == chosen.mBitsPerChannel &&
                   v.mBytesPerFrame == chosen.mBytesPerFrame &&
                   (v.mFormatFlags & kAudioFormatFlagIsSignedInteger) &&
                   (f.mFormatFlags & kAudioFormatFlagIsSignedInteger);
        }
        return v.mBitsPerChannel == 32 && v.mBytesPerFrame == 8 && (v.mFormatFlags & kAudioFormatFlagIsFloat);
    }

    Format pickPhysicalFormat(double rate, UInt32 bits, bool dsdNow, bool &outInteger) {
        Format best{};
        int bestScore = -1;
        outInteger = false;
        for (const auto &entry : listProp<AudioStreamRangedDescription>(stream, kAudioStreamPropertyAvailablePhysicalFormats)) {
            auto f = entry.mFormat;
            if (f.mFormatID != kAudioFormatLinearPCM || f.mChannelsPerFrame != 2) continue;
            if (rate < entry.mSampleRateRange.mMinimum || rate > entry.mSampleRateRange.mMaximum) continue;
            if (dsdNow) {
                bool nonMixInt = (f.mFormatFlags & kAudioFormatFlagIsSignedInteger) &&
                                 (f.mFormatFlags & kAudioFormatFlagIsNonMixable);
                if (!nonMixInt) continue;
                int score = -1;
                if (f.mBitsPerChannel == 24 && f.mBytesPerFrame == 6) score = 300;
                else if (f.mBitsPerChannel == 24 && f.mBytesPerFrame == 8) score = 200;
                else if (f.mBitsPerChannel == 32 && f.mBytesPerFrame == 8) score = 100;
                if (score >= 0 && !(f.mFormatFlags & kAudioFormatFlagIsBigEndian)) score += 10;
                if (score > bestScore) { bestScore = score; best = f; }
            } else {
                if (f.mBitsPerChannel < bits) continue;
                bool isNonMix = (f.mFormatFlags & kAudioFormatFlagIsNonMixable) != 0;
                bool isSignedInt = (f.mFormatFlags & kAudioFormatFlagIsSignedInteger) != 0;
                if (isNonMix && !isSignedInt) continue;
                int score = 0;
                if (isNonMix && isSignedInt) {
                    // Prefer True Integer Mode (NonMixable SignedInteger) over mixable Float!
                    if (f.mBytesPerFrame != 4 && f.mBytesPerFrame != 6 && f.mBytesPerFrame != 8) continue;
                    score += 1000;
                }
                // Prefer closest bit depth >= source bits without wasting bandwidth
                score += (64 - int(f.mBitsPerChannel));
                if (!(f.mFormatFlags & kAudioFormatFlagIsBigEndian)) score += 4;
                if (score > bestScore) {
                    bestScore = score;
                    best = f;
                    outInteger = (isNonMix && isSignedInt);
                }
            }
        }
        if (!best.mBitsPerChannel) throw "DAC 不支持原采样率或位深，已停止";
        best.mSampleRate = rate;
        return best;
    }

    void parseOpenedTrack(OpenedTrack &t, uint64_t trackId, SInt64 size, bool unbounded, bool wantIntClient) {
        t.close();
        t.source.trackId = trackId;
        t.source.size = size;
        t.source.unbounded = unbounded || (size <= 0);
        t.source.page = -1;
        t.source.pageBytes = 0;
        t.source.knownSize = 0;
        t.source.wakeFd = wakePipe[0];
        t.source.abortFlag = &abortRead;

        if (!t.source.unbounded && t.dsd.parse(t.source)) {
            t.codec = "DSD";
            t.rate = t.dsd.dopSampleRate();
            t.length = t.dsd.frames;
            t.bits = 24;
            t.integerClient = false;
            return;
        }
        if (AudioFileOpenWithCallbacks(&t.source, Source::readAt, nullptr, Source::length, nullptr, 0, &t.audio) ||
            ExtAudioFileWrapAudioFileID(t.audio, false, &t.file))
            throw "无法解码原盘音频";
        Format src{}; UInt32 n = sizeof(src);
        check(ExtAudioFileGetProperty(t.file, kExtAudioFileProperty_FileDataFormat, &n, &src));
        SInt64 len = 0; n = sizeof(len);
        if (ExtAudioFileGetProperty(t.file, kExtAudioFileProperty_FileLengthFrames, &n, &len) != noErr) {
            len = 0;
        }
        t.length = len > 0 ? len : 0;
        t.codec = src.mFormatID == kAudioFormatFLAC ? "FLAC"
                : src.mFormatID == kAudioFormatAppleLossless ? "ALAC" : "PCM";
        t.rate = src.mSampleRate;
        if (t.rate <= 0 || src.mChannelsPerFrame != 2) throw "仅支持双声道音频";
        if (!t.source.unbounded && t.length <= 0) throw "仅支持有效长度双声道音频";
        if (src.mFormatID != kAudioFormatLinearPCM && src.mFormatID != kAudioFormatFLAC &&
            src.mFormatID != kAudioFormatAppleLossless)
            throw "直通仅支持 PCM、FLAC 和 ALAC";
        UInt32 b = src.mBitsPerChannel;
        if (!b && src.mFormatFlags >= 1 && src.mFormatFlags <= 4) b = 12 + 4 * src.mFormatFlags;
        if (!b || b > 32) throw "仅支持已知位深且不超过 32 位的无损音源";
        t.bits = b;
        applyClientFormat(t, wantIntClient);
    }

    void applyClientFormat(OpenedTrack &t, bool wantIntClient) {
        if (!t.file) return;
        Format cf{};
        if (wantIntClient) {
            cf = {t.rate, kAudioFormatLinearPCM, kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked, 8, 1, 8, 2, 32, 0};
        } else {
            cf = {t.rate, kAudioFormatLinearPCM, kAudioFormatFlagsNativeFloatPacked, 8, 1, 8, 2, 32, 0};
        }
        check(ExtAudioFileSetProperty(t.file, kExtAudioFileProperty_ClientDataFormat, sizeof(cf), &cf));
        client = cf;
        t.integerClient = wantIntClient;
    }

    void configureHardwareForTrack(bool firstOpen) {
        bool dsdNow = track->dsd.multiple != 0;
        bool wantInt = false;
        Format nextChosen = pickPhysicalFormat(track->rate, track->bits, dsdNow, wantInt);
        if (!dsdNow && track->integerClient != wantInt) {
            applyClientFormat(*track, wantInt);
        }

        if (firstOpen) {
            for (int i = 0; i < 100 && get<pid_t>(dev, hog) != -1; i++) usleep(20000);
            if (get<pid_t>(dev, hog) != -1) throw "DAC 正被其他程序独占";
            setProp(dev, hog, getpid());
            owns = true;
            if (get<pid_t>(dev, hog) != getpid()) throw "独占失败";
            original = get<Format>(stream, physical);
        } else {
            teardownAudioIO();
        }

        chosen = nextChosen;
        integerMode = wantInt;
        isDsdMode = dsdNow;
        isIntMode = wantInt;
        activeRate = track->rate;
        activeLength = track->length;
        activeBase = 0;
        activeTrackOrigin = 0;
        gaplessBoundary = 0;

        if (dsdNow || integerMode) {
            hwBytesPerFrame = chosen.mBytesPerFrame;
            hwBitsPerChannel = chosen.mBitsPerChannel;
            hwBigEndian = (chosen.mFormatFlags & kAudioFormatFlagIsBigEndian) != 0;
            hwAlignedHigh = (chosen.mFormatFlags & kAudioFormatFlagIsAlignedHigh) != 0;
        } else {
            hwBytesPerFrame = 8;
            hwBitsPerChannel = 32;
            hwBigEndian = false;
            hwAlignedHigh = false;
        }

        Format curPhys = get<Format>(stream, physical);
        if (curPhys.mFormatFlags != chosen.mFormatFlags ||
            curPhys.mSampleRate != track->rate ||
            curPhys.mBitsPerChannel != chosen.mBitsPerChannel ||
            curPhys.mBytesPerFrame != chosen.mBytesPerFrame) {
            changed = true;
            setProp(stream, physical, chosen);
        }
        for (int i = 0; i < 200 && !matches(); i++) usleep(10000);
        if (!matches()) throw "硬件格式不匹配，禁止重采样";
        bad = false;
        draining = false;
        quiet = false;
        gain = 0.f;
        check(AudioDeviceCreateIOProcID(dev, render, this, &io));
        for (; listeners < 4; listeners++)
            check(AudioObjectAddPropertyListener(listeners < 2 ? stream : dev, &watched[listeners], invalidate, this));
    }

    void emitTrackMetadata(uint64_t trackId, bool switched = false, bool gapless = false) {
        double dur = (track->length > 0 && track->rate > 0) ? (double(track->length) / track->rate) : 0.0;
        NSMutableDictionary *d = [@{
            @"duration": @(dur),
            @"bits": @(track->bits),
            @"codec": @(track->codec.c_str()),
            @"integerMode": @(integerMode),
            @"volumeMode": @(volume.volumeMode()),
            @"fixedVolume": @(volume.isFixed),
        } mutableCopy];
        if (trackId) d[@"trackId"] = @(trackId);
        if (switched) d[@"switched"] = @YES;
        if (gapless) d[@"gaplessSwitched"] = @YES;
        if (started) {
            d[@"rate"] = @(get<Format>(stream, physical).mSampleRate);
            d[@"source"] = @(track->rate);
            d[@"dop"] = @(track->dsd.multiple);
            d[@"dsdBaseRate"] = @(track->dsd.baseRate);
            d[@"hardwareBits"] = @(chosen.mBitsPerChannel);
            d[@"owner"] = @(get<pid_t>(dev, hog));
        }
        sendState(d);
    }

    void openTrack(NSString *uid, SInt64 size, bool unbounded) {
        for (NSDictionary *d in devices()) {
            if ([d[@"id"] isEqual:uid]) dev = [d[@"device"] unsignedIntValue];
        }
        if (!dev) throw "音频设备未连接";
        stream = selectOutputStream(dev);
        if (!stream) throw "未找到可用的立体声输出流";
        parseOpenedTrack(*track, 0, size, unbounded, false);
        configureHardwareForTrack(true);
        emitTrackMetadata(0);
    }

    void seekLocked(double value) {
        if (!isfinite(value)) return;
        if (started) { drain(); check(AudioDeviceStop(dev, io)); started = false; }
        draining = false;
        quiet = false;
        gain = 0.f;
        double maxSec = track->length > 0 ? double(track->length) / track->rate : value;
        SInt64 targetFrame = SInt64(clamp(value, 0.0, max(0.0, maxSec)) * track->rate);
        if (track->file) check(ExtAudioFileSeek(track->file, targetFrame));
        activeBase = targetFrame;
        activeTrackOrigin = 0;
        gaplessBoundary = 0;
        played = 0;
        written = 0;
        eof = false;
        hasReconfigNext = false;
    }

    void switchTrackLocked(const SwitchSpec &sw) {
        // Keep CoreAudio Hog Mode alive across track changes!
        if (started) { drain(); }
        bool prevDsd = track->dsd.multiple != 0;
        double prevRate = track->rate;
        bool prevInt = integerMode;

        auto nextTrack = std::make_unique<OpenedTrack>();
        parseOpenedTrack(*nextTrack, sw.trackId, sw.size, sw.unbounded, prevInt);
        bool nextDsd = nextTrack->dsd.multiple != 0;
        bool compatible = (nextTrack->rate == prevRate) && (nextDsd == prevDsd) &&
                          (nextTrack->bits <= chosen.mBitsPerChannel);

        track = std::move(nextTrack);
        queuedNext.valid = false;
        hasReconfigNext = false;

        if (compatible && io) {
            if (started) { check(AudioDeviceStop(dev, io)); started = false; }
            activeLength = track->length;
            activeBase = 0;
            activeTrackOrigin = 0;
            gaplessBoundary = 0;
            played = 0;
            written = 0;
            eof = false;
            draining = false;
            quiet = false;
            gain = 0.f;
            paused = sw.paused;
            if (sw.position > 0) seekLocked(sw.position);
            emitTrackMetadata(sw.trackId, true, false);
        } else {
            configureHardwareForTrack(false);
            played = 0;
            written = 0;
            eof = false;
            paused = sw.paused;
            if (sw.position > 0) seekLocked(sw.position);
            emitTrackMetadata(sw.trackId, true, false);
        }
    }

    bool tryGaplessHandoffInDecoder() {
        uint64_t boundary = written.load(memory_order_acquire);
        if (boundary == 0) return false;
        QueuedSpec spec;
        {
            unique_lock<mutex> lk(decodeMtx);
            if (!queuedNext.valid || gaplessBoundary.load(memory_order_acquire) != 0) return false;
            spec = queuedNext;
            queuedNext.valid = false;
        }
        try {
            auto nextTrack = std::make_unique<OpenedTrack>();
            parseOpenedTrack(*nextTrack, spec.trackId, spec.size, spec.unbounded, integerMode);
            bool nextDsd = nextTrack->dsd.multiple != 0;
            bool curDsd = track->dsd.multiple != 0;
            bool compatible = (nextTrack->rate == track->rate) && (nextDsd == curDsd) &&
                              (nextTrack->bits <= chosen.mBitsPerChannel);
            if (compatible) {
                {
                    unique_lock<mutex> lk(decodeMtx);
                    pendingNextTrackId = spec.trackId;
                    pendingNextLength = nextTrack->length;
                    pendingNextBits = nextTrack->bits;
                    pendingNextCodec = nextTrack->codec;
                }
                track = std::move(nextTrack);

                // Arm sample-exact ring buffer handoff: ZERO gap, ZERO fade, ZERO DAC pop!
                gaplessBoundary.store(boundary, memory_order_release);
                eof = false;
                return true;
            } else {
                // Format differs (e.g. 44.1 -> 96 kHz or PCM <-> DSD): drain current track, then reconfig cleanly
                unique_lock<mutex> lk(decodeMtx);
                reconfigSpec = spec;
                hasReconfigNext = true;
                return false;
            }
        } catch (const char *) {
            if (abortRead.load(memory_order_acquire)) return false;
            // Failed to pre-open next track; fall back to normal track end
            return false;
        }
    }

    void decoderLoop() {
        while (true) {
            {
                unique_lock<mutex> lk(decodeMtx);
                if (stopDecoder.load()) return;
                if (parkRequest.load()) {
                    decoderParked = true;
                    parkCv.notify_all();
                    decodeCv.wait(lk, [&] { return !parkRequest.load() || stopDecoder.load(); });
                    decoderParked = false;
                    if (stopDecoder.load()) return;
                    continue;
                }
            }

            if (eof.load(memory_order_acquire)) {
                if (tryGaplessHandoffInDecoder()) continue;
                unique_lock<mutex> lk(decodeMtx);
                decodeCv.wait_for(lk, chrono::milliseconds(15), [&] {
                    return stopDecoder.load() || parkRequest.load() || queuedNext.valid || !eof.load();
                });
                continue;
            }

            uint64_t w = written.load(memory_order_relaxed);
            uint64_t p = played.load(memory_order_acquire);
            size_t offset = size_t(w % capacity);
            uint64_t freeFrames = capacity - (w - p);
            UInt32 count = UInt32(min<uint64_t>(capacity - offset, freeFrames));
            if (count < 4096 && offset + count < capacity) {
                unique_lock<mutex> lk(decodeMtx);
                decodeCv.wait_for(lk, chrono::milliseconds(8), [&] {
                    if (stopDecoder.load() || parkRequest.load()) return true;
                    uint64_t curFree = capacity - (written.load() - played.load());
                    return curFree >= 8192;
                });
                continue;
            }
            if (count == 0) {
                unique_lock<mutex> lk(decodeMtx);
                decodeCv.wait_for(lk, chrono::milliseconds(5));
                continue;
            }
            // Cap each decode batch so park/stop/seek latency stays low
            count = min<UInt32>(count, 16384);

            try {
                if (track->dsd.multiple) {
                    SInt64 dsdPos = activeBase.load(memory_order_relaxed) + SInt64(w - uint64_t(activeTrackOrigin.load(memory_order_relaxed)));
                    if (gaplessBoundary.load(memory_order_acquire) != 0) {
                        // Currently decoding track B after gaplessBoundary
                        dsdPos = SInt64(w - gaplessBoundary.load(memory_order_acquire));
                    }
                    count = track->dsd.decode(track->source, dsdPos, count, payload.data() + offset * 2);
                } else if (integerMode) {
                    AudioBufferList buf{1, {{2, count * 8, intSamples.data() + offset * 2}}};
                    OSStatus err = ExtAudioFileRead(track->file, &count, &buf);
                    if (err) {
                        if (abortRead.load(memory_order_acquire)) continue;
                        throw "解码音频流失败";
                    }
                } else {
                    AudioBufferList buf{1, {{2, count * 8, samples.data() + offset * 2}}};
                    OSStatus err = ExtAudioFileRead(track->file, &count, &buf);
                    if (err) {
                        if (abortRead.load(memory_order_acquire)) continue;
                        throw "解码音频流失败";
                    }
                }
                if (abortRead.load(memory_order_acquire)) continue;
                if (count == 0) {
                    eof.store(true, memory_order_release);
                } else {
                    written.store(w + count, memory_order_release);
                }
            } catch (const char *msg) {
                if (abortRead.load(memory_order_acquire)) continue;
                {
                    unique_lock<mutex> lk(decodeMtx);
                    decodeErrorMsg = msg;
                    decodeFailed = true;
                }
                return;
            }
        }
    }

    void run() {
        fcntl(0, F_SETFL, O_NONBLOCK);
        decoderThread = thread([this] { decoderLoop(); });

        string pending;
        int tick = 0, stalled = 0;
        uint64_t previous = 0;
        while (true) @autoreleasepool {
            pollfd pfd{0, POLLIN, 0};
            int pr = poll(&pfd, 1, 5);
            if (pr > 0 && (pfd.revents & (POLLIN | POLLHUP | POLLERR))) {
                char bytes[1024];
                auto n = ::read(0, bytes, sizeof(bytes));
                if (n == 0 || (n < 0 && errno != EAGAIN && errno != EINTR)) return;
                if (n > 0) pending.append(bytes, size_t(n));
            }

            size_t end;
            double requested = -1, target = -1;
            unsigned long serial = 0;
            bool hasSwitch = false;
            SwitchSpec sw{};

            while ((end = pending.find('\n')) != string::npos) {
                auto cmd = pending.substr(0, end);
                pending.erase(0, end + 1);
                if (!cmd.empty() && cmd.back() == '\r') cmd.pop_back();
                if (cmd.empty()) continue;

                // Instant commands (never touch decoderThread — <1 ms latency!)
                if (cmd == "stop") return;
                if (cmd == "pause") paused = true;
                else if (cmd == "resume") paused = false;
                else if (cmd.find("volume ") == 0) requested = atof(cmd.c_str() + 7);
                else if (cmd == "mute") { requested = -1; setVolume(0); }
                else if (cmd.find("restore ") == 0) { requested = -1; setVolume(atof(cmd.c_str() + 8)); }
                else if (cmd.find("fixed_volume ") == 0) {
                    volume.fixedVolume = atoi(cmd.c_str() + 13) != 0;
                } else if (cmd.find("seek ") == 0) {
                    sscanf(cmd.c_str() + 5, "%lf %lu", &target, &serial);
                } else if (cmd.find("queue_next ") == 0) {
                    unsigned long long tid = 0;
                    long long sz = 0;
                    int unb = 0;
                    if (sscanf(cmd.c_str() + 11, "%llu %lld %d", &tid, &sz, &unb) >= 2 && tid > 0) {
                        unique_lock<mutex> lk(decodeMtx);
                        queuedNext = {uint64_t(tid), SInt64(sz), unb != 0 || sz <= 0, true};
                        decodeCv.notify_all();
                    }
                } else if (cmd.find("switch ") == 0) {
                    unsigned long long tid = 0;
                    long long sz = 0;
                    double posSec = 0;
                    int pFlag = 0, unb = 0;
                    if (sscanf(cmd.c_str() + 7, "%llu %lld %lf %d %d", &tid, &sz, &posSec, &pFlag, &unb) >= 4) {
                        sw = {uint64_t(tid), SInt64(sz), posSec, pFlag != 0, unb != 0 || sz <= 0};
                        hasSwitch = true;
                    }
                }
            }

            if (hasSwitch) {
                parkDecoder();
                switchTrackLocked(sw);
                stalled = 0;
                previous = 0;
                resumeDecoder();
            }

            if (target >= 0) {
                parkDecoder();
                seekLocked(target);
                stalled = 0;
                previous = 0;
                double curTime = double(activeBase.load()) / max(1.0, activeRate.load());
                sendState(@{@"time": @(curTime), @"seeked": @YES, @"serial": @(serial)});
                resumeDecoder();
            }

            if (requested >= 0) setVolume(requested, true);

            if (decodeFailed.load(memory_order_acquire)) {
                unique_lock<mutex> lk(decodeMtx);
                throw string(decodeErrorMsg);
            }

            // Check if playback crossed a gapless ring-buffer boundary!
            uint64_t gb = gaplessBoundary.load(memory_order_acquire);
            if (gb != 0 && played.load(memory_order_acquire) >= gb) {
                uint64_t nextTid = 0;
                SInt64 nextLen = 0;
                UInt32 nextBits = 24;
                string nextCodec;
                {
                    unique_lock<mutex> lk(decodeMtx);
                    nextTid = pendingNextTrackId;
                    nextLen = pendingNextLength;
                    nextBits = pendingNextBits;
                    nextCodec = pendingNextCodec;
                }
                activeTrackOrigin.store(int64_t(gb), memory_order_release);
                activeBase.store(0, memory_order_release);
                activeLength.store(nextLen, memory_order_release);
                gaplessBoundary.store(0, memory_order_release);
                double dur = (nextLen > 0 && activeRate.load() > 0) ? (double(nextLen) / activeRate.load()) : 0.0;
                sendState(@{
                    @"gaplessSwitched": @YES,
                    @"trackId": @(nextTid),
                    @"duration": @(dur),
                    @"bits": @(nextBits),
                    @"codec": @(nextCodec.c_str()),
                    @"rate": @(get<Format>(stream, physical).mSampleRate),
                    @"source": @(activeRate.load()),
                    @"dop": @(isDsdMode.load() ? track->dsd.multiple : 0),
                    @"hardwareBits": @(chosen.mBitsPerChannel),
                    @"integerMode": @(integerMode),
                    @"volumeMode": @(volume.volumeMode()),
                    @"fixedVolume": @(volume.isFixed),
                    @"owner": @(get<pid_t>(dev, hog)),
                });
            }

            if (bad || ((!started || tick % 20 == 0) && !matches()))
                throw "独占或采样率发生变化，已停止";

            if (volume.rising && requested < 0 && !mute) setVolume(volume.last, true);

            // Start CoreAudio IO once the decoder has pre-buffered initial audio (or hit EOF)
            if (!started && (written.load(memory_order_acquire) >= 4096 || eof.load(memory_order_acquire))) {
                lead = size_t(activeRate.load() * 0.025);
                check(AudioDeviceStart(dev, io));
                started = true;
                if (!matches()) throw "DAC 启动格式不匹配";
                sendState(@{
                    @"rate": @(get<Format>(stream, physical).mSampleRate),
                    @"source": @(activeRate.load()),
                    @"dop": @(track->dsd.multiple),
                    @"dsdBaseRate": @(track->dsd.baseRate),
                    @"hardwareBits": @(chosen.mBitsPerChannel),
                    @"integerMode": @(integerMode),
                    @"volumeMode": @(volume.volumeMode()),
                    @"fixedVolume": @(volume.isFixed),
                    @"owner": @(get<pid_t>(dev, hog)),
                });
            }

            if (tick++ % 20 == 0) {
                auto pos = played.load(memory_order_acquire);
                if (started && !paused && pos == previous) {
                    if (++stalled > 50) throw "DAC 无响应，已停止";
                } else {
                    stalled = 0;
                }
                previous = pos;
                int64_t trackFrame = activeBase.load() + (int64_t(pos) - activeTrackOrigin.load());
                double curTime = max(0.0, double(trackFrame) / max(1.0, activeRate.load()));
                sendState(@{@"time": @(curTime)});
            }

            if (eof.load(memory_order_acquire) && played.load(memory_order_acquire) >= written.load(memory_order_acquire)) {
                int64_t trackFrame = activeBase.load() + (int64_t(played.load()) - activeTrackOrigin.load());
                int64_t expectedLen = activeLength.load();
                if (expectedLen > 0 && trackFrame + 1 < expectedLen)
                    throw "音频文件不完整";
                if (hasReconfigNext) {
                    // Format-change queued next track: keep Hog Mode and switch seamlessly
                    QueuedSpec spec;
                    {
                        unique_lock<mutex> lk(decodeMtx);
                        spec = reconfigSpec;
                        hasReconfigNext = false;
                    }
                    parkDecoder();
                    switchTrackLocked({spec.trackId, spec.size, 0.0, false, spec.unbounded});
                    stalled = 0;
                    previous = 0;
                    resumeDecoder();
                    continue;
                }
                usleep(100000);
                sendState(@{@"ended": @YES});
                return;
            }
        }
    }
};

int main(int argc, char **argv) {
    @autoreleasepool {
        signal(SIGPIPE, SIG_IGN);
        try {
            if (argc == 2 && !strcmp(argv[1], "--bridge")) return bridgeMain();
            if (argc == 1) { sendState(@{@"devices": devices()}); return 0; }
            if (argc < 6) return 2;
            Session s;
            bool unbounded = false;
            for (int i = 6; i < argc; i++) {
                if (!strcmp(argv[i], "--fixed-volume") || !strcmp(argv[i], "fixed=1")) s.volume.fixedVolume = true;
                else if (!strcmp(argv[i], "--unbounded") || !strcmp(argv[i], "unbounded=1")) unbounded = true;
            }
            SInt64 sz = atoll(argv[2]);
            if (sz <= 0) unbounded = true;
            s.openTrack(@(argv[1]), sz, unbounded);
            if (atof(argv[3]) > 0) s.seekLocked(atof(argv[3]));
            s.setVolume(atof(argv[4]));
            s.paused = atoi(argv[5]) != 0;
            s.run();
        } catch (const char *msg) {
            sendState(@{@"error": @(msg)});
            return 1;
        } catch (const string &msg) {
            sendState(@{@"error": @(msg.c_str())});
            return 1;
        }
    }
}
