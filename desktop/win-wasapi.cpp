// Self-contained C++17 Windows WASAPI Exclusive Event-Driven Audio Engine.
// Mirrors the JSON-lines IPC protocol of mac-usb.mm (devices, play, queue_next,
// pause, resume, seek, volume, mute, restore, fixed_volume, stop, quit).
//
// Build (MinGW-w64 / MSYS2):
//   g++ -std=c++17 -O2 -Wall -Wextra win-wasapi.cpp -lole32 -lmmdevapi -lavrt -lksuser -o dist/lr-wasapi.exe
// Build (MSVC):
//   cl /std:c++17 /O2 /EHsc win-wasapi.cpp ole32.lib mmdevapi.lib avrt.lib ksuser.lib /Fe:dist\lr-wasapi.exe

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <windows.h>
#include <initguid.h>
#include <objbase.h>
#include <mmreg.h>
#include <ks.h>
#include <ksmedia.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <endpointvolume.h>
#include <avrt.h>
#include <functiondiscoverykeys_devpkey.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mfreadwrite.h>
#include <propvarutil.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

using namespace std;

// Safe COM release helper
template <typename T>
struct ComPtr {
    T *ptr = nullptr;
    ComPtr() = default;
    ~ComPtr() { reset(); }
    ComPtr(const ComPtr &) = delete;
    ComPtr &operator=(const ComPtr &) = delete;
    ComPtr(ComPtr &&o) noexcept : ptr(o.ptr) { o.ptr = nullptr; }
    ComPtr &operator=(ComPtr &&o) noexcept {
        if (this != &o) { reset(); ptr = o.ptr; o.ptr = nullptr; }
        return *this;
    }
    void reset(T *p = nullptr) {
        if (ptr) ptr->Release();
        ptr = p;
    }
    T **put() { reset(); return &ptr; }
    void **put_void() { reset(); return reinterpret_cast<void **>(&ptr); }
    T *operator->() const { return ptr; }
    explicit operator bool() const { return ptr != nullptr; }
};

static mutex gStdoutMtx;

static string jsonEscape(const string &s) {
    string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", unsigned(c));
                    out += buf;
                } else {
                    out.push_back(char(c));
                }
        }
    }
    return out;
}

static void emitJson(const string &jsonLine) {
    lock_guard<mutex> lk(gStdoutMtx);
    fwrite(jsonLine.data(), 1, jsonLine.size(), stdout);
    fputc('\n', stdout);
    fflush(stdout);
}

static void emitError(const string &msg) {
    emitJson(string("{\"error\":\"") + jsonEscape(msg) + "\"}");
}

static string wideToUtf8(const wchar_t *w) {
    if (!w || !*w) return {};
    int needed = WideCharToMultiByte(CP_UTF8, 0, w, -1, nullptr, 0, nullptr, nullptr);
    if (needed <= 1) return {};
    string out(size_t(needed - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, w, -1, &out[0], needed, nullptr, nullptr);
    return out;
}

static wstring utf8ToWide(const string &s) {
    if (s.empty()) return {};
    int needed = MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, nullptr, 0);
    if (needed <= 1) return {};
    wstring out(size_t(needed - 1), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.c_str(), -1, &out[0], needed);
    return out;
}

// Lightweight flat JSON object field extractors for IPC commands
static bool jsonGetString(const string &line, const string &key, string &out) {
    string pat = "\"" + key + "\"";
    size_t p = line.find(pat);
    if (p == string::npos) return false;
    p = line.find(':', p + pat.size());
    if (p == string::npos) return false;
    while (++p < line.size() && (line[p] == ' ' || line[p] == '\t')) {}
    if (p >= line.size() || line[p] != '"') return false;
    ++p;
    string res;
    while (p < line.size()) {
        char c = line[p++];
        if (c == '"') { out = std::move(res); return true; }
        if (c == '\\' && p < line.size()) {
            char e = line[p++];
            switch (e) {
                case '"':  res.push_back('"'); break;
                case '\\': res.push_back('\\'); break;
                case '/':  res.push_back('/'); break;
                case 'n':  res.push_back('\n'); break;
                case 'r':  res.push_back('\r'); break;
                case 't':  res.push_back('\t'); break;
                default:   res.push_back(e); break;
            }
        } else {
            res.push_back(c);
        }
    }
    return false;
}

static bool jsonGetNumber(const string &line, const string &key, double &out) {
    string pat = "\"" + key + "\"";
    size_t p = line.find(pat);
    if (p == string::npos) return false;
    p = line.find(':', p + pat.size());
    if (p == string::npos) return false;
    while (++p < line.size() && (line[p] == ' ' || line[p] == '\t')) {}
    if (p >= line.size()) return false;
    char *endPtr = nullptr;
    double val = strtod(line.c_str() + p, &endPtr);
    if (endPtr == line.c_str() + p) return false;
    out = val;
    return true;
}

static bool jsonGetBool(const string &line, const string &key, bool &out) {
    string pat = "\"" + key + "\"";
    size_t p = line.find(pat);
    if (p == string::npos) return false;
    p = line.find(':', p + pat.size());
    if (p == string::npos) return false;
    while (++p < line.size() && (line[p] == ' ' || line[p] == '\t')) {}
    if (line.compare(p, 4, "true") == 0) { out = true; return true; }
    if (line.compare(p, 5, "false") == 0) { out = false; return true; }
    if (p < line.size() && (line[p] == '1' || line[p] == '0')) { out = (line[p] == '1'); return true; }
    return false;
}

// ---------------------------------------------------------------------------
// Dynamic Windows Media Foundation Loader (ZERO link-time dependency!)
// Enables native decoding of FLAC / ALAC / M4A / MP3 / AAC on Windows 10/11.
// ---------------------------------------------------------------------------
struct DynamicMF {
    using FnMFStartup = HRESULT(WINAPI *)(ULONG, DWORD);
    using FnMFShutdown = HRESULT(WINAPI *)();
    using FnMFCreateMediaType = HRESULT(WINAPI *)(IMFMediaType **);
    using FnMFCreateSourceReaderFromURL = HRESULT(WINAPI *)(LPCWSTR, IMFAttributes *, IMFSourceReader **);

    HMODULE hMfplat = nullptr;
    HMODULE hMfreadwrite = nullptr;
    FnMFStartup pMFStartup = nullptr;
    FnMFShutdown pMFShutdown = nullptr;
    FnMFCreateMediaType pMFCreateMediaType = nullptr;
    FnMFCreateSourceReaderFromURL pMFCreateSourceReaderFromURL = nullptr;
    bool initialized = false;

    bool ensureLoaded() {
        if (initialized) return true;
        hMfplat = LoadLibraryW(L"mfplat.dll");
        hMfreadwrite = LoadLibraryW(L"mfreadwrite.dll");
        if (!hMfplat || !hMfreadwrite) return false;
        auto loadSym = [](HMODULE mod, const char *name) -> void * {
            return reinterpret_cast<void *>(GetProcAddress(mod, name));
        };
        pMFStartup = reinterpret_cast<FnMFStartup>(loadSym(hMfplat, "MFStartup"));
        pMFShutdown = reinterpret_cast<FnMFShutdown>(loadSym(hMfplat, "MFShutdown"));
        pMFCreateMediaType = reinterpret_cast<FnMFCreateMediaType>(loadSym(hMfplat, "MFCreateMediaType"));
        pMFCreateSourceReaderFromURL = reinterpret_cast<FnMFCreateSourceReaderFromURL>(
            loadSym(hMfreadwrite, "MFCreateSourceReaderFromURL"));
        if (!pMFStartup || !pMFCreateMediaType || !pMFCreateSourceReaderFromURL) return false;
        if (FAILED(pMFStartup(MF_VERSION, MFSTARTUP_NOSOCKET))) return false;
        initialized = true;
        return true;
    }

    ~DynamicMF() {
        if (initialized && pMFShutdown) pMFShutdown();
        if (hMfreadwrite) FreeLibrary(hMfreadwrite);
        if (hMfplat) FreeLibrary(hMfplat);
    }
};

static DynamicMF gMF;

// ---------------------------------------------------------------------------
// Built-in Bit-Perfect Audio File Decoder (WAV, AIFF, DSF/DFF DoP v1.1, Raw PCM,
// plus Windows Media Foundation fallback for FLAC / ALAC / etc.)
// Outputs either MSB-aligned int32_t stereo PCM OR 16-bit DSD DoP payload words.
// ---------------------------------------------------------------------------
struct AudioTrackDecoder {
    enum class Kind { None, Wav, Aiff, Dsf, Dff, RawPcm, MediaFoundation };
    Kind kind = Kind::None;
    FILE *fp = nullptr;
    int64_t fileSize = 0;

    // Stream metadata
    string codec = "PCM";
    uint32_t sampleRate = 0;   // PCM rate or DoP carrier rate
    uint32_t bitsPerSample = 16;
    uint32_t channels = 2;
    int64_t totalFrames = 0;
    int64_t curFrame = 0;

    // Container data layout
    int64_t dataOffset = 0;
    int64_t dataBytes = 0;
    uint16_t wavFormatTag = 1; // 1 = PCM, 3 = IEEE Float
    uint32_t bytesPerSample = 2;
    bool bigEndian = false;

    // DSD / DoP v1.1 state
    int dsdMultiple = 0;       // 64, 128, 256
    int dsdBaseRate = 44100;   // 44100 or 48000
    uint32_t dsdBlockSize = 0;
    bool dsdReverseBits = false;
    unsigned dsdTailBits = 0;
    vector<uint8_t> dsdBuf;
    int64_t dsdCachedGroup = -1;

    // Dynamic Media Foundation reader state
    ComPtr<IMFSourceReader> mfReader;
    vector<int32_t> mfOverflow;
    size_t mfOverflowPos = 0;
    uint32_t mfBits = 16;

    ~AudioTrackDecoder() { close(); }

    void close() {
        if (fp) { fclose(fp); fp = nullptr; }
        mfReader.reset();
        mfOverflow.clear();
        mfOverflowPos = 0;
        dsdBuf.clear();
        dsdCachedGroup = -1;
        kind = Kind::None;
        dsdMultiple = 0;
        sampleRate = 0;
        totalFrames = 0;
        curFrame = 0;
    }

    static uint16_t rd16LE(const uint8_t *p) { return uint16_t(p[0]) | (uint16_t(p[1]) << 8); }
    static uint32_t rd32LE(const uint8_t *p) {
        return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
    }
    static uint64_t rd64LE(const uint8_t *p) {
        uint64_t v = 0;
        for (int i = 7; i >= 0; --i) v = (v << 8) | p[i];
        return v;
    }
    static uint16_t rd16BE(const uint8_t *p) { return (uint16_t(p[0]) << 8) | uint16_t(p[1]); }
    static uint32_t rd32BE(const uint8_t *p) {
        return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
    }
    static uint64_t rd64BE(const uint8_t *p) {
        uint64_t v = 0;
        for (int i = 0; i < 8; ++i) v = (v << 8) | p[i];
        return v;
    }
    static uint8_t reverseByte(uint8_t x) {
        x = uint8_t((x >> 4) | (x << 4));
        x = uint8_t(((x & 0xcc) >> 2) | ((x & 0x33) << 2));
        return uint8_t(((x & 0xaa) >> 1) | ((x & 0x55) << 1));
    }

    static double decodeExtended80(const uint8_t b[10]) {
        int sign = (b[0] & 0x80) ? -1 : 1;
        int exp = ((int(b[0] & 0x7f) << 8) | b[1]) - 16383;
        uint64_t mant = rd64BE(b + 2);
        if (exp == -16383 && mant == 0) return 0.0;
        return sign * ldexp(double(mant), exp - 63);
    }

    bool seekFile(int64_t off) {
        return _fseeki64(fp, off, SEEK_SET) == 0;
    }

    bool readExact(int64_t off, void *dst, size_t n) {
        if (!seekFile(off)) return false;
        return fread(dst, 1, n, fp) == n;
    }

    bool open(const string &filePath, uint32_t rawRate = 0, uint32_t rawBits = 0, uint32_t rawCh = 2) {
        close();
        wstring wpath = utf8ToWide(filePath);
        fp = _wfopen(wpath.c_str(), L"rb");
        if (!fp) throw runtime_error("无法打开音频文件");
        _fseeki64(fp, 0, SEEK_END);
        fileSize = _ftelli64(fp);
        _fseeki64(fp, 0, SEEK_SET);
        if (fileSize < 16) throw runtime_error("音频文件为空或损坏");

        if (rawRate > 0 && rawBits > 0) {
            kind = Kind::RawPcm;
            codec = "PCM";
            sampleRate = rawRate;
            bitsPerSample = rawBits;
            channels = rawCh ? rawCh : 2;
            bytesPerSample = (rawBits + 7) / 8;
            dataOffset = 0;
            dataBytes = fileSize;
            totalFrames = fileSize / int64_t(bytesPerSample * channels);
            return true;
        }

        uint8_t head[16] = {};
        if (!readExact(0, head, 16)) throw runtime_error("无法读取音频头部");

        if (memcmp(head, "DSD ", 4) == 0) return parseDsf();
        if (memcmp(head, "FRM8", 4) == 0 && memcmp(head + 12, "DSD ", 4) == 0) return parseDff();
        if (memcmp(head, "RIFF", 4) == 0 && memcmp(head + 8, "WAVE", 4) == 0) return parseWav();
        if (memcmp(head, "FORM", 4) == 0 &&
            (memcmp(head + 8, "AIFF", 4) == 0 || memcmp(head + 8, "AIFC", 4) == 0))
            return parseAiff();

        // Fallback to Windows Media Foundation for FLAC / ALAC / M4A / MP3 / AAC
        fclose(fp);
        fp = nullptr;
        return openMediaFoundation(wpath);
    }

    bool validateDsdRate(uint64_t hz) {
        if (hz == 2822400 || hz == 5644800 || hz == 11289600) {
            dsdBaseRate = 44100;
            dsdMultiple = int(hz / 44100);
            sampleRate = uint32_t(hz / 16);
            return true;
        }
        if (hz == 3072000 || hz == 6144000 || hz == 12288000) {
            dsdBaseRate = 48000;
            dsdMultiple = int(hz / 48000);
            sampleRate = uint32_t(hz / 16);
            return true;
        }
        return false;
    }

    bool parseDsf() {
        uint8_t h[92] = {};
        if (fileSize < 92 || !readExact(0, h, 92)) throw runtime_error("DSF 文件头损坏");
        if (memcmp(h + 28, "fmt ", 4) != 0 || rd32LE(h + 40) != 1 || rd32LE(h + 44) != 0 ||
            rd32LE(h + 52) != 2 || memcmp(h + 80, "data", 4) != 0)
            throw runtime_error("仅支持双声道未压缩 DSF");
        uint64_t hz = rd32LE(h + 56);
        uint32_t bitOrder = rd32LE(h + 60);
        if (bitOrder != 1 && bitOrder != 8) throw runtime_error("DSF 位序错误");
        dsdReverseBits = (bitOrder == 1);
        uint64_t samples = rd64LE(h + 64);
        dsdTailBits = unsigned(samples % 16);
        totalFrames = int64_t(samples / 16 + (dsdTailBits != 0 ? 1 : 0));
        dsdBlockSize = rd32LE(h + 72);
        dataOffset = 92;
        if (dsdBlockSize != 4096 || totalFrames <= 0 || totalFrames > (fileSize - dataOffset) / 4)
            throw runtime_error("DSF 数据长度错误");
        if (!validateDsdRate(hz)) throw runtime_error("仅支持 DSD64 / DSD128 / DSD256 DoP");
        kind = Kind::Dsf;
        codec = "DSD";
        bitsPerSample = 24;
        channels = 2;
        dsdBuf.resize(8192);
        return true;
    }

    bool parseDff() {
        bool stereo = false, raw = false;
        uint64_t hz = 0;
        int64_t pos = 16;
        auto readTag = [&](int64_t off, char out[4]) -> bool { return readExact(off, out, 4); };
        auto readU64BE = [&](int64_t off) -> uint64_t {
            uint8_t b[8] = {};
            if (!readExact(off, b, 8)) throw runtime_error("DFF 读取失败");
            return rd64BE(b);
        };
        while (pos <= fileSize - 12) {
            char id[4] = {};
            if (!readTag(pos, id)) break;
            uint64_t len = readU64BE(pos + 4);
            if (len > uint64_t(fileSize - pos - 12)) throw runtime_error("DFF 块长度错误");
            if (memcmp(id, "PROP", 4) == 0 && len >= 4) {
                char sub[4] = {};
                if (readTag(pos + 12, sub) && memcmp(sub, "SND ", 4) == 0) {
                    int64_t k = pos + 16, end = pos + 12 + int64_t(len);
                    while (k <= end - 12) {
                        char cid[4] = {};
                        readTag(k, cid);
                        uint64_t n = readU64BE(k + 4);
                        if (memcmp(cid, "FS  ", 4) == 0 && n >= 4) {
                            uint8_t b[4] = {}; readExact(k + 12, b, 4); hz = rd32BE(b);
                        } else if (memcmp(cid, "CHNL", 4) == 0 && n >= 2) {
                            uint8_t b[2] = {}; readExact(k + 12, b, 2); stereo = (rd16BE(b) == 2);
                        } else if (memcmp(cid, "CMPR", 4) == 0 && n >= 4) {
                            char c[4] = {}; readTag(k + 12, c); raw = (memcmp(c, "DSD ", 4) == 0);
                        }
                        k += 12 + int64_t(n) + int64_t(n & 1);
                    }
                }
            } else if (memcmp(id, "DST ", 4) == 0) {
                throw runtime_error("不支持 DST 压缩 DSD");
            } else if (memcmp(id, "DSD ", 4) == 0) {
                dataOffset = pos + 12;
                totalFrames = int64_t(len / 4);
                break;
            }
            pos += 12 + int64_t(len) + int64_t(len & 1);
        }
        if (!raw || !stereo || totalFrames <= 0) throw runtime_error("仅支持双声道未压缩 DFF");
        if (!validateDsdRate(hz)) throw runtime_error("仅支持 DSD64 / DSD128 / DSD256 DoP");
        kind = Kind::Dff;
        codec = "DSD";
        bitsPerSample = 24;
        channels = 2;
        dsdBlockSize = 0;
        dsdReverseBits = false;
        dsdBuf.resize(8192);
        return true;
    }

    bool parseWav() {
        int64_t pos = 12;
        bool hasFmt = false, hasData = false;
        while (pos <= fileSize - 8) {
            uint8_t hdr[8] = {};
            if (!readExact(pos, hdr, 8)) break;
            uint32_t sz = rd32LE(hdr + 4);
            if (memcmp(hdr, "fmt ", 4) == 0 && sz >= 16) {
                vector<uint8_t> fmt(min<uint32_t>(sz, 64));
                if (!readExact(pos + 8, fmt.data(), fmt.size())) throw runtime_error("WAV fmt 读取失败");
                uint16_t tag = rd16LE(fmt.data());
                channels = rd16LE(fmt.data() + 2);
                sampleRate = rd32LE(fmt.data() + 4);
                bitsPerSample = rd16LE(fmt.data() + 14);
                if (tag == 0xFFFE && fmt.size() >= 40) {
                    tag = rd16LE(fmt.data() + 24); // SubFormat low 16 bits (1=PCM, 3=Float)
                }
                wavFormatTag = tag;
                hasFmt = true;
            } else if (memcmp(hdr, "data", 4) == 0) {
                dataOffset = pos + 8;
                dataBytes = min<int64_t>(sz, fileSize - dataOffset);
                hasData = true;
                break;
            }
            pos += 8 + int64_t(sz) + (sz & 1);
        }
        if (!hasFmt || !hasData) throw runtime_error("无效 WAV 文件");
        if (channels != 2 || sampleRate == 0) throw runtime_error("仅支持双声道 WAV");
        if (wavFormatTag != 1 && wavFormatTag != 3) throw runtime_error("仅支持 PCM / Float WAV");
        if (bitsPerSample != 16 && bitsPerSample != 24 && bitsPerSample != 32)
            throw runtime_error("仅支持 16/24/32-bit WAV");
        bytesPerSample = bitsPerSample / 8;
        totalFrames = dataBytes / int64_t(bytesPerSample * channels);
        kind = Kind::Wav;
        codec = "WAV";
        bigEndian = false;
        return true;
    }

    bool parseAiff() {
        int64_t pos = 12;
        bool hasComm = false, hasSsnd = false;
        while (pos <= fileSize - 8) {
            uint8_t hdr[8] = {};
            if (!readExact(pos, hdr, 8)) break;
            uint32_t sz = rd32BE(hdr + 4);
            if (memcmp(hdr, "COMM", 4) == 0 && sz >= 18) {
                uint8_t comm[26] = {};
                size_t toRead = min<size_t>(sz, sizeof(comm));
                if (!readExact(pos + 8, comm, toRead)) throw runtime_error("AIFF COMM 读取失败");
                channels = rd16BE(comm);
                totalFrames = rd32BE(comm + 2);
                bitsPerSample = rd16BE(comm + 6);
                sampleRate = uint32_t(llround(decodeExtended80(comm + 8)));
                hasComm = true;
            } else if (memcmp(hdr, "SSND", 4) == 0 && sz >= 8) {
                uint8_t ssnd[8] = {};
                if (!readExact(pos + 8, ssnd, 8)) throw runtime_error("AIFF SSND 读取失败");
                uint32_t offset = rd32BE(ssnd);
                dataOffset = pos + 16 + int64_t(offset);
                dataBytes = min<int64_t>(sz - 8 - offset, fileSize - dataOffset);
                hasSsnd = true;
                break;
            }
            pos += 8 + int64_t(sz) + (sz & 1);
        }
        if (!hasComm || !hasSsnd) throw runtime_error("无效 AIFF 文件");
        if (channels != 2 || sampleRate == 0) throw runtime_error("仅支持双声道 AIFF");
        if (bitsPerSample != 16 && bitsPerSample != 24 && bitsPerSample != 32)
            throw runtime_error("仅支持 16/24/32-bit AIFF");
        bytesPerSample = bitsPerSample / 8;
        if (totalFrames <= 0) totalFrames = dataBytes / int64_t(bytesPerSample * channels);
        kind = Kind::Aiff;
        codec = "AIFF";
        bigEndian = true;
        return true;
    }

    bool openMediaFoundation(const wstring &wpath) {
        if (!gMF.ensureLoaded())
            throw runtime_error("Windows Media Foundation 不可用，请提供 WAV/AIFF/DSD 音频");
        HRESULT hr = gMF.pMFCreateSourceReaderFromURL(wpath.c_str(), nullptr, mfReader.put());
        if (FAILED(hr)) throw runtime_error("无法通过 Media Foundation 解码此音频文件");

        // Inspect native format first to preserve exact sample rate & bit depth
        ComPtr<IMFMediaType> nativeType;
        if (SUCCEEDED(mfReader->GetNativeMediaType(DWORD(MF_SOURCE_READER_FIRST_AUDIO_STREAM), 0, nativeType.put()))) {
            UINT32 sr = 0, ch = 0, bps = 0;
            if (SUCCEEDED(nativeType->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &sr)) && sr > 0) sampleRate = sr;
            if (SUCCEEDED(nativeType->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch)) && ch > 0) channels = ch;
            if (SUCCEEDED(nativeType->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bps)) && bps > 0) bitsPerSample = bps;
            GUID sub{};
            if (SUCCEEDED(nativeType->GetGUID(MF_MT_SUBTYPE, &sub))) {
                if (sub == MFAudioFormat_FLAC) codec = "FLAC";
                else if (sub == MFAudioFormat_ALAC) codec = "ALAC";
                else if (sub == MFAudioFormat_AAC) codec = "AAC";
                else if (sub == MFAudioFormat_MP3) codec = "MP3";
                else codec = "PCM";
            }
        }
        if (sampleRate == 0) sampleRate = 44100;
        if (channels != 2) channels = 2;
        if (bitsPerSample == 0) bitsPerSample = 24;
        mfBits = (bitsPerSample <= 16) ? 16 : (bitsPerSample <= 24 ? 24 : 32);

        // Request lossless PCM output at the EXACT native sample rate & bit depth (no resampling!)
        ComPtr<IMFMediaType> outType;
        if (FAILED(gMF.pMFCreateMediaType(outType.put()))) throw runtime_error("无法创建 MF 音频类型");
        outType->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
        outType->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_PCM);
        outType->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, 2);
        outType->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, sampleRate);
        outType->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, mfBits);
        hr = mfReader->SetCurrentMediaType(DWORD(MF_SOURCE_READER_FIRST_AUDIO_STREAM), nullptr, outType.ptr);
        if (FAILED(hr)) {
            // Fallback to 32-bit PCM if 24-bit rejected by MF decoder
            mfBits = 32;
            outType->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 32);
            hr = mfReader->SetCurrentMediaType(DWORD(MF_SOURCE_READER_FIRST_AUDIO_STREAM), nullptr, outType.ptr);
            if (FAILED(hr)) {
                mfBits = 16;
                outType->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
                hr = mfReader->SetCurrentMediaType(DWORD(MF_SOURCE_READER_FIRST_AUDIO_STREAM), nullptr, outType.ptr);
                if (FAILED(hr)) throw runtime_error("无法协商 Media Foundation 无损 PCM 输出");
            }
        }

        ComPtr<IMFMediaType> actualType;
        if (SUCCEEDED(mfReader->GetCurrentMediaType(DWORD(MF_SOURCE_READER_FIRST_AUDIO_STREAM), actualType.put()))) {
            UINT32 sr = 0, bps = 0;
            if (SUCCEEDED(actualType->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &sr)) && sr > 0) sampleRate = sr;
            if (SUCCEEDED(actualType->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bps)) && bps > 0) mfBits = bps;
        }

        PROPVARIANT var;
        PropVariantInit(&var);
        if (SUCCEEDED(mfReader->GetPresentationAttribute(DWORD(MF_SOURCE_READER_MEDIASOURCE), MF_PD_DURATION, &var))) {
            if (var.vt == VT_UI8) {
                double durSec = double(var.uhVal.QuadPart) / 10000000.0;
                totalFrames = int64_t(llround(durSec * sampleRate));
            }
            PropVariantClear(&var);
        }

        kind = Kind::MediaFoundation;
        bitsPerSample = min<uint32_t>(32, max<uint32_t>(16, bitsPerSample));
        return true;
    }

    void seekFrame(int64_t frame) {
        if (totalFrames > 0) frame = clamp<int64_t>(frame, 0, totalFrames);
        else frame = max<int64_t>(0, frame);
        curFrame = frame;
        if (kind == Kind::MediaFoundation && mfReader) {
            mfOverflow.clear();
            mfOverflowPos = 0;
            PROPVARIANT var;
            PropVariantInit(&var);
            var.vt = VT_I8;
            var.hVal.QuadPart = LONGLONG((double(frame) / max<uint32_t>(1, sampleRate)) * 10000000.0);
            static constexpr GUID kGuidNull = {0, 0, 0, {0, 0, 0, 0, 0, 0, 0, 0}};
            mfReader->SetCurrentPosition(kGuidNull, var);
            PropVariantClear(&var);
        }
    }

    // Decode stereo MSB-aligned int32_t PCM frames
    uint32_t decodePcm(int32_t *dst, uint32_t maxFrames) {
        if (kind == Kind::MediaFoundation) return decodeMfPcm(dst, maxFrames);
        if (curFrame >= totalFrames) return 0;
        uint32_t count = uint32_t(min<int64_t>(maxFrames, totalFrames - curFrame));
        size_t frameBytes = size_t(bytesPerSample * channels);
        size_t needBytes = size_t(count) * frameBytes;
        vector<uint8_t> raw(needBytes);
        if (!readExact(dataOffset + curFrame * int64_t(frameBytes), raw.data(), needBytes))
            return 0;

        const uint8_t *p = raw.data();
        for (uint32_t i = 0; i < count * 2; ++i) {
            int32_t v = 0;
            if (wavFormatTag == 3 && bytesPerSample == 4) {
                float f = 0.f;
                memcpy(&f, p, 4);
                f = clamp(f, -1.f, 1.f);
                v = int32_t(llround(double(f) * 2147483647.0));
            } else if (bytesPerSample == 2) {
                int16_t s = bigEndian ? int16_t(rd16BE(p)) : int16_t(rd16LE(p));
                v = int32_t(s) << 16;
            } else if (bytesPerSample == 3) {
                uint32_t u = bigEndian
                    ? ((uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8))
                    : ((uint32_t(p[2]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[0]) << 8));
                v = int32_t(u);
            } else if (bytesPerSample == 4) {
                v = int32_t(bigEndian ? rd32BE(p) : rd32LE(p));
            }
            dst[i] = v;
            p += bytesPerSample;
        }
        curFrame += count;
        return count;
    }

    uint32_t decodeMfPcm(int32_t *dst, uint32_t maxFrames) {
        uint32_t produced = 0;
        while (produced < maxFrames) {
            if (mfOverflowPos < mfOverflow.size()) {
                size_t availFrames = (mfOverflow.size() - mfOverflowPos) / 2;
                uint32_t take = uint32_t(min<size_t>(maxFrames - produced, availFrames));
                memcpy(dst + produced * 2, mfOverflow.data() + mfOverflowPos, size_t(take) * 2 * sizeof(int32_t));
                mfOverflowPos += size_t(take) * 2;
                produced += take;
                curFrame += take;
                if (mfOverflowPos >= mfOverflow.size()) {
                    mfOverflow.clear();
                    mfOverflowPos = 0;
                }
                continue;
            }
            DWORD flags = 0;
            ComPtr<IMFSample> sample;
            HRESULT hr = mfReader->ReadSample(DWORD(MF_SOURCE_READER_FIRST_AUDIO_STREAM), 0, nullptr, &flags, nullptr, sample.put());
            if (FAILED(hr) || (flags & MF_SOURCE_READERF_ENDOFSTREAM)) break;
            if (!sample) continue;
            ComPtr<IMFMediaBuffer> buf;
            if (FAILED(sample->ConvertToContiguousBuffer(buf.put()))) break;
            BYTE *data = nullptr;
            DWORD len = 0;
            if (FAILED(buf->Lock(&data, nullptr, &len))) break;
            uint32_t bps = mfBits / 8;
            size_t totalSamples = len / max<uint32_t>(1, bps);
            mfOverflow.resize(totalSamples);
            const uint8_t *p = data;
            for (size_t i = 0; i < totalSamples; ++i) {
                if (bps == 2) {
                    mfOverflow[i] = int32_t(int16_t(rd16LE(p))) << 16;
                } else if (bps == 3) {
                    mfOverflow[i] = int32_t((uint32_t(p[2]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[0]) << 8));
                } else {
                    mfOverflow[i] = int32_t(rd32LE(p));
                }
                p += bps;
            }
            buf->Unlock();
            mfOverflowPos = 0;
        }
        return produced;
    }

    // Decode 16-bit DSD payload words (stereo) for DoP v1.1
    uint32_t decodeDsd(uint16_t *dst, uint32_t maxFrames) {
        if (curFrame >= totalFrames) return 0;
        uint32_t count = uint32_t(min<int64_t>(maxFrames, totalFrames - curFrame));
        for (uint32_t i = 0; i < count; ++i, ++curFrame) {
            int64_t group = curFrame / 2048;
            if (dsdCachedGroup != group) {
                size_t toRead = dsdBlockSize ? 8192 : size_t(min<int64_t>(8192, (totalFrames - group * 2048) * 4));
                if (!readExact(dataOffset + group * 8192, dsdBuf.data(), toRead)) return i;
                dsdCachedGroup = group;
            }
            for (int ch = 0; ch < 2; ++ch) {
                size_t j = dsdBlockSize ? size_t(ch) * dsdBlockSize + size_t(curFrame % 2048) * 2
                                        : size_t(curFrame % 2048) * 4 + size_t(ch);
                uint8_t a = dsdBuf[j];
                uint8_t b = dsdBuf[j + (dsdBlockSize ? 1 : 2)];
                if (dsdReverseBits) { a = reverseByte(a); b = reverseByte(b); }
                uint16_t word = uint16_t((uint16_t(a) << 8) | b);
                if (dsdTailBits && curFrame == totalFrames - 1) {
                    const uint16_t mask = uint16_t(0xffffu << (16 - dsdTailBits));
                    word = uint16_t((word & mask) | (0x6969u & ~mask));
                }
                *dst++ = word;
            }
        }
        return count;
    }
};

// ---------------------------------------------------------------------------
// WASAPI Device Enumeration
// ---------------------------------------------------------------------------
static string listWasapiDevicesJson() {
    ComPtr<IMMDeviceEnumerator> enumerator;
    if (FAILED(CoCreateInstance(CLSID_MMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                IID_IMMDeviceEnumerator, enumerator.put_void()))) {
        return "{\"devices\":[]}";
    }

    wstring defaultId;
    ComPtr<IMMDevice> defDev;
    if (SUCCEEDED(enumerator->GetDefaultAudioEndpoint(eRender, eMultimedia, defDev.put()))) {
        LPWSTR wid = nullptr;
        if (SUCCEEDED(defDev->GetId(&wid)) && wid) {
            defaultId = wid;
            CoTaskMemFree(wid);
        }
    }

    ComPtr<IMMDeviceCollection> col;
    if (FAILED(enumerator->EnumAudioEndpoints(eRender, DEVICE_STATE_ACTIVE, col.put()))) {
        return "{\"devices\":[]}";
    }

    UINT count = 0;
    col->GetCount(&count);
    ostringstream oss;
    oss << "{\"devices\":[";
    bool first = true;
    for (UINT i = 0; i < count; ++i) {
        ComPtr<IMMDevice> dev;
        if (FAILED(col->Item(i, dev.put()))) continue;
        LPWSTR wid = nullptr;
        if (FAILED(dev->GetId(&wid)) || !wid) continue;
        wstring idW(wid);
        CoTaskMemFree(wid);

        string friendly = "WASAPI Device";
        string iface;
        ComPtr<IPropertyStore> store;
        if (SUCCEEDED(dev->OpenPropertyStore(STGM_READ, store.put()))) {
            PROPVARIANT v;
            PropVariantInit(&v);
            if (SUCCEEDED(store->GetValue(PKEY_Device_FriendlyName, &v)) && v.vt == VT_LPWSTR && v.pwszVal) {
                friendly = wideToUtf8(v.pwszVal);
            }
            PropVariantClear(&v);
            if (SUCCEEDED(store->GetValue(PKEY_DeviceInterface_FriendlyName, &v)) && v.vt == VT_LPWSTR && v.pwszVal) {
                iface = wideToUtf8(v.pwszVal);
            }
            PropVariantClear(&v);
        }

        bool isDef = (!defaultId.empty() && idW == defaultId);
        if (!first) oss << ",";
        first = false;
        oss << "{\"id\":\"" << jsonEscape(wideToUtf8(idW.c_str()))
            << "\",\"name\":\"" << jsonEscape(friendly)
            << "\",\"interface\":\"" << jsonEscape(iface)
            << "\",\"isDefault\":" << (isDef ? "true" : "false")
            << ",\"engine\":\"wasapi\"}";
    }
    oss << "]}";
    return oss.str();
}

// ---------------------------------------------------------------------------
// Hardware / Fixed Volume Controller (IAudioEndpointVolume + Fixed 0 dB opt-in)
// ---------------------------------------------------------------------------
struct WasapiVolume {
    ComPtr<IAudioEndpointVolume> epVol;
    bool fixedVolume = false;
    bool isFixed = false;
    bool muted = false;
    float scalar = 1.0f;
    float db = 0.0f;

    const char *volumeMode() const { return isFixed ? "fixed" : "hardware"; }
    int sliderPosition() const { return isFixed ? 100 : clamp(int(lround(scalar * 100.0f)), 1, 100); }

    void attach(IMMDevice *device, bool allowFixed) {
        epVol.reset();
        fixedVolume = allowFixed;
        isFixed = false;
        if (fixedVolume) {
            isFixed = true;
            scalar = 1.0f;
            db = 0.0f;
            return;
        }
        HRESULT hr = device->Activate(IID_IAudioEndpointVolume, CLSCTX_ALL, nullptr, epVol.put_void());
        if (FAILED(hr) || !epVol) {
            throw runtime_error("DAC 无可验证的硬件音量，请切换系统共享输出，或在外置耳放/功放调低音量后启用 Fixed 0 dB 固定电平模式");
        }
        DWORD hwSupport = 0;
        epVol->QueryHardwareSupport(&hwSupport);
        if (!(hwSupport & ENDPOINT_HARDWARE_SUPPORT_VOLUME)) {
            epVol.reset();
            throw runtime_error("DAC 不支持硬件音量控制，请切换系统共享输出或确认外置音量后启用 Fixed 0 dB 模式");
        }
        float cur = 0.0f;
        if (SUCCEEDED(epVol->GetMasterVolumeLevelScalar(&cur))) scalar = cur;
        float curDb = 0.0f;
        if (SUCCEEDED(epVol->GetMasterVolumeLevel(&curDb))) db = curDb;
    }

    void apply(double value, bool manual) {
        if (!isfinite(value) || value <= 0.0) {
            muted = true;
            emitVol();
            return;
        }
        muted = false;
        if (isFixed || fixedVolume) {
            isFixed = true;
            scalar = 1.0f;
            db = 0.0f;
            emitVol();
            return;
        }
        if (!epVol) {
            throw runtime_error("DAC 无可验证的硬件音量，请启用 Fixed 0 dB 固定电平模式");
        }
        float desired = float(clamp(value, 0.0, 1.0));
        float now = scalar;
        epVol->GetMasterVolumeLevelScalar(&now);
        // Never blast louder on startup; only raise on explicit manual drag
        float target = manual ? desired : min(desired, now);
        if (fabsf(target - now) > 0.0005f) {
            if (FAILED(epVol->SetMasterVolumeLevelScalar(target, nullptr)))
                throw runtime_error("WASAPI 硬件音量设置失败");
        }
        epVol->GetMasterVolumeLevelScalar(&scalar);
        epVol->GetMasterVolumeLevel(&db);
        emitVol();
    }

    void emitVol() const {
        ostringstream oss;
        oss << "{\"muted\":" << (muted ? "true" : "false")
            << ",\"db\":" << (isfinite(db) ? to_string(db) : "null")
            << ",\"position\":" << (muted ? 0 : sliderPosition())
            << ",\"volumeMode\":\"" << volumeMode() << "\""
            << ",\"fixedVolume\":" << (isFixed ? "true" : "false") << "}";
        emitJson(oss.str());
    }
};

// ---------------------------------------------------------------------------
// WASAPI Exclusive Event-Driven Playback Session
// ---------------------------------------------------------------------------
struct WasapiSession {
    static constexpr size_t kCapacity = 131072;

    ComPtr<IMMDevice> device;
    ComPtr<IAudioClient> audioClient;
    ComPtr<IAudioRenderClient> renderClient;
    HANDLE hEvent = nullptr;
    UINT32 bufferFrames = 0;
    WAVEFORMATEXTENSIBLE activeFmt{};
    string activeDeviceId;

    WasapiVolume volume;
    unique_ptr<AudioTrackDecoder> decoder;

    vector<int32_t> intRing = vector<int32_t>(kCapacity * 2);
    vector<uint16_t> dopRing = vector<uint16_t>(kCapacity * 2);

    atomic<uint64_t> written{0}, played{0};
    atomic<bool> paused{false}, draining{false}, quiet{false};
    atomic<bool> stopThreads{false}, running{false}, eof{false};
    atomic<bool> isDsdMode{false};
    atomic<uint32_t> activeRate{44100};
    atomic<int64_t> activeLength{0};
    atomic<int64_t> activeBase{0};
    atomic<int64_t> activeTrackOrigin{0};
    atomic<uint64_t> gaplessBoundary{0};

    // Queued next track for sample-exact gapless ring buffer handoff
    struct NextSpec {
        string path;
        uint64_t trackId = 0;
        uint32_t rawRate = 0, rawBits = 0, rawCh = 2;
        bool valid = false;
    };
    mutex mtx;
    condition_variable cv;
    NextSpec queuedNext{};
    uint64_t pendingNextTrackId = 0;
    int64_t pendingNextLength = 0;
    uint32_t pendingNextBits = 24;
    string pendingNextCodec;
    atomic<bool> parkDecode{false}, decodeParked{false};
    condition_variable parkCv;
    atomic<bool> decodeFailed{false};
    string decodeErr;

    float fadeGain = 0.0f;
    bool dopOdd = false;

    thread renderThread;
    thread decodeThread;

    ~WasapiSession() { stopPlayback(); }

    static WAVEFORMATEXTENSIBLE makeFormat(uint32_t rate, uint16_t containerBits, uint16_t validBits) {
        WAVEFORMATEXTENSIBLE wf{};
        wf.Format.wFormatTag = WAVE_FORMAT_EXTENSIBLE;
        wf.Format.nChannels = 2;
        wf.Format.nSamplesPerSec = rate;
        wf.Format.wBitsPerSample = containerBits;
        wf.Format.nBlockAlign = uint16_t(2 * (containerBits / 8));
        wf.Format.nAvgBytesPerSec = rate * wf.Format.nBlockAlign;
        wf.Format.cbSize = sizeof(WAVEFORMATEXTENSIBLE) - sizeof(WAVEFORMATEX);
        wf.Samples.wValidBitsPerSample = validBits;
        wf.dwChannelMask = SPEAKER_FRONT_LEFT | SPEAKER_FRONT_RIGHT;
        wf.SubFormat = KSDATAFORMAT_SUBTYPE_PCM;
        return wf;
    }

    bool negotiateExclusiveFormat(IAudioClient *client, uint32_t rate, uint32_t srcBits, bool isDsd,
                                  WAVEFORMATEXTENSIBLE &chosen) {
        vector<pair<uint16_t, uint16_t>> candidates;
        if (isDsd) {
            // DoP v1.1 requires 24-bit (packed or 24-in-32 container) or 32-bit PCM carrier
            candidates = {{24, 24}, {32, 24}, {32, 32}};
        } else if (srcBits <= 16) {
            candidates = {{16, 16}, {24, 24}, {32, 24}, {32, 32}};
        } else if (srcBits <= 24) {
            candidates = {{24, 24}, {32, 24}, {32, 32}};
        } else {
            candidates = {{32, 32}, {32, 24}};
        }
        for (auto [contBits, valBits] : candidates) {
            WAVEFORMATEXTENSIBLE wf = makeFormat(rate, contBits, valBits);
            HRESULT hr = client->IsFormatSupported(AUDCLNT_SHAREMODE_EXCLUSIVE, &wf.Format, nullptr);
            if (hr == S_OK) {
                chosen = wf;
                return true;
            }
        }
        return false;
    }

    void initAudioClient(IMMDevice *dev, const WAVEFORMATEXTENSIBLE &wf) {
        audioClient.reset();
        renderClient.reset();
        if (hEvent) { CloseHandle(hEvent); hEvent = nullptr; }

        HRESULT hr = dev->Activate(IID_IAudioClient, CLSCTX_ALL, nullptr, audioClient.put_void());
        if (FAILED(hr)) throw runtime_error("无法激活 WASAPI 音频客户端");

        REFERENCE_TIME defPeriod = 0, minPeriod = 0;
        audioClient->GetDevicePeriod(&defPeriod, &minPeriod);
        REFERENCE_TIME period = max<REFERENCE_TIME>(defPeriod, 100000); // >= 10 ms for glitch-free Hi-Res

        hr = audioClient->Initialize(
            AUDCLNT_SHAREMODE_EXCLUSIVE,
            AUDCLNT_STREAMFLAGS_EVENTCALLBACK,
            period,
            period,
            &wf.Format,
            nullptr);

        // Classic WASAPI Exclusive alignment fix (XMOS / Amanero / Thesycon USB Audio 2.0 drivers)
        if (hr == AUDCLNT_E_BUFFER_SIZE_NOT_ALIGNED) {
            UINT32 alignedFrames = 0;
            if (FAILED(audioClient->GetBufferSize(&alignedFrames)) || alignedFrames == 0)
                throw runtime_error("WASAPI 缓冲区对齐查询失败");
            REFERENCE_TIME alignedPeriod = REFERENCE_TIME(
                (10000.0 * 1000.0 / double(wf.Format.nSamplesPerSec) * double(alignedFrames)) + 0.5);
            audioClient.reset();
            if (FAILED(dev->Activate(IID_IAudioClient, CLSCTX_ALL, nullptr, audioClient.put_void())))
                throw runtime_error("WASAPI 重新激活失败");
            hr = audioClient->Initialize(
                AUDCLNT_SHAREMODE_EXCLUSIVE,
                AUDCLNT_STREAMFLAGS_EVENTCALLBACK,
                alignedPeriod,
                alignedPeriod,
                &wf.Format,
                nullptr);
        }

        if (hr == AUDCLNT_E_DEVICE_IN_USE)
            throw runtime_error("DAC 正被其他程序独占，请关闭后重试");
        if (hr == AUDCLNT_E_UNSUPPORTED_FORMAT)
            throw runtime_error("DAC 不支持此原采样率或位深（WASAPI 独占）");
        if (FAILED(hr))
            throw runtime_error("WASAPI 独占初始化失败");

        if (FAILED(audioClient->GetBufferSize(&bufferFrames)) || bufferFrames == 0)
            throw runtime_error("无法获取 WASAPI 缓冲大小");

        hEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!hEvent || FAILED(audioClient->SetEventHandle(hEvent)))
            throw runtime_error("无法绑定 WASAPI 事件回调句柄");

        if (FAILED(audioClient->GetService(IID_IAudioRenderClient, renderClient.put_void())))
            throw runtime_error("无法获取 WASAPI 渲染接口");

        activeFmt = wf;
    }

    void openDeviceById(const string &deviceId) {
        ComPtr<IMMDeviceEnumerator> enumerator;
        if (FAILED(CoCreateInstance(CLSID_MMDeviceEnumerator, nullptr, CLSCTX_ALL,
                                    IID_IMMDeviceEnumerator, enumerator.put_void())))
            throw runtime_error("无法初始化 WASAPI 设备枚举器");
        device.reset();
        if (deviceId.empty()) {
            if (FAILED(enumerator->GetDefaultAudioEndpoint(eRender, eMultimedia, device.put())))
                throw runtime_error("未找到默认 WASAPI 输出设备");
        } else {
            wstring wid = utf8ToWide(deviceId);
            if (FAILED(enumerator->GetDevice(wid.c_str(), device.put())))
                throw runtime_error("指定的 USB DAC / WASAPI 设备未连接");
        }
        activeDeviceId = deviceId;
    }

    static inline void writePcmSample(uint8_t *dst, int32_t v, uint16_t containerBits) {
        if (containerBits == 16) {
            int16_t s16 = int16_t(v >> 16);
            dst[0] = uint8_t(s16 & 0xff);
            dst[1] = uint8_t((s16 >> 8) & 0xff);
        } else if (containerBits == 24) {
            uint32_t u = uint32_t(v);
            dst[0] = uint8_t((u >> 8) & 0xff);
            dst[1] = uint8_t((u >> 16) & 0xff);
            dst[2] = uint8_t((u >> 24) & 0xff);
        } else {
            // 32-bit container (24-in-32 MSB-aligned OR full 32-bit)
            uint32_t u = uint32_t(v);
            dst[0] = uint8_t(u & 0xff);
            dst[1] = uint8_t((u >> 8) & 0xff);
            dst[2] = uint8_t((u >> 16) & 0xff);
            dst[3] = uint8_t((u >> 24) & 0xff);
        }
    }

    static inline void writeDopSample(uint8_t *dst, uint16_t bits, uint8_t marker, uint16_t containerBits) {
        uint8_t lo = uint8_t(bits & 0xff);
        uint8_t hi = uint8_t((bits >> 8) & 0xff);
        if (containerBits == 24) {
            dst[0] = lo; dst[1] = hi; dst[2] = marker;
        } else {
            // 24-in-32 / 32-bit container: DoP occupies MSBs [0x00, lo, hi, marker]
            dst[0] = 0; dst[1] = lo; dst[2] = hi; dst[3] = marker;
        }
    }

    void renderLoop() {
        DWORD taskIdx = 0;
        HANDLE hTask = AvSetMmThreadCharacteristicsW(L"Pro Audio", &taskIdx);

        // Pre-fill initial buffer with silence before starting WASAPI stream
        BYTE *initBuf = nullptr;
        if (SUCCEEDED(renderClient->GetBuffer(bufferFrames, &initBuf)) && initBuf) {
            memset(initBuf, 0, size_t(bufferFrames) * activeFmt.Format.nBlockAlign);
            renderClient->ReleaseBuffer(bufferFrames, AUDCLNT_BUFFERFLAGS_SILENT);
        }
        audioClient->Start();

        const uint16_t contBits = activeFmt.Format.wBitsPerSample;
        const size_t bytesPerCh = contBits / 8;

        while (!stopThreads.load(memory_order_acquire)) {
            DWORD waitRes = WaitForSingleObject(hEvent, 200);
            if (stopThreads.load(memory_order_acquire)) break;
            if (waitRes != WAIT_OBJECT_0) continue;

            BYTE *outData = nullptr;
            HRESULT hr = renderClient->GetBuffer(bufferFrames, &outData);
            if (FAILED(hr) || !outData) continue;

            const size_t frames = bufferFrames;
            const uint64_t pos = played.load(memory_order_relaxed);
            const uint64_t wr = written.load(memory_order_acquire);
            const uint64_t availTotal = wr >= pos ? (wr - pos) : 0;

            if (isDsdMode.load(memory_order_acquire)) {
                const bool blocked = paused.load(memory_order_relaxed) || draining.load(memory_order_relaxed);
                const size_t avail = blocked ? 0 : min<uint64_t>(frames, availTotal);
                if (draining.load(memory_order_relaxed)) quiet.store(true, memory_order_release);
                const bool muted = volume.muted;
                uint8_t *dst = outData;
                for (size_t i = 0; i < frames; ++i) {
                    uint8_t marker = dopOdd ? 0xfa : 0x05;
                    dopOdd = !dopOdd;
                    for (size_t c = 0; c < 2; ++c) {
                        uint16_t bits = (!muted && i < avail)
                            ? dopRing[2 * ((pos + i) % kCapacity) + c]
                            : 0x6969;
                        writeDopSample(dst, bits, marker, contBits);
                        dst += bytesPerCh;
                    }
                }
                played.store(pos + avail, memory_order_release);
            } else {
                memset(outData, 0, frames * activeFmt.Format.nBlockAlign);
                const size_t count = min<size_t>(frames, availTotal);
                const bool fadeOut = paused.load(memory_order_relaxed) || draining.load(memory_order_relaxed);
                const bool muted = volume.muted;
                const double curRate = max<double>(8000.0, activeRate.load(memory_order_relaxed));
                const float step = 1.0f / float(curRate * 0.005);
                const int64_t trackLen = activeLength.load(memory_order_acquire);
                const int64_t trackBase = activeBase.load(memory_order_acquire);
                const int64_t trackOrig = activeTrackOrigin.load(memory_order_acquire);
                const bool gaplessArmed = gaplessBoundary.load(memory_order_acquire) != 0;

                uint8_t *dst = outData;
                size_t i = 0;
                for (; i < count; ++i) {
                    if (fadeOut && fadeGain <= 0.0f) break;
                    fadeGain = clamp(fadeGain + (fadeOut ? -step : step), 0.0f, 1.0f);
                    float tailGain = 1.0f;
                    if (trackLen > 0 && !gaplessArmed) {
                        int64_t rem = max<int64_t>(0, trackLen - trackBase - (int64_t(pos) - trackOrig) - int64_t(i));
                        tailGain = min(1.0f, float(rem) * step);
                    }
                    float g = muted ? 0.0f : min(fadeGain, tailGain);
                    size_t idx = 2 * ((pos + i) % kCapacity);
                    for (size_t c = 0; c < 2; ++c) {
                        int32_t v = intRing[idx + c];
                        if (g <= 0.0f) v = 0;
                        else if (g < 1.0f) v = int32_t(llround(double(v) * double(g)));
                        writePcmSample(dst, v, contBits);
                        dst += bytesPerCh;
                    }
                }
                if (i < frames) fadeGain = 0.0f;
                if (draining.load(memory_order_relaxed) && fadeGain <= 0.0f) quiet.store(true, memory_order_release);
                played.store(pos + i, memory_order_release);
            }

            renderClient->ReleaseBuffer(bufferFrames, 0);
        }

        audioClient->Stop();
        if (hTask) AvRevertMmThreadCharacteristics(hTask);
    }

    bool tryGaplessHandoff() {
        uint64_t boundary = written.load(memory_order_acquire);
        if (boundary == 0) return false;
        NextSpec spec;
        {
            unique_lock<mutex> lk(mtx);
            if (!queuedNext.valid || gaplessBoundary.load(memory_order_acquire) != 0) return false;
            spec = queuedNext;
            queuedNext.valid = false;
        }
        try {
            auto nextDec = make_unique<AudioTrackDecoder>();
            nextDec->open(spec.path, spec.rawRate, spec.rawBits, spec.rawCh);
            bool nextDsd = nextDec->dsdMultiple != 0;
            bool curDsd = isDsdMode.load(memory_order_acquire);
            if (nextDec->sampleRate == activeRate.load() && nextDsd == curDsd &&
                nextDec->bitsPerSample <= activeFmt.Samples.wValidBitsPerSample) {
                {
                    unique_lock<mutex> lk(mtx);
                    pendingNextTrackId = spec.trackId;
                    pendingNextLength = nextDec->totalFrames;
                    pendingNextBits = nextDec->bitsPerSample;
                    pendingNextCodec = nextDec->codec;
                }
                decoder = std::move(nextDec);
                gaplessBoundary.store(boundary, memory_order_release);
                eof.store(false, memory_order_release);
                return true;
            }
        } catch (...) {}
        return false;
    }

    void decodeLoop() {
        while (!stopThreads.load(memory_order_acquire)) {
            {
                unique_lock<mutex> lk(mtx);
                if (parkDecode.load()) {
                    decodeParked = true;
                    parkCv.notify_all();
                    cv.wait(lk, [&] { return !parkDecode.load() || stopThreads.load(); });
                    decodeParked = false;
                    if (stopThreads.load()) return;
                    continue;
                }
            }
            if (eof.load(memory_order_acquire)) {
                if (tryGaplessHandoff()) continue;
                unique_lock<mutex> lk(mtx);
                cv.wait_for(lk, chrono::milliseconds(15));
                continue;
            }
            uint64_t w = written.load(memory_order_relaxed);
            uint64_t p = played.load(memory_order_acquire);
            size_t offset = size_t(w % kCapacity);
            uint64_t freeFrames = kCapacity - (w - p);
            uint32_t count = uint32_t(min<uint64_t>(kCapacity - offset, freeFrames));
            if (count < 4096 && offset + count < kCapacity) {
                unique_lock<mutex> lk(mtx);
                cv.wait_for(lk, chrono::milliseconds(8));
                continue;
            }
            if (count == 0) {
                unique_lock<mutex> lk(mtx);
                cv.wait_for(lk, chrono::milliseconds(5));
                continue;
            }
            count = min<uint32_t>(count, 16384);
            try {
                uint32_t got = isDsdMode.load(memory_order_acquire)
                    ? decoder->decodeDsd(dopRing.data() + offset * 2, count)
                    : decoder->decodePcm(intRing.data() + offset * 2, count);
                if (got == 0) eof.store(true, memory_order_release);
                else written.store(w + got, memory_order_release);
            } catch (const exception &e) {
                unique_lock<mutex> lk(mtx);
                decodeErr = e.what();
                decodeFailed = true;
                return;
            }
        }
    }

    void stopPlayback() {
        if (running.load()) {
            draining.store(true, memory_order_release);
            for (int i = 0; i < 30 && !quiet.load(); ++i) Sleep(1);
            stopThreads.store(true, memory_order_release);
            cv.notify_all();
            if (hEvent) SetEvent(hEvent);
            if (decodeThread.joinable()) decodeThread.join();
            if (renderThread.joinable()) renderThread.join();
            running.store(false);
        }
        renderClient.reset();
        audioClient.reset();
        if (hEvent) { CloseHandle(hEvent); hEvent = nullptr; }
        decoder.reset();
        gaplessBoundary.store(0);
    }

    void startPlay(const string &deviceId, const string &filePath, double posSec, double vol,
                   bool startPaused, bool allowFixed, uint32_t rawRate, uint32_t rawBits, uint32_t rawCh) {
        stopPlayback();
        openDeviceById(deviceId);
        volume.attach(device.ptr, allowFixed);

        auto dec = make_unique<AudioTrackDecoder>();
        dec->open(filePath, rawRate, rawBits, rawCh);
        bool dsdNow = dec->dsdMultiple != 0;

        ComPtr<IAudioClient> probeClient;
        if (FAILED(device->Activate(IID_IAudioClient, CLSCTX_ALL, nullptr, probeClient.put_void())))
            throw runtime_error("无法打开 WASAPI 音频客户端");
        WAVEFORMATEXTENSIBLE chosen{};
        if (!negotiateExclusiveFormat(probeClient.ptr, dec->sampleRate, dec->bitsPerSample, dsdNow, chosen))
            throw runtime_error("DAC 不支持该原采样率或位深（WASAPI 独占）");
        probeClient.reset();

        initAudioClient(device.ptr, chosen);

        decoder = std::move(dec);
        isDsdMode.store(dsdNow, memory_order_release);
        activeRate.store(decoder->sampleRate, memory_order_release);
        activeLength.store(decoder->totalFrames, memory_order_release);
        activeTrackOrigin.store(0, memory_order_release);
        gaplessBoundary.store(0, memory_order_release);
        played.store(0);
        written.store(0);
        eof.store(false);
        draining.store(false);
        quiet.store(false);
        fadeGain = 0.0f;
        dopOdd = false;
        decodeFailed.store(false);
        stopThreads.store(false);
        paused.store(startPaused);

        if (posSec > 0.0) {
            int64_t f = int64_t(posSec * double(decoder->sampleRate));
            decoder->seekFrame(f);
            activeBase.store(decoder->curFrame, memory_order_release);
        } else {
            activeBase.store(0, memory_order_release);
        }

        volume.apply(vol, false);

        // Emit track metadata + hardware parameters
        double dur = decoder->totalFrames > 0 ? double(decoder->totalFrames) / double(decoder->sampleRate) : 0.0;
        {
            ostringstream oss;
            oss << "{\"duration\":" << dur
                << ",\"bits\":" << decoder->bitsPerSample
                << ",\"codec\":\"" << jsonEscape(decoder->codec) << "\""
                << ",\"rate\":" << chosen.Format.nSamplesPerSec
                << ",\"source\":" << decoder->sampleRate
                << ",\"dop\":" << decoder->dsdMultiple
                << ",\"dsdBaseRate\":" << decoder->dsdBaseRate
                << ",\"hardwareBits\":" << chosen.Samples.wValidBitsPerSample
                << ",\"containerBits\":" << chosen.Format.wBitsPerSample
                << ",\"volumeMode\":\"" << volume.volumeMode() << "\""
                << ",\"fixedVolume\":" << (volume.isFixed ? "true" : "false")
                << ",\"owner\":" << GetCurrentProcessId() << "}";
            emitJson(oss.str());
        }

        running.store(true);
        decodeThread = thread([this] { decodeLoop(); });
        // Pre-fill a small slice before kicking off WASAPI event render thread
        for (int i = 0; i < 40 && written.load() < 4096 && !eof.load() && !decodeFailed.load(); ++i) Sleep(5);
        renderThread = thread([this] { renderLoop(); });
    }

    void seek(double seconds, uint64_t serial) {
        if (!running.load() || !decoder || !isfinite(seconds)) return;
        {
            unique_lock<mutex> lk(mtx);
            parkDecode = true;
            cv.notify_all();
            parkCv.wait(lk, [&] { return decodeParked.load() || stopThreads.load(); });
        }
        draining.store(true);
        for (int i = 0; i < 20 && !quiet.load(); ++i) Sleep(1);
        int64_t targetFrame = int64_t(max(0.0, seconds) * double(activeRate.load()));
        decoder->seekFrame(targetFrame);
        activeBase.store(decoder->curFrame, memory_order_release);
        activeTrackOrigin.store(0, memory_order_release);
        gaplessBoundary.store(0, memory_order_release);
        played.store(0);
        written.store(0);
        eof.store(false);
        draining.store(false);
        quiet.store(false);
        fadeGain = 0.0f;
        {
            unique_lock<mutex> lk(mtx);
            parkDecode = false;
        }
        cv.notify_all();
        double t = double(activeBase.load()) / max<double>(1.0, activeRate.load());
        ostringstream oss;
        oss << "{\"time\":" << t << ",\"seeked\":true,\"serial\":" << serial << "}";
        emitJson(oss.str());
    }

    void pollTick() {
        if (!running.load()) return;
        if (decodeFailed.load()) {
            string msg;
            { unique_lock<mutex> lk(mtx); msg = decodeErr; }
            stopPlayback();
            emitError(msg.empty() ? "解码失败" : msg);
            return;
        }
        uint64_t gb = gaplessBoundary.load(memory_order_acquire);
        if (gb != 0 && played.load(memory_order_acquire) >= gb) {
            uint64_t tid = 0;
            int64_t nlen = 0;
            uint32_t nbits = 24;
            string ncodec;
            {
                unique_lock<mutex> lk(mtx);
                tid = pendingNextTrackId;
                nlen = pendingNextLength;
                nbits = pendingNextBits;
                ncodec = pendingNextCodec;
            }
            activeTrackOrigin.store(int64_t(gb), memory_order_release);
            activeBase.store(0, memory_order_release);
            activeLength.store(nlen, memory_order_release);
            gaplessBoundary.store(0, memory_order_release);
            double dur = nlen > 0 ? double(nlen) / max<double>(1.0, activeRate.load()) : 0.0;
            ostringstream oss;
            oss << "{\"gaplessSwitched\":true,\"trackId\":" << tid
                << ",\"duration\":" << dur
                << ",\"bits\":" << nbits
                << ",\"codec\":\"" << jsonEscape(ncodec) << "\""
                << ",\"rate\":" << activeFmt.Format.nSamplesPerSec
                << ",\"source\":" << activeRate.load()
                << ",\"dop\":" << (isDsdMode.load() && decoder ? decoder->dsdMultiple : 0)
                << ",\"hardwareBits\":" << activeFmt.Samples.wValidBitsPerSample
                << ",\"volumeMode\":\"" << volume.volumeMode() << "\""
                << ",\"fixedVolume\":" << (volume.isFixed ? "true" : "false")
                << ",\"owner\":" << GetCurrentProcessId() << "}";
            emitJson(oss.str());
        }

        int64_t frame = activeBase.load() + (int64_t(played.load()) - activeTrackOrigin.load());
        double curTime = max(0.0, double(frame) / max<double>(1.0, activeRate.load()));
        ostringstream oss;
        oss << "{\"time\":" << curTime << "}";
        emitJson(oss.str());

        if (eof.load(memory_order_acquire) && played.load(memory_order_acquire) >= written.load(memory_order_acquire)) {
            Sleep(80);
            stopPlayback();
            emitJson("{\"ended\":true}");
        }
    }
};

// ---------------------------------------------------------------------------
// Entry Point: CLI --devices / default discovery, or --daemon JSON-lines IPC
// ---------------------------------------------------------------------------
int main(int argc, char **argv) {
    if (FAILED(CoInitializeEx(nullptr, COINIT_MULTITHREADED))) {
        emitError("COM 初始化失败");
        return 1;
    }

    bool daemonMode = false;
    for (int i = 1; i < argc; ++i) {
        if (strcmp(argv[i], "--daemon") == 0) daemonMode = true;
    }

    if (!daemonMode) {
        emitJson(listWasapiDevicesJson());
        CoUninitialize();
        return 0;
    }

    WasapiSession session;
    mutex cmdMtx;
    vector<string> cmdQueue;
    atomic<bool> stdinClosed{false};

    // Dedicated stdin reader thread so timer/progress ticks never block command processing
    thread stdinThread([&] {
        string line;
        while (getline(cin, line)) {
            if (!line.empty() && line.back() == '\r') line.pop_back();
            if (line.empty()) continue;
            lock_guard<mutex> lk(cmdMtx);
            cmdQueue.push_back(std::move(line));
        }
        stdinClosed.store(true, memory_order_release);
    });

    int tick = 0;
    bool quit = false;
    while (!quit) {
        vector<string> batch;
        {
            lock_guard<mutex> lk(cmdMtx);
            batch.swap(cmdQueue);
        }
        for (const string &line : batch) {
            try {
                string cmd;
                if (!jsonGetString(line, "cmd", cmd)) {
                    // Also accept plain-text commands mirroring mac-usb.mm
                    if (line == "stop") cmd = "stop";
                    else if (line == "pause") cmd = "pause";
                    else if (line == "resume") cmd = "resume";
                    else if (line == "quit") cmd = "quit";
                    else if (line == "devices") cmd = "devices";
                }
                if (cmd == "devices") {
                    emitJson(listWasapiDevicesJson());
                } else if (cmd == "quit") {
                    quit = true;
                    break;
                } else if (cmd == "stop") {
                    session.stopPlayback();
                } else if (cmd == "pause") {
                    session.paused.store(true, memory_order_release);
                } else if (cmd == "resume") {
                    session.paused.store(false, memory_order_release);
                } else if (cmd == "mute") {
                    session.volume.apply(0.0, true);
                } else if (cmd == "fixed_volume") {
                    bool en = false;
                    if (jsonGetBool(line, "enabled", en)) session.volume.fixedVolume = en;
                } else if (cmd == "volume" || cmd == "restore") {
                    double val = 1.0;
                    bool manual = (cmd == "volume");
                    jsonGetNumber(line, "value", val);
                    jsonGetBool(line, "manual", manual);
                    session.volume.apply(val, manual);
                } else if (cmd == "seek") {
                    double sec = 0;
                    double ser = 0;
                    if (jsonGetNumber(line, "seconds", sec)) {
                        jsonGetNumber(line, "serial", ser);
                        session.seek(sec, uint64_t(ser));
                    }
                } else if (cmd == "queue_next") {
                    string p;
                    double tid = 0, rr = 0, rb = 0, rc = 2;
                    if (jsonGetString(line, "path", p) && !p.empty()) {
                        jsonGetNumber(line, "trackId", tid);
                        jsonGetNumber(line, "rate", rr);
                        jsonGetNumber(line, "bits", rb);
                        jsonGetNumber(line, "channels", rc);
                        unique_lock<mutex> lk(session.mtx);
                        session.queuedNext = {p, uint64_t(tid), uint32_t(rr), uint32_t(rb), uint32_t(rc), true};
                        session.cv.notify_all();
                    }
                } else if (cmd == "play") {
                    string devId, p;
                    double pos = 0, vol = 1.0, rr = 0, rb = 0, rc = 2;
                    bool stPaused = false, allowFixed = false;
                    jsonGetString(line, "deviceId", devId);
                    jsonGetString(line, "path", p);
                    jsonGetNumber(line, "position", pos);
                    jsonGetNumber(line, "volume", vol);
                    jsonGetBool(line, "paused", stPaused);
                    jsonGetBool(line, "fixedVolume", allowFixed);
                    jsonGetNumber(line, "rate", rr);
                    jsonGetNumber(line, "bits", rb);
                    jsonGetNumber(line, "channels", rc);
                    session.startPlay(devId, p, pos, vol, stPaused, allowFixed,
                                      uint32_t(rr), uint32_t(rb), uint32_t(rc));
                }
            } catch (const exception &e) {
                emitError(e.what());
            }
        }

        if (stdinClosed.load(memory_order_acquire) && cmdQueue.empty()) break;
        if (++tick % 10 == 0) session.pollTick();
        Sleep(10);
    }

    session.stopPlayback();
    if (stdinThread.joinable()) stdinThread.detach();
    CoUninitialize();
    return 0;
}
