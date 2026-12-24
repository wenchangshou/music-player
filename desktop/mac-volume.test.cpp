// clang++ -std=c++17 mac-volume.test.cpp -o /tmp/lr-volume-test && /tmp/lr-volume-test
// Model a DAC which reports the old setting for the first two polls.
#include <CoreAudio/CoreAudio.h>
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>
using namespace std;
using ID=AudioObjectID;
constexpr auto output=kAudioDevicePropertyScopeOutput;
static float levels[]={0,0.27,0.27}, pending[3];
static int delays[3];
static int writes=0;
static OSStatus mockWritable(ID,const AudioObjectPropertyAddress *a,Boolean *v){
    *v=a->mElement!=0;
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
    HardwareVolume v;
    v.apply(1,1);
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
    puts("passed: delayed readback, full scale, all positions, hardware override");
}
