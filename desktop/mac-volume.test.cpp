// g++ -std=c++17 -O2 mac-volume.test.cpp -o /tmp/mac-volume-test && /tmp/mac-volume-test
// Model a DAC which reports the old setting for the first two polls, plus a pure
// audiophile DAC with no writable CoreAudio hardware volume (Chord/Schiit/Denafrips/Holo).
#ifdef __APPLE__
#include <CoreAudio/CoreAudio.h>
#else
#include <cstdint>
using AudioObjectID = uint32_t;
using UInt32 = uint32_t;
using OSStatus = int32_t;
using Boolean = unsigned char;
struct AudioObjectPropertyAddress {
    UInt32 mSelector;
    UInt32 mScope;
    UInt32 mElement;
};
constexpr UInt32 kAudioDevicePropertyScopeOutput = 0x6f757470;
constexpr UInt32 kAudioDevicePropertyVolumeScalar = 0x766f6c6d;
constexpr UInt32 kAudioDevicePropertyVolumeDecibels = 0x766f6c64;
#endif
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
using namespace std;
using ID=AudioObjectID;
constexpr auto output=kAudioDevicePropertyScopeOutput;
static float levels[]={0,0.27f,0.27f}, pending[3];
static int delays[3];
static int writes=0;
static bool dacHasHardwareVolume=true;
static OSStatus mockWritable(ID,const AudioObjectPropertyAddress *a,Boolean *v){
    *v=dacHasHardwareVolume && a->mElement!=0;
    return 0;
}
static OSStatus query(ID,const AudioObjectPropertyAddress *a,int,void*,UInt32*,void *data){
    auto ch=a->mElement;
    if(delays[ch] && !--delays[ch]) levels[ch]=pending[ch];
    *static_cast<float*>(data)=a->mSelector==kAudioDevicePropertyVolumeScalar
        ? levels[ch] : -63.5f+63.5f*sqrtf(levels[ch]);
    return 0;
}
static OSStatus writeLevel(ID,const AudioObjectPropertyAddress *a,int,void*,UInt32,const void *data){
    auto ch=a->mElement;
    assert(a->mSelector==kAudioDevicePropertyVolumeScalar);
    float requested=*static_cast<const float*>(data);
    auto step=roundf(sqrtf(requested)*127)/127;
    pending[ch]=step*step;
    delays[ch]=3;
    writes++;
    return 0;
}
#define AudioObjectIsPropertySettable mockWritable
#define AudioObjectGetPropertyData query
#define AudioObjectSetPropertyData writeLevel
#define usleep(x) ((void)0)
#include "mac-volume.hpp"
int main(){
    // 1. Hardware-volume DAC: delayed readback, full scale, all positions, hardware override
    dacHasHardwareVolume=true;
    HardwareVolume v;
    v.apply(1,1);
    assert(!v.isFixed && string(v.volumeMode())=="hardware");
    assert(v.sliderPosition()==27 && !v.rising && !writes);
    auto slide=[&](int position){
        int steps=0;
        do {
            v.apply(1,position/100.,true);
            assert(++steps<=128);
        } while(v.rising);
        assert(fabs(v.scalar-position/100.)<0.009);
        assert(levels[1]==levels[2]);
    };
    slide(100);
    assert(v.level==0);
    int count=writes;
    v.apply(1,1);
    assert(writes==count && !v.rising);
    slide(1);
    assert(v.sliderPosition()==1);
    for(int i=2;i<=100;i++) slide(i);
    for(int i=99;i>0;i--) slide(i);
    slide(40);
    v.apply(1,1,true);
    assert(v.rising);
    levels[1]=levels[2]=0.10f;
    v.apply(1,1,true);
    assert(!v.rising && v.sliderPosition()==10);

    // 2. Pure DAC without writable volume: default (fixedVolume=false) MUST refuse safely
    dacHasHardwareVolume=false;
    int writesBefore=writes;
    HardwareVolume refuseDac;
    assert(!refuseDac.fixedVolume);
    bool threw=false;
    string errMsg;
    try {
        refuseDac.apply(2,0.5,true);
    } catch(const char *msg) {
        threw=true;
        errMsg=msg;
    }
    assert(threw);
    assert(errMsg.find("Fixed 0 dB")!=string::npos);
    assert(!refuseDac.isFixed);
    assert(writes==writesBefore);

    // 3. Pure DAC without writable volume: opt-in fixedVolume=true enters Fixed 0 dB passthrough
    HardwareVolume fixedDac;
    fixedDac.fixedVolume=true;
    fixedDac.apply(2,0.35,false);
    assert(fixedDac.isFixed);
    assert(string(fixedDac.volumeMode())=="fixed");
    assert(fixedDac.level==0.0f);
    assert(fixedDac.scalar==1.0f);
    assert(fixedDac.sliderPosition()==100);
    assert(!fixedDac.rising);
    assert(writes==writesBefore);
    // Subsequent volume updates remain in Fixed 0 dB passthrough without writing hardware registers
    fixedDac.apply(2,0.8,true);
    fixedDac.apply(2,0.1,true);
    assert(fixedDac.isFixed && fixedDac.level==0.0f && fixedDac.scalar==1.0f && writes==writesBefore);

    puts("passed: delayed readback, full scale, all positions, hardware override, fixed-volume refusal & opt-in 0 dB passthrough");
    return 0;
}
