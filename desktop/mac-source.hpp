// Decoder-side page cache. fd 3 carries one request at a time, never in render().
#include <array>
#include <poll.h>
struct Source {
    static constexpr SInt64 pageSize=256*1024;
    SInt64 size=0, page=-1;
    std::array<UInt8,pageSize> bytes;
    bool load(SInt64 start) {
        if(dprintf(3,"%lld\n",start)<0) return false;
        page=-1;
        size_t count=std::min(pageSize,size-start), done=0;
        while(done<count) {
            pollfd p{3,POLLIN,0};
            if(poll(&p,1,30000)<=0) return false;
            auto n=::read(3,bytes.data()+done,count-done);
            if(n<=0) return false;
            done+=n;
        }
        page=start;
        return true;
    }
    static SInt64 length(void *ctx) {return static_cast<Source*>(ctx)->size;}
    static OSStatus readAt(void *ctx,SInt64 pos,UInt32 n,void *dst,UInt32 *actual) {
        auto &s=*static_cast<Source*>(ctx);
        *actual=0;
        if(pos<0) return kAudioFilePositionError;
        while(pos<s.size && *actual<n) {
            auto start=pos/pageSize*pageSize;
            if(s.page!=start && !s.load(start)) return kAudioFileUnspecifiedError;
            auto part=std::min<SInt64>({n-*actual,s.size-pos,start+pageSize-pos});
            memcpy((UInt8*)dst+*actual,s.bytes.data()+pos-start,part);
            pos+=part; *actual+=part;
        }
        return noErr;
    }
    void readBytes(SInt64 pos,void *dst,UInt32 n) {
        UInt32 got=0;
        if(readAt(this,pos,n,dst,&got) || got!=n) throw "原盘分段读取失败";
    }
    bool tag(SInt64 offset,const char *id) {
        char buf[4]; readBytes(offset,buf,4); return !memcmp(buf,id,4);
    }
    uint64_t number(SInt64 offset,int n,bool big=false) {
        UInt8 b[8];readBytes(offset,b,n);
        uint64_t value=0;
        for(int i=0;i<n;i++) value=(value<<8)|b[big?i:n-1-i];
        return value;
    }
};

struct DSD {
    SInt64 start=0,frames=0;
    int block=0, multiple=0;
    bool reverseBits=false;
    unsigned tailBits=0;
    std::vector<UInt8> data;
    SInt64 cached=-1;
    bool parse(Source &s) {
        uint64_t hz=0;
        if(s.tag(0,"DSD ")) {
            if(!s.tag(28,"fmt ") || s.number(40,4)!=1 || s.number(44,4)!=0 ||
               s.number(52,4)!=2 || !s.tag(80,"data")) throw "仅支持双声道未压缩 DSF";
            hz=s.number(56,4);
            auto bits=s.number(60,4);
            if(bits!=1 && bits!=8) throw "DSF 位序错误";
            reverseBits=bits==1;
            const auto samples=s.number(64,8);
            tailBits=samples%16;
            frames=samples/16+(tailBits!=0);
            block=s.number(72,4);
            start=92;
            if(block!=4096 || frames<=0 || frames>(s.size-start)/4 ||
               ((frames*2+block-1)/block)*block*2>s.size-start) throw "DSF 数据长度错误";
        } else if(s.tag(0,"FRM8") && s.tag(12,"DSD ")) {
            bool stereo=false,raw=false;
            auto walk=[&](SInt64 pos,SInt64 end,auto visit) {
                while(pos<=end-12) {
                    auto len=s.number(pos+4,8,true);
                    if(len>uint64_t(end-pos-12)) throw "DFF 数据长度错误";
                    if(visit(pos,SInt64(len))) break;
                    pos+=12+len+(len&1);
                }
            };
            walk(16,s.size,[&](SInt64 pos,SInt64 len){
                if(s.tag(pos,"PROP") && len>=4 && s.tag(pos+12,"SND ")) {
                    walk(pos+16,pos+12+len,[&](SInt64 k,SInt64 n){
                        if(s.tag(k,"FS  ") && n>=4) hz=s.number(k+12,4,true);
                        if(s.tag(k,"CHNL") && n>=2) stereo=s.number(k+12,2,true)==2;
                        if(s.tag(k,"CMPR") && n>=4) raw=s.tag(k+12,"DSD ");
                        return false;
                    });
                }
                if(s.tag(pos,"DST ")) throw "不支持 DST 压缩";
                if(!s.tag(pos,"DSD ")) return false;
                start=pos+12;frames=len/4;return true;
            });
            if(!raw || !stereo || !frames) throw "仅支持双声道未压缩 DFF";
        } else return false;
        if(hz!=2822400 && hz!=5644800) throw "仅支持 DSD64 和 DSD128 DoP";
        multiple=hz/44100;
        data.resize(8192);
        return true;
    }
    static UInt8 reverse(UInt8 x) {
        x=(x>>4)|(x<<4);
        x=((x&0xcc)>>2)|((x&0x33)<<2);
        return ((x&0xaa)>>1)|((x&0x55)<<1);
    }
    // Store only the 16 payload bits. Markers follow hardware frame order,
    // including idle frames during pauses and network stalls.
    UInt32 decode(Source &s,SInt64 pos,UInt32 n,uint16_t *dst) {
        n=std::min<SInt64>(n,frames-pos);
        for(UInt32 i=0;i<n;i++,pos++) {
            SInt64 group=pos/2048;
            if(cached!=group) {
                s.readBytes(start+group*8192,data.data(),block?8192:std::min<SInt64>(8192,(frames-group*2048)*4));
                cached=group;
            }
            for(int ch=0;ch<2;ch++) {
                int j=block?ch*block+(pos%2048)*2:(pos%2048)*4+ch;
                UInt8 a=data[j], b=data[j+(block?1:2)];
                if(reverseBits) {a=reverse(a);b=reverse(b);}
                uint16_t word=(uint16_t(a)<<8)|b;
                if(tailBits && pos==frames-1) {
                    const uint16_t mask=0xffffu<<(16-tailBits);
                    word=(word&mask)|(0x6969&~mask);
                }
                *dst++=word;
            }
        }
        return n;
    }
};
