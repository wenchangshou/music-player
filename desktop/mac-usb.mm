// A single playback session. Only the audio callback consumes the PCM ring.
// Decoding, hardware configuration and IPC stay off the realtime thread.
#import <Foundation/Foundation.h>
#import <CoreAudio/CoreAudio.h>
#import <AudioToolbox/AudioToolbox.h>
#include <atomic>
#include <vector>
#include <algorithm>
#include <fcntl.h>
#include <unistd.h>
#include <string>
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
void sendState(NSDictionary *info) {
    NSData *data = [NSJSONSerialization dataWithJSONObject:info options:0 error:nil];
    fwrite(data.bytes,1,data.length,stdout);
    puts("");
    fflush(stdout);
}
void check(OSStatus err) { if (err) throw "设备或音频格式不可用"; }
template<class T> T get(ID id, UInt32 key) {
    AudioObjectPropertyAddress a{key,globalScope,0};
    T value{}; UInt32 n=sizeof(value);
    check(AudioObjectGetPropertyData(id,&a,0,nullptr,&n,&value));
    return value;
}
template<class T> vector<T> listProp(ID id,UInt32 key,UInt32 scope=globalScope) {
    AudioObjectPropertyAddress a{key,scope,0};
    UInt32 n=0;
    check(AudioObjectGetPropertyDataSize(id,&a,0,nullptr,&n));
    vector<T> v(n/sizeof(T));
    if(n) check(AudioObjectGetPropertyData(id,&a,0,nullptr,&n,v.data()));
    v.resize(n/sizeof(T));
    return v;
}
template<class T> void setProp(ID id,UInt32 key,T value) {
    AudioObjectPropertyAddress a{key,globalScope,0};
    check(AudioObjectSetPropertyData(id,&a,0,nullptr,sizeof(value),&value));
}
NSArray *devices() {
    NSMutableArray *items=[NSMutableArray array];
    for(ID id:listProp<ID>(kAudioObjectSystemObject,kAudioHardwarePropertyDevices)) {
        try {
            if(get<UInt32>(id,kAudioDevicePropertyTransportType)!=kAudioDeviceTransportTypeUSB ||
               listProp<ID>(id,kAudioDevicePropertyStreams,output).empty()) continue;
            NSString *uid=CFBridgingRelease(get<CFStringRef>(id,kAudioDevicePropertyDeviceUID));
            NSString *name=CFBridgingRelease(get<CFStringRef>(id,kAudioObjectPropertyName));
            if(uid && name) [items addObject:@{@"id":uid,@"name":name,@"device":@(id)}];
        } catch(const char*) {}
    }
    return items;
}

#include "mac-bridge.hpp"
#include "mac-volume.hpp"
struct Session {
    HardwareVolume volume;
    void setVolume(double value,bool manual=false) {
        volume.rising=false;
        if(value>0 && isfinite(value)) {
            volume.apply(dev,value,manual);
            mute=false;
        } else mute=true;
        sendState(@{@"muted":@(mute.load()),@"db":(isfinite(volume.level)?(id)@(volume.level):[NSNull null]),
                    @"position":@(mute.load()?0:volume.sliderPosition()),@"adjusting":@(volume.rising)});
    }
    ID dev=0,stream=0;
    Format original{}, chosen{}, client{};
    ExtAudioFileRef file=nullptr;
    AudioFileID audio=nullptr;
    Source source;
    DSD dsd;
    vector<uint16_t> payload=vector<uint16_t>(capacity*2);
    bool odd=false;
    size_t lead=0;
    float gain=0;
    atomic<bool> draining{false},quiet{false};
    void drain() {
        if(!started) return;
        draining=true;
        for(int i=0;i<35 && !quiet;i++) usleep(1000);
        usleep(12000);
    }
    AudioDeviceIOProcID io=nullptr;
    bool owns=false,changed=false,started=false;
    static constexpr size_t capacity=131072;
    vector<float> samples=vector<float>(capacity*2);
    atomic<uint64_t> written{0},played{0};
    atomic<bool> paused{false},mute{false},bad{false};
    double rate=0;
    SInt64 length=0,base=0;
    bool eof=false;
    static OSStatus render(ID,const AudioTimeStamp*,const AudioBufferList*,const AudioTimeStamp*,
                           AudioBufferList *out,const AudioTimeStamp*,void *ctx) {
        auto &s=*static_cast<Session*>(ctx);
        for(UInt32 i=0;i<out->mNumberBuffers;i++) {
            auto &b=out->mBuffers[i];
            if(b.mData) memset(b.mData,0,b.mDataByteSize);
        }
        if(out->mNumberBuffers!=1 || out->mBuffers[0].mNumberChannels!=2 || !out->mBuffers[0].mData) {
            s.bad=true; return 0;
        }
        if(s.bad) return 0;
        if(s.dsd.multiple) {
            auto &buf=out->mBuffers[0];
            auto pos=s.played.load();
            const size_t frames=buf.mDataByteSize/6;
            const size_t available=(s.paused || s.draining || s.lead)?0:min<uint64_t>(frames,s.written.load()-pos);
            s.lead-=min(s.lead,frames);
            if(s.draining) s.quiet=true;
            const bool muted=s.mute;
            auto *bytes=(UInt8*)buf.mData;
            for(size_t i=0;i<frames;i++) {
                UInt8 marker=s.odd?0xfa:0x05;
                s.odd=!s.odd;
                for(size_t c=0;c<2;c++) {
                    uint16_t bits=(!muted && i<available)?s.payload[2*((pos+i)%capacity)+c]:0x6969;
                    *bytes++=bits&255; *bytes++=bits>>8; *bytes++=marker;
                }
            }
            s.played=pos+available;
            return 0;
        }
        // Only the first/last 5 ms of a PCM transition are attenuated.
        auto &b=out->mBuffers[0];
        uint64_t pos=s.played.load();
        size_t count=min<size_t>(b.mDataByteSize/8,s.written.load()-pos);
        const bool fadeOut=s.paused || s.draining;
        const float step=1.f/float(s.rate*0.005);
        auto *outPCM=static_cast<float*>(b.mData);
        size_t i=0;
        for(;i<count;i++) {
            if(fadeOut && s.gain<=0) break;
            s.gain=clamp(s.gain+(fadeOut?-step:step),0.f,1.f);
            auto index=2*((pos+i)%capacity);
            float gain=s.mute?0.f:min(s.gain,float(s.length-s.base-pos-i)*step);
            outPCM[2*i]=s.samples[index]*gain;
            outPCM[2*i+1]=s.samples[index+1]*gain;
        }
        if(i<b.mDataByteSize/8) s.gain=0;
        if(s.draining && !s.gain) s.quiet=true;
        count=i;
        s.played=pos+count;
        return 0;
    }
    static OSStatus invalidate(ID,UInt32,const AudioObjectPropertyAddress*,void *ctx) {
        static_cast<Session*>(ctx)->bad=true; return 0;
    }
    AudioObjectPropertyAddress watched[4]={{physical,globalScope,0},{virt,globalScope,0},
        {hog,globalScope,0},{nominal,globalScope,0}};
    int listeners=0;
    ~Session() {
        drain();
        if(started) AudioDeviceStop(dev,io);
        if(io) AudioDeviceDestroyIOProcID(dev,io);
        for(int i=0;i<listeners;i++)
            AudioObjectRemovePropertyListener(i<2?stream:dev,&watched[i],invalidate,this);
        if(owns) {
            try {
                if(changed && get<pid_t>(dev,hog)==getpid()) {
                    setProp(stream,physical,original);
                    for(int i=0;i<60 && get<Format>(stream,physical).mSampleRate!=original.mSampleRate;i++) usleep(10000);
                }
            } catch(...) {}
            try { if(get<pid_t>(dev,hog)==getpid()) setProp(dev,hog,pid_t(-1)); } catch(...) {}
        }
        if(file) ExtAudioFileDispose(file);
        if(audio) AudioFileClose(audio);
    }
    bool matches() {
        auto f=get<Format>(stream,physical),v=get<Format>(stream,virt);
        return get<pid_t>(dev,hog)==getpid() && get<double>(dev,nominal)==rate &&
            f.mSampleRate==rate && f.mBitsPerChannel==chosen.mBitsPerChannel &&
            f.mFormatID==kAudioFormatLinearPCM && f.mChannelsPerFrame==2 &&
            v.mSampleRate==rate && v.mFormatID==kAudioFormatLinearPCM &&
            v.mChannelsPerFrame==2 && (dsd.multiple ?
            (v.mBitsPerChannel==24 && v.mBytesPerFrame==6 && v.mFormatFlags==chosen.mFormatFlags && f.mFormatFlags==chosen.mFormatFlags && f.mBytesPerFrame==6) :
            (v.mBitsPerChannel==32 && v.mBytesPerFrame==8 &&
            (v.mFormatFlags & kAudioFormatFlagIsFloat)));
    }
    void openTrack(NSString *uid,SInt64 size) {
        for(NSDictionary *d in devices()) if([d[@"id"] isEqual:uid]) dev=[d[@"device"] unsignedIntValue];
        if(!dev) throw "USB DAC 未连接";
        auto streams=listProp<ID>(dev,kAudioDevicePropertyStreams,output);
        if(streams.size()!=1) throw "仅支持单输出流 USB DAC";
        stream=streams[0];
        source.size=size;
        NSString *codec=@"DSD";
        UInt32 bits=24;
        if(dsd.parse(source)) {
            rate=dsd.multiple*44100/16;
            length=dsd.frames;
        } else {
            if(AudioFileOpenWithCallbacks(&source,Source::readAt,nullptr,Source::length,nullptr,0,&audio) ||
               ExtAudioFileWrapAudioFileID(audio,false,&file)) throw "无法解码原盘音频";
            Format src{}; UInt32 n=sizeof(src);
            check(ExtAudioFileGetProperty(file,kExtAudioFileProperty_FileDataFormat,&n,&src));
            n=sizeof(length);
            check(ExtAudioFileGetProperty(file,kExtAudioFileProperty_FileLengthFrames,&n,&length));
            codec=src.mFormatID==kAudioFormatFLAC?@"FLAC":src.mFormatID==kAudioFormatAppleLossless?@"ALAC":@"PCM";
            rate=src.mSampleRate;
            if(rate<=0 || length<=0 || src.mChannelsPerFrame!=2) throw "仅支持双声道音频";
            if(src.mFormatID!=kAudioFormatLinearPCM && src.mFormatID!=kAudioFormatFLAC &&
               src.mFormatID!=kAudioFormatAppleLossless) throw "直通仅支持 PCM、FLAC 和 ALAC";
            bits=src.mBitsPerChannel;
            if(!bits && src.mFormatFlags>=1 && src.mFormatFlags<=4) bits=12+4*src.mFormatFlags;
            if(!bits || bits>24) throw "仅支持已知位深且不超过 24 位的无损音源";
            client={rate,kAudioFormatLinearPCM,kAudioFormatFlagsNativeFloatPacked,8,1,8,2,32,0};
            check(ExtAudioFileSetProperty(file,kExtAudioFileProperty_ClientDataFormat,sizeof(client),&client));
        }
        for(auto entry:listProp<AudioStreamRangedDescription>(stream,kAudioStreamPropertyAvailablePhysicalFormats)) {
            auto f=entry.mFormat;
            if(dsd.multiple && (f.mBitsPerChannel!=24 || f.mBytesPerFrame!=6 ||
               f.mFormatFlags!=(kAudioFormatFlagIsSignedInteger|kAudioFormatFlagIsPacked|kAudioFormatFlagIsNonMixable))) continue;
            if(!dsd.multiple && (f.mFormatFlags & kAudioFormatFlagIsNonMixable)) continue;
            if(f.mFormatID==kAudioFormatLinearPCM && f.mChannelsPerFrame==2 &&
               f.mBitsPerChannel>=bits && rate>=entry.mSampleRateRange.mMinimum &&
               rate<=entry.mSampleRateRange.mMaximum && (!chosen.mBitsPerChannel || f.mBitsPerChannel<chosen.mBitsPerChannel))
                chosen=f;
        }
        if(!chosen.mBitsPerChannel) throw "DAC 不支持原采样率或位深，已停止";
        chosen.mSampleRate=rate;
        for(int i=0;i<100 && get<pid_t>(dev,hog)!=-1;i++) usleep(20000);
        if(get<pid_t>(dev,hog)!=-1) throw "DAC 正被其他程序独占";
        setProp(dev,hog,getpid());
        owns=true;
        if(get<pid_t>(dev,hog)!=getpid()) throw "独占失败";
        original=get<Format>(stream,physical);
        if(original.mFormatFlags!=chosen.mFormatFlags || original.mSampleRate!=rate || original.mBitsPerChannel!=chosen.mBitsPerChannel) {
            changed=true;
            setProp(stream,physical,chosen);
        }
        for(int i=0;i<200 && !matches();i++) usleep(10000);
        if(!matches()) throw "硬件格式不匹配，禁止重采样";
        check(AudioDeviceCreateIOProcID(dev,render,this,&io));
        for(;listeners<4;listeners++)
            check(AudioObjectAddPropertyListener(listeners<2?stream:dev,&watched[listeners],invalidate,this));
        sendState(@{@"duration":@(length/rate),@"bits":@(bits),@"codec":codec});
    }
    void seek(double value) {
        if(!isfinite(value)) return;
        if(started) { drain(); check(AudioDeviceStop(dev,io)); started=false; }
        draining=false; quiet=false; gain=0;
        base=clamp(value,0.,length/rate)*rate;
        if(file) check(ExtAudioFileSeek(file,base));
        played=0; written=0; eof=false;
    }
    void fill() {
        while(!eof) {
            auto w=written.load(),offset=w%capacity;
            UInt32 count=min<uint64_t>(capacity-offset,capacity-(w-played.load()));
            if(count<4096 && offset+count<capacity) break;
            AudioBufferList buf{1,{{2,count*8,samples.data()+offset*2}}};
            if(dsd.multiple) count=dsd.decode(source,base+w,count,payload.data()+offset*2);
            else check(ExtAudioFileRead(file,&count,&buf));
            if(!count) { eof=true; break; }
            written=w+count;
        }
    }
    void run() {
        fcntl(0,F_SETFL,O_NONBLOCK);
        string pending;
        int tick=0, stalled=0;
        uint64_t previous=0;
        while(true) @autoreleasepool {
            char bytes[512];
            auto n=read(0,bytes,sizeof(bytes));
            if(n==0 || (n<0 && errno!=EAGAIN && errno!=EINTR)) return;
            if(n>0) pending.append(bytes,n);
            size_t end;
            double requested=-1, target=-1;
            unsigned long serial=0;
            while((end=pending.find('\n'))!=string::npos) {
                auto cmd=pending.substr(0,end);
                pending.erase(0,end+1);
                if(cmd=="stop") return;
                if(cmd=="pause") paused=true;
                if(cmd=="resume") paused=false;
                if(cmd.find("volume ")==0) requested=atof(cmd.c_str()+7);
                if(cmd=="mute") { requested=-1; setVolume(0); }
                if(cmd.find("restore ")==0) { requested=-1; setVolume(atof(cmd.c_str()+8)); }
                if(cmd.find("seek ")==0) sscanf(cmd.c_str()+5,"%lf %lu",&target,&serial);
            }
            if(target>=0) {
                seek(target);
                stalled=0;
                sendState(@{@"time":@(base/rate),@"seeked":@YES,@"serial":@(serial)});
            }
            if(requested>=0) setVolume(requested,true);
            fill();
            if(bad || ((!started || tick%20==0) && !matches())) throw "独占或采样率发生变化，已停止";
            if(volume.rising && requested<0 && !mute) setVolume(volume.last,true);
            if(!started) {
                lead=rate*0.025;
                check(AudioDeviceStart(dev,io)); started=true;
                if(!matches()) throw "DAC 启动格式不匹配";
                sendState(@{@"rate":@(get<Format>(stream,physical).mSampleRate),@"source":@(rate),
                            @"dop":@(dsd.multiple),@"hardwareBits":@(chosen.mBitsPerChannel),@"owner":@(get<pid_t>(dev,hog))});
            }
            if(tick++%20==0) {
                auto pos=played.load();
                if(!paused && pos==previous) {
                    if(++stalled>50) throw "DAC 无响应，已停止";
                } else stalled=0;
                previous=pos;
                sendState(@{@"time":@((base+pos)/rate)});
            }
            if(eof && played.load()==written.load()) {
                if(base+played.load()+1 < length) throw "音频文件不完整";
                usleep(100000); sendState(@{@"ended":@YES}); return;
            }
            usleep(5000);
        }
    }
};

int main(int argc,char **argv) {
    @autoreleasepool {
        signal(SIGPIPE,SIG_IGN);
        try {
            if(argc==2 && !strcmp(argv[1],"--bridge")) return bridgeMain();
            if(argc==1) { sendState(@{@"devices":devices()}); return 0; }
            if(argc!=6) return 2;
            Session s;
            s.openTrack(@(argv[1]),atoll(argv[2]));
            if(atof(argv[3])>0) s.seek(atof(argv[3]));
            s.setVolume(atof(argv[4])); s.paused=atoi(argv[5]);
            s.run();
        } catch(const char *msg) { sendState(@{@"error":@(msg)}); return 1; }
    }
}
