// Use the device's normalized volume, just like the macOS volume slider.
// Decibels are read back for display only. DoP samples are never scaled.
// Opt-in fixedVolume mode enables bit-perfect 0 dB passthrough for pure DACs
// without CoreAudio writable volume (Chord, Schiit, Denafrips, Holo, RME Fixed).
struct HardwareVolume {
    struct Channel { UInt32 id; float previous; };
    vector<Channel> channels;
    ID dev=0;
    double last=0;
    bool rising=false;
    bool fixedVolume=false;
    bool isFixed=false;
    float level=-INFINITY;
    float scalar=0;

    const char *volumeMode() const {
        return isFixed ? "fixed" : "hardware";
    }

    int sliderPosition() const {
        if(isFixed) return 100;
        return clamp(int(lround(scalar*100)),1,100);
    }

    void reset() {
        channels.clear();
        dev=0;
        last=0;
        rising=false;
        isFixed=false;
        level=-INFINITY;
        scalar=0;
    }

    float read(UInt32 ch,UInt32 key=kAudioDevicePropertyVolumeScalar) {
        AudioObjectPropertyAddress a{key,output,ch};
        float value=0;
        UInt32 size=sizeof(value);
        if(AudioObjectGetPropertyData(dev,&a,0,nullptr,&size,&value) ||
           (!isfinite(value) && !(key==kAudioDevicePropertyVolumeDecibels && value==-INFINITY)))
            throw "无法确认 DAC 音量，已停止";
        return value;
    }
    bool add(UInt32 ch) {
        AudioObjectPropertyAddress a{kAudioDevicePropertyVolumeScalar,output,ch};
        Boolean writable=false;
        if(AudioObjectIsPropertySettable(dev,&a,&writable) || !writable) return false;
        try {
            channels.push_back({ch,read(ch)});
            return true;
        } catch(...) {
            return false;
        }
    }
    void apply(ID device,double value,bool manual=false) {
        if(!isfinite(value) || value<=0) return;
        if(isFixed) {
            // Fixed 0 dB bit-perfect passthrough: never alter hardware registers or PCM/DoP bits.
            rising=false;
            scalar=1.0f;
            level=0.0f;
            last=1.0;
            return;
        }
        float desired=min(value,1.);
        if(channels.empty()) {
            dev=device;
            if(!add(0) && !(add(1) && add(2))) {
                if(fixedVolume) {
                    isFixed=true;
                    rising=false;
                    scalar=1.0f;
                    level=0.0f;
                    last=1.0;
                    return;
                }
                throw "DAC 无可验证的硬件音量，请切换系统共享输出，或在外置耳放/功放调低音量后启用 Fixed 0 dB 固定电平模式";
            }
        }
        float peak=-INFINITY, actual=0;
        bool increase=manual;
        rising=false;
        for(auto &ch:channels)
            if(read(ch.id)<ch.previous-0.001f) increase=false;
        for(auto &ch:channels) {
            float now=read(ch.id);
            float target=min(desired,now);
            // Follow ordinary drag events immediately. Limit only large upward
            // jumps, using smaller steps near silence. Never raise on startup.
            if(increase && desired>now) {
                target=min(desired,now+clamp(now*0.4f,0.01f,0.05f));
                rising |= target<desired;
            }
            if(fabsf(now-target)>0.0001f) {
                AudioObjectPropertyAddress a{kAudioDevicePropertyVolumeScalar,output,ch.id};
                if(AudioObjectSetPropertyData(dev,&a,0,nullptr,sizeof(target),&target))
                    throw "DAC 音量设置失败，已停止";
                // A half-dB hardware step can span up to 1.6 percentage points.
                // Don't mistake the previous readback for an acknowledged step.
                for(int i=0;i<30;i++) {
                    usleep(2000);
                    now=read(ch.id);
                    if(fabsf(now-target)<0.0001f ||
                       (fabsf(now-target)<0.009f && (now!=ch.previous || i>=5))) break;
                }
            }
            if(fabsf(now-target)>0.009f) throw "DAC 音量未到达目标，已停止";
            ch.previous=now;
            actual=max(actual,now);
            peak=max(peak,read(ch.id,kAudioDevicePropertyVolumeDecibels));
        }
        last=value;
        scalar=actual;
        level=peak;
    }
};
