// Decoder-side page cache. fd 3 carries one request at a time, never in render().
// Supports abortable poll (via self-pipe), multi-track IDs for gapless daemon handoff,
// unbounded sequential streaming fallback, and DSD64/128/256 (44.1k & 48k families).
#include <array>
#include <atomic>
#include <poll.h>
struct Source {
    static constexpr SInt64 pageSize=256*1024;
    SInt64 size=0, page=-1, knownSize=0;
    size_t pageBytes=0;
    uint64_t trackId=0;
    bool unbounded=false;
    int wakeFd=-1;
    std::atomic<bool> *abortFlag=nullptr;
    std::array<UInt8,pageSize> bytes;

    bool readExact(void *dst, size_t count) {
        size_t done=0;
        while(done<count) {
            if(abortFlag && abortFlag->load(std::memory_order_acquire)) return false;
            pollfd pfds[2]={{3,POLLIN,0},{wakeFd,POLLIN,0}};
            nfds_t nfds = wakeFd>=0 ? 2 : 1;
            int r=poll(pfds,nfds,30000);
            if(r<=0) return false;
            if(nfds==2 && (pfds[1].revents & POLLIN)) {
                char drainBuf[64];
                while(::read(wakeFd,drainBuf,sizeof(drainBuf))>0) {}
                if(abortFlag && abortFlag->load(std::memory_order_acquire)) return false;
            }
            if(!(pfds[0].revents & (POLLIN|POLLHUP|POLLERR))) continue;
            auto n=::read(3,static_cast<UInt8*>(dst)+done,count-done);
            if(n<=0) return false;
            done+=size_t(n);
        }
        return true;
    }

    bool load(SInt64 start) {
        if(abortFlag && abortFlag->load(std::memory_order_acquire)) return false;
        int w = trackId
            ? dprintf(3,"t%llu %lld\n",(unsigned long long)trackId,(long long)start)
            : dprintf(3,"%lld\n",(long long)start);
        if(w<0) return false;
        page=-1;
        pageBytes=0;
        if(unbounded) {
            uint32_t frameLen=0;
            if(!readExact(&frameLen,sizeof(frameLen))) return false;
            if(frameLen>pageSize) return false;
            if(frameLen>0 && !readExact(bytes.data(),frameLen)) return false;
            page=start;
            pageBytes=frameLen;
            knownSize=std::max<SInt64>(knownSize,start+SInt64(frameLen));
            if(frameLen<pageSize) {
                size=start+SInt64(frameLen);
                unbounded=false;
            }
            return true;
        }
        if(start>=size) return false;
        size_t count=std::min<SInt64>(pageSize,size-start);
        if(!readExact(bytes.data(),count)) return false;
        page=start;
        pageBytes=count;
        knownSize=std::max<SInt64>(knownSize,start+SInt64(count));
        return true;
    }

    static SInt64 length(void *ctx) {
        auto &s=*static_cast<Source*>(ctx);
        if(!s.unbounded) return s.size;
        return std::max<SInt64>(s.knownSize,s.page>=0?s.page+SInt64(s.pageBytes):0);
    }

    static OSStatus readAt(void *ctx,SInt64 pos,UInt32 n,void *dst,UInt32 *actual) {
        auto &s=*static_cast<Source*>(ctx);
        *actual=0;
        if(pos<0) return kAudioFilePositionError;
        while(*actual<n) {
            if(!s.unbounded && pos>=s.size) break;
            if(s.unbounded && pos>s.knownSize+pageSize) return kAudioFileEndOfFileError;
            auto start=(pos/pageSize)*pageSize;
            if(s.page!=start && !s.load(start)) {
                return (s.abortFlag && s.abortFlag->load(std::memory_order_acquire))
                    ? kAudioFileOperationNotSupportedError
                    : kAudioFileUnspecifiedError;
            }
            SInt64 availInPage = SInt64(s.pageBytes) - (pos - start);
            if(availInPage<=0) break;
            auto part=std::min<SInt64>(n-*actual,availInPage);
            memcpy(static_cast<UInt8*>(dst)+*actual,s.bytes.data()+(pos-start),size_t(part));
            pos+=part;
            *actual+=UInt32(part);
        }
        return noErr;
    }

    void readBytes(SInt64 pos,void *dst,UInt32 n) {
        UInt32 got=0;
        if(readAt(this,pos,n,dst,&got) || got!=n) throw "原盘分段读取失败";
    }
    bool peekTag(SInt64 offset,const char *id) {
        char buf[4];
        UInt32 got=0;
        if(readAt(this,offset,4,buf,&got) || got!=4) return false;
        return !memcmp(buf,id,4);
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
    int block=0, multiple=0, baseRate=44100;
    uint64_t dsdRate=0;
    bool reverseBits=false;
    unsigned tailBits=0;
    std::vector<UInt8> data;
    SInt64 cached=-1;

    double dopSampleRate() const {
        return dsdRate ? double(dsdRate)/16.0 : 0.0;
    }

    void reset() {
        start=0; frames=0; block=0; multiple=0; baseRate=44100;
        dsdRate=0; reverseBits=false; tailBits=0; cached=-1;
        data.clear();
    }

    bool parse(Source &s) {
        reset();
        if(!s.unbounded && s.size<92) return false;
        uint64_t hz=0;
        if(s.peekTag(0,"DSD ")) {
            if(s.unbounded) throw "DSF 需要完整文件长度";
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
        } else if(s.peekTag(0,"FRM8") && s.peekTag(12,"DSD ")) {
            if(s.unbounded) throw "DFF 需要完整文件长度";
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

        if(hz==2822400 || hz==5644800 || hz==11289600) {
            baseRate=44100;
            multiple=int(hz/44100);
            dsdRate=hz;
        } else if(hz==3072000 || hz==6144000 || hz==12288000) {
            baseRate=48000;
            multiple=int(hz/48000);
            dsdRate=hz;
        } else {
            throw "仅支持 DSD64 / DSD128 / DSD256 DoP (44.1k/48k 系列)";
        }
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
        if(pos>=frames) return 0;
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
