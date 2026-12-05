#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Run actual bridge logic under host ASan/UBSan with explicit Binder test doubles.

These tests do not claim Android Binder/SELinux or libyuv validation. They run
the production slot/deadline/configuration logic and RGBA stride copies.
"""
from pathlib import Path
import json
import os
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent

COMMON = r'''
#pragma once
#include <atomic>
#include <array>
#include <cstdarg>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <mutex>
#include <cstdio>
#include <unistd.h>
#include <sys/stat.h>
#include <sys/mman.h>
#include <fcntl.h>
#include <cstdlib>
#include <new>
inline thread_local int failAllocationAfter=-1;
inline std::atomic<int> injectedAllocationFailures{0};
void* operator new(size_t bytes) {
 if(failAllocationAfter==0){failAllocationAfter=-1;injectedAllocationFailures++;throw std::bad_alloc();}
 if(failAllocationAfter>0)--failAllocationAfter;
 if(void* p=std::malloc(bytes ? bytes:1))return p;
 throw std::bad_alloc();
}
void* operator new[](size_t bytes){return ::operator new(bytes);}
void operator delete(void* p)noexcept{std::free(p);}
void operator delete[](void* p)noexcept{std::free(p);}
inline std::atomic<int> liveMappings{0};
inline void* trackedMmap(void* p,size_t bytes,int prot,int flags,int fd,off_t offset){
 void* value=::mmap(p,bytes,prot,flags,fd,offset);if(value!=MAP_FAILED)liveMappings++;return value;
}
inline int trackedMunmap(void* p,size_t bytes){int status=::munmap(p,bytes);if(!status)liveMappings--;return status;}
using binder_status_t = int32_t;
using transaction_code_t = uint32_t;
using binder_flags_t = uint32_t;
constexpr int STATUS_OK=0, STATUS_BAD_VALUE=-22, STATUS_UNKNOWN_TRANSACTION=-74,
 STATUS_PERMISSION_DENIED=-1, FLAG_ONEWAY=1;
constexpr int ANDROID_LOG_DEBUG=3, ANDROID_LOG_INFO=4, ANDROID_LOG_WARN=5;
inline std::mutex jpegLogMutex;
inline std::vector<std::string> jpegLogs;
inline std::atomic<bool> fakeFrameTrace{false};
inline std::array<std::array<char,2048>,128> frameLogs{};
inline size_t frameLogCount=0;
inline int __android_log_is_loggable(int priority,const char* tag,int defaultPriority) {
 if(priority!=ANDROID_LOG_DEBUG||std::strcmp(tag,"TakuAiFrame")||defaultPriority!=ANDROID_LOG_INFO)std::abort();
 return fakeFrameTrace;
}
inline int __android_log_print(int priority,const char* tag,const char* format,...) {
 const bool frame=std::strcmp(tag,"TakuAiFrame")==0;
 if(!frame&&std::strcmp(tag,"TakuAiJpeg"))return 0;
 char output[2048];va_list args;va_start(args,format);vsnprintf(output,sizeof(output),format,args);va_end(args);
 std::lock_guard lock(jpegLogMutex);
 if(frame) {
  if(priority!=ANDROID_LOG_DEBUG||!fakeFrameTrace||frameLogCount>=frameLogs.size())std::abort();
  std::strcpy(frameLogs[frameLogCount++].data(),output);
 } else jpegLogs.emplace_back(output);
 return 0;
}
struct android_ycbcr { void* y; void* cb; void* cr; size_t ystride,cstride,chroma_step; };
constexpr int PROP_VALUE_MAX=92;
struct prop_info {};
inline std::atomic<bool> fakeEnabled{true};
inline std::atomic<uint32_t> fakeGeneration{1};
// Signal only the test worker's fresh snapshot, after its initial admission
// deadline check. This lets cleanup-lock tests avoid scheduler-start guesses.
inline thread_local bool signalFreshConfig=false;
inline std::atomic<bool> freshConfigObserved{false};
inline const prop_info* __system_property_find(const char*) { static prop_info p; return &p; }
inline void __system_property_read_callback(const prop_info*,void(*f)(void*,const char*,const char*,uint32_t),void* c) {
 f(c,"vendor.taku.camera.ai",fakeEnabled ? "1":"0",fakeGeneration.load());
 if(signalFreshConfig){signalFreshConfig=false;freshConfigObserved=true;}
}
inline int __system_property_get(const char*,char* output) { std::strcpy(output,"0"); return 1; }
inline int ashmem_get_size_region(int fd) { struct stat st{}; return fstat(fd,&st)==0 ? static_cast<int>(st.st_size) : -1; }
struct AParcel { std::vector<uint8_t> bytes; mutable size_t cursor=0; };
struct AIBinder {};
struct AIBinder_Class {};
struct AIBinder_DeathRecipient { void(*death)(void*)=nullptr; void(*unlinked)(void*)=nullptr; };
template<class T> inline int writeValue(AParcel* p,T v) { auto* q=(uint8_t*)&v;p->bytes.insert(p->bytes.end(),q,q+sizeof(v));return 0; }
template<class T> inline int readValue(const AParcel* p,T* v) { if(p->cursor+sizeof(T)>p->bytes.size())return -22;std::memcpy(v,p->bytes.data()+p->cursor,sizeof(T));p->cursor+=sizeof(T);return 0; }
inline int32_t AParcel_getDataPosition(const AParcel* p){return static_cast<int32_t>(p->cursor);}
inline int32_t AParcel_getDataSize(const AParcel* p){return static_cast<int32_t>(p->bytes.size());}
inline int AParcel_writeInt32(AParcel* p,int32_t v){return writeValue(p,v);}
inline int AParcel_writeInt64(AParcel* p,int64_t v){return writeValue(p,v);}
inline int AParcel_readInt32(const AParcel* p,int32_t* v){return readValue(p,v);}
inline int AParcel_readInt64(const AParcel* p,int64_t* v){return readValue(p,v);}
inline int AParcel_readStrongBinder(const AParcel* p,AIBinder** v){return readValue(p,v);}
inline int AParcel_readParcelFileDescriptor(const AParcel* p,int* v){return readValue(p,v);}
inline thread_local uid_t fakeUid=0;inline thread_local int32_t fakePid=100;
inline uid_t AIBinder_getCallingUid(){return fakeUid;}
inline int32_t AIBinder_getCallingPid(){return fakePid;}
inline bool AIBinder_isRemote(AIBinder*){return true;}
inline thread_local const char* fakeCallingSid="u:r:taku_camera_effect:s0";
inline const char* AIBinder_getCallingSid(){return fakeCallingSid;}
inline void AIBinder_setRequestingSid(AIBinder*,bool){}
inline AIBinder_Class* AIBinder_Class_define(const char*,void*(*)(void*),void(*)(void*),int(*)(AIBinder*,uint32_t,const AParcel*,AParcel*)){static AIBinder_Class c;return &c;}
inline bool AIBinder_associateClass(AIBinder*,AIBinder_Class*){return true;}
inline AIBinder* AIBinder_new(AIBinder_Class*,void*){static AIBinder b;return &b;}

struct Link { AIBinder* binder; AIBinder_DeathRecipient* recipient; void* cookie; };
inline std::mutex linkMutex; inline std::vector<Link> links;
inline AIBinder_DeathRecipient* AIBinder_DeathRecipient_new(void(*f)(void*)){auto* d=new AIBinder_DeathRecipient;d->death=f;return d;}
inline void AIBinder_DeathRecipient_setOnUnlinked(AIBinder_DeathRecipient* d,void(*f)(void*)){d->unlinked=f;}
inline int AIBinder_linkToDeath(AIBinder* b,AIBinder_DeathRecipient* d,void* c){std::lock_guard l(linkMutex);links.push_back({b,d,c});return 0;}
inline int AIBinder_unlinkToDeath(AIBinder* b,AIBinder_DeathRecipient* d,void* c){
 std::lock_guard l(linkMutex);for(auto i=links.begin();i!=links.end();++i)if(i->binder==b&&i->recipient==d&&i->cookie==c){links.erase(i);if(d->unlinked)d->unlinked(c);return 0;}return -1;
}
inline void dieBinder(AIBinder* b){std::vector<Link> dead;{std::lock_guard l(linkMutex);for(auto i=links.begin();i!=links.end();)if(i->binder==b){dead.push_back(*i);i=links.erase(i);}else ++i;}for(auto v:dead){v.recipient->death(v.cookie);if(v.recipient->unlinked)v.recipient->unlinked(v.cookie);}}
inline int AIBinder_prepareTransaction(AIBinder*,AParcel** p){*p=new AParcel;return 0;}
inline void(*fakeNotify)(const AParcel*)=nullptr;
inline int AIBinder_transact(AIBinder*,uint32_t,AParcel** in,AParcel**,uint32_t){fakeNotify(*in);delete *in;*in=nullptr;return 0;}
namespace ndk {
struct SpAIBinder { AIBinder* p=nullptr; SpAIBinder()=default;explicit SpAIBinder(AIBinder* p):p(p){} AIBinder* get()const{return p;} AIBinder** getR(){return &p;} };
struct ScopedAParcel { AParcel* p=nullptr;ScopedAParcel()=default;explicit ScopedAParcel(AParcel* p):p(p){}~ScopedAParcel(){delete p;}AParcel* get(){return p;}AParcel** getR(){return &p;} };
struct ScopedFileDescriptor { int fd=-1;~ScopedFileDescriptor(){if(fd>=0)::close(fd);}int get()const{return fd;}int* getR(){return &fd;}void set(int value){if(fd>=0)::close(fd);fd=value;} };
}
namespace libyuv {
inline bool inputConversionSucceeds=false, outputConversionSucceeds=false;
inline int Android420ToABGR(const uint8_t*,int,const uint8_t*,int,const uint8_t*,int,int,uint8_t* out,int stride,int width,int height){
 if(!inputConversionSucceeds)return -1;
 for(int row=0;row<height;++row)std::memset(out+row*stride,0x42,width*4);return 0;
}
inline int ABGRToI420(const uint8_t* in,int stride,uint8_t* y,int ys,uint8_t* u,int us,uint8_t* v,int vs,int width,int height){
 if(!outputConversionSucceeds)return -1;
 for(int row=0;row<height;++row)for(int col=0;col<width;++col)y[row*ys+col]=in[row*stride+col*4];
 for(int row=0;row<height/2;++row)for(int col=0;col<width/2;++col){u[row*us+col]=in[1];v[row*vs+col]=in[2];}
 return 0;
}
}
'''

HARNESS = r'''
#include "test-common.h"
#define mmap trackedMmap
#define munmap trackedMunmap
#include "TakuAiBridge.cpp"
#include <cassert>
#include <functional>
#include <iostream>
#include <future>
using namespace taku::camera::ai;
struct Frame {
 int64_t epoch,sequence,generation,copied,deadline;
 int32_t slot,camera,frame,stream,width,height,format,stride,rotation,mirror;
};
std::function<void(Frame)> handler;
std::vector<Frame> retired;
Frame parse(const AParcel* p) {
 Frame f{};
 assert(!AParcel_readInt64(p,&f.epoch));assert(!AParcel_readInt32(p,&f.slot));
 AParcel_readInt64(p,&f.sequence);AParcel_readInt64(p,&f.generation);
 AParcel_readInt32(p,&f.camera);AParcel_readInt32(p,&f.frame);AParcel_readInt32(p,&f.stream);
 AParcel_readInt32(p,&f.width);AParcel_readInt32(p,&f.height);AParcel_readInt32(p,&f.format);
 AParcel_readInt32(p,&f.stride);AParcel_readInt32(p,&f.rotation);AParcel_readInt32(p,&f.mirror);
 AParcel_readInt64(p,&f.copied);AParcel_readInt64(p,&f.deadline);return f;
}
void finish(Frame f,int status=0,int64_t cloudValidUntilNs=0) {
 AParcel p;AParcel_writeInt64(&p,f.epoch);AParcel_writeInt32(&p,f.slot);
 AParcel_writeInt64(&p,f.sequence);AParcel_writeInt64(&p,f.generation);
 AParcel_writeInt32(&p,f.width);AParcel_writeInt32(&p,f.height);AParcel_writeInt32(&p,f.format);
 AParcel_writeInt64(&p,f.copied);AParcel_writeInt32(&p,status);
 if(status==kCloudAppliedStatus)AParcel_writeInt64(&p,cloudValidUntilNs);
 assert(bridge().complete(&p)==0);
}
std::shared_ptr<Connection> connect(int version=kProtocolVersion) {
 auto c=std::make_shared<Connection>();c->epoch=77;c->processor=ndk::SpAIBinder(AIBinder_new(nullptr,nullptr));
 c->protocolVersion=version;
 if(version==kStillProtocolVersion){c->poolBytes=kStillPoolBytes;c->frameBytes=kStillFrameBytes;c->maxHeight=kStillMaxHeight;}
 c->mapping=mmap(nullptr,c->poolBytes,PROT_READ|PROT_WRITE,MAP_PRIVATE|MAP_ANONYMOUS,-1,0);
 assert(c->mapping!=MAP_FAILED);for(auto& slot:c->slots)slot.i420.resize(kMaxWidth*c->maxHeight*3/2);
 for(auto& cache:c->cloudCaches)cache.pixels.resize(c->frameBytes);
 {std::lock_guard lock(bridge().mutex);if(bridge().active)bridge().active->disconnect();bridge().active=c;}
 fakeEnabled=true;fakeGeneration++;return c;
}
int64_t cloudExpiry(const std::shared_ptr<Connection>& c,int stream=5) {
 for(const auto& cache:c->cloudCaches)if(cache.stream==stream)return cache.validUntilNs;
 return 0;
}
bool allCloudEmpty(const std::shared_ptr<Connection>& c) {
 for(const auto& cache:c->cloudCaches)if(cache.validUntilNs)return false;
 return true;
}
int attachPool(int version,int bytes,int actualBytes) {
 char name[]="/tmp/taku-ai-layout-XXXXXX";int fd=mkstemp(name);unlink(name);
 assert(fd>=0&&ftruncate(fd,actualBytes)==0);
 AParcel input,output;
 AParcel_writeInt32(&input,version);AParcel_writeInt64(&input,200+version);
 writeValue(&input,AIBinder_new(nullptr,nullptr));AParcel_writeInt32(&input,bytes);writeValue(&input,fd);
 assert(transact(nullptr,1,&input,&output)==STATUS_OK);
 int32_t result=99;assert(!AParcel_readInt32(&output,&result));
 assert(fcntl(fd,F_GETFD)==-1&&errno==EBADF);
 return result;
}
std::string jpegLog() {std::lock_guard lock(jpegLogMutex);assert(!jpegLogs.empty());return jpegLogs.back();}
std::string frameLog() {std::lock_guard lock(jpegLogMutex);assert(frameLogCount>0);return frameLogs[frameLogCount-1].data();}
void assertNumber(const std::string& log,const char* key,int64_t value){
 assert(log.find(std::string("\"")+key+"\":"+std::to_string(value)+",")!=std::string::npos);
}

struct GateReply { int32_t status=99,version=0,enabled=-1;int64_t id=0,epoch=0,serial=0,deadline=0; };
GateReply gateCall(int op,AIBinder* owner,int64_t id=0,int64_t epoch=0,int64_t serial=0,int expected=0,int target=0,int64_t duration=0,int64_t digest=19){
 AParcel in,out;AParcel_writeInt32(&in,1);AParcel_writeInt32(&in,op);writeValue(&in,owner);AParcel_writeInt64(&in,id);AParcel_writeInt64(&in,epoch);AParcel_writeInt64(&in,serial);AParcel_writeInt32(&in,expected);AParcel_writeInt32(&in,target);AParcel_writeInt64(&in,duration);for(int i=0;i<4;i++)AParcel_writeInt64(&in,op==0?0:digest+i);
 assert(transact(nullptr,5,&in,&out)==0);GateReply r;AParcel_readInt32(&out,&r.status);AParcel_readInt32(&out,&r.version);AParcel_readInt64(&out,&r.id);AParcel_readInt64(&out,&r.epoch);AParcel_readInt64(&out,&r.serial);AParcel_readInt32(&out,&r.enabled);AParcel_readInt64(&out,&r.deadline);assert(out.cursor==out.bytes.size()&&r.version==1);return r;
}
void gateTests(){
 AIBinder owner,other;auto c=connect(kStillProtocolVersion);c->gateChanged=&bridge().gateChanged;
 fakeCallingSid=kGateControllerSid;auto cap=gateCall(0,&owner);assert(cap.status==0&&cap.deadline==250000000);
 const auto gen=fakeGeneration.load();const auto on=fakeEnabled.load();
 assert(gateCall(1,&owner,0,cap.epoch,cap.serial+1,1,0,100000000).status==-1);
 assert(!bridge().gateActive&&fakeGeneration==gen&&fakeEnabled==on); // Stale CAS: no gate/property mutation.
 // Original codes 1..4 and exactly status20 remain available; code5 is not effect-domain control.
 AParcel denied,deniedOut;fakeCallingSid=kProcessorSid;assert(transact(nullptr,5,&denied,&deniedOut)==STATUS_PERMISSION_DENIED);assert(denied.cursor==0);
 fakeCallingSid=kGateControllerSid;fakeUid=2000;assert(transact(nullptr,5,&denied,&deniedOut)==STATUS_PERMISSION_DENIED);fakeUid=0;
 fakePid=0;assert(transact(nullptr,5,&denied,&deniedOut)==STATUS_PERMISSION_DENIED);fakePid=100;
 AParcel oldStatus;assert(bridge().status(&oldStatus)==0&&oldStatus.bytes.size()==4+20*8);
 // Old ON frame remains admitted through final copy; normal commit waits for it.
 std::promise<void> filling,release;auto releaseFuture=release.get_future().share();
 handler=[&](Frame f){finish(f);};
 auto old=std::async(std::launch::async,[&]{return bridge().process(4,4,0,700,0,[&](uint8_t*){filling.set_value();releaseFuture.wait();return true;},[](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t generation){return mayWrite(nowNs()+50000000,generation);});});
 filling.get_future().wait();
 auto drain=std::async(std::launch::async,[&]{fakeCallingSid=kGateControllerSid;return gateCall(1,&owner,0,cap.epoch,cap.serial,1,0,150000000);});
 std::this_thread::sleep_for(std::chrono::milliseconds(3));assert(drain.wait_for(std::chrono::milliseconds(0))!=std::future_status::ready);release.set_value();assert(old.get());
 auto ready=drain.get();assert(ready.status==0&&bridge().gateActive&&bridge().activeCalls==0);
 fakeCallingSid=kProcessorSid;assert(attachPool(kStillProtocolVersion,kStillPoolBytes,kStillPoolBytes)==-5&&bridge().active==c&&c->alive);fakeCallingSid=kGateControllerSid;
 assert(gateCall(1,&other,0,cap.epoch,cap.serial,1,0,150000000).status==-2);
 // Wrong owner / stale digest never releases this or a later owner's gate.
 assert(gateCall(2,&other,ready.id,cap.epoch,cap.serial,1,0,150000000).status==-5&&bridge().gateActive);
 assert(gateCall(2,&owner,ready.id,cap.epoch,cap.serial,1,0,150000000,20).status==-5&&bridge().gateActive);
 fakeEnabled=false;fakeGeneration+=2;assert(gateCall(2,&owner,ready.id,cap.epoch,cap.serial,1,0,150000000).status==0);assert(!bridge().gateActive);
 // requested must read the hint without waiting on the authoritative mutex.
 fakeEnabled=false;bridge().gateActive=true;
 {std::lock_guard lock(bridge().mutex);auto fast=std::async(std::launch::async,[]{return requested();});assert(fast.wait_for(std::chrono::milliseconds(20))==std::future_status::ready&&fast.get());}
 bridge().gateActive=false;
 // Deferred OFF invalidation cannot resurrect an old cloud cache after an
 // uncontended hint try_lock failed; the next ON admission clears before fill.
 c->cloudCaches[0].validUntilNs=nowNs()+800000000;
 {std::lock_guard slotLock(c->mutex);assert(!requested());assert(bridge().cloudInvalidationPending);}
 fakeEnabled=true;fakeGeneration++;
 assert(bridge().process(4,4,0,703,0,[&](uint8_t*){assert(allCloudEmpty(c)&&!bridge().cloudInvalidationPending);return true;},[](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){return true;}));
 fakeEnabled=false;fakeGeneration++;
 // Owner death and service disconnect release admission without claiming commit.
 cap=gateCall(0,&owner);ready=gateCall(1,&owner,0,cap.epoch,cap.serial,0,1,50000000);assert(ready.status==0);dieBinder(&owner);
 auto afterDeath=gateCall(0,&other);assert(afterDeath.status==0&&!bridge().gateActive);
 assert(gateCall(2,&owner,ready.id,cap.epoch,cap.serial,0,1,50000000).status==-6);
 // Healthy OFF after a short gate wait is retained in the full trace.
 cap=gateCall(0,&owner);ready=gateCall(1,&owner,0,cap.epoch,cap.serial,0,0,50000000);assert(ready.status==0);
 fakeFrameTrace=true;auto off=std::async(std::launch::async,[&]{return bridge().process(4,4,0,701,0,[](uint8_t*){std::abort();return true;},[](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){return false;});});
 std::this_thread::sleep_for(std::chrono::milliseconds(3));assert(gateCall(3,&owner,ready.id,cap.epoch,cap.serial,0,0,50000000).status==0);assert(!off.get());
 auto log=frameLog();assert(log.find("\"outcome\":\"disabled\"")!=std::string::npos&&log.find("\"gate_wait_ns\":0")==std::string::npos);std::cout<<"GATE_TRACE "<<log<<"\n";
 // Faulted Ready lease can consume a frame's original65ms, never become an
 // uncounted OFF bypass, nor receive a new start after the gate is released.
 cap=gateCall(0,&owner);ready=gateCall(1,&owner,0,cap.epoch,cap.serial,0,1,200000000);assert(ready.status==0);
 auto beforeRequests=bridge().metrics.requests.load(),beforeFallback=bridge().metrics.fallback.load();
 const int64_t start=nowNs();assert(!bridge().process(4,4,0,702,0,[](uint8_t*){std::abort();return true;},[](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){return false;}));
 log=frameLog();assert(nowNs()-start>=65000000); // Below compares budget separately to allow call-entry microseconds.
 assert(log.find("\"outcome\":\"switch_gate_timeout\"")!=std::string::npos&&bridge().metrics.requests==beforeRequests+1&&bridge().metrics.fallback==beforeFallback+1);std::cout<<"GATE_TRACE "<<log<<"\n";
 assert(gateCall(3,&owner,ready.id,cap.epoch,cap.serial,0,1,200000000).status==0);
 // Drain timeout does not recycle an Expired slot or authorize a writer.
 {std::lock_guard lock(c->mutex);c->slots[0].state=State::Expired;}
 cap=gateCall(0,&owner);assert(gateCall(1,&owner,0,cap.epoch,cap.serial,0,1,2000000).status==-3);assert(!bridge().gateActive&&c->slots[0].state==State::Expired);
 {std::lock_guard lock(c->mutex);c->slots[0].state=State::Free;}
 cap=gateCall(0,&owner);ready=gateCall(1,&owner,0,cap.epoch,cap.serial,0,1,2000000);assert(ready.status==0);std::this_thread::sleep_for(std::chrono::milliseconds(3));
 assert(gateCall(2,&owner,ready.id,cap.epoch,cap.serial,0,1,2000000).status==-6&&!bridge().gateActive);
 // Late setter is a real configuration mutation; no protocol claim hides it.
 fakeEnabled=true;fakeGeneration++;assert(gateCall(2,&owner,ready.id,cap.epoch,cap.serial,0,1,2000000).status==-6);
 cap=gateCall(0,&owner);ready=gateCall(1,&owner,0,cap.epoch,cap.serial,1,0,50000000);assert(ready.status==0);c->disconnect();assert(gateCall(2,&owner,ready.id,cap.epoch,cap.serial,1,0,50000000).status==-6&&!bridge().gateActive);
 fakeFrameTrace=false;frameLogCount=0;connect();fakeCallingSid=kProcessorSid;
 std::cout<<"Switch gate passed: stale/owner/SID/UID/PID/drain/death/disconnect/expired slot/timeout/late setter/status20/nonblocking hint/original-budget traces\n";
}

void lateOffAfterAdmissionTests(){
 for(bool pending:{false,true}){
  auto c=connect(kStillProtocolVersion);fakeEnabled=false;bridge().cloudInvalidationPending=pending;
  fakeFrameTrace=true;freshConfigObserved=false;
  auto requests=bridge().metrics.requests.load(),fallbacks=bridge().metrics.fallback.load(),timeouts=bridge().metrics.timeout.load();
  std::unique_lock cloudLock(c->mutex);
  auto late=std::async(std::launch::async,[&]{signalFreshConfig=true;return bridge().process(4,4,0,pending?811:810,0,[](uint8_t*){std::abort();return true;},[](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){std::abort();return true;});});
  const int64_t until=nowNs()+1000000000;
  while(!freshConfigObserved&&nowNs()<until)std::this_thread::yield();assert(freshConfigObserved);
  // Both pending-cloud cleanup and the final OFF cleanup may wait on this
  // mutex after admission. Neither may turn a late frame into an OFF bypass.
  std::this_thread::sleep_for(std::chrono::milliseconds(75));cloudLock.unlock();assert(!late.get());
  auto log=frameLog();assert(log.find("\"outcome\":\"switch_gate_timeout\"")!=std::string::npos);
  assert(log.find("\"counted_request\":true")!=std::string::npos);
  assert(bridge().metrics.requests==requests+1&&bridge().metrics.fallback==fallbacks+1&&bridge().metrics.timeout==timeouts+1);
  assertNumber(log,"sequence",0);assertNumber(log,"epoch",77);assertNumber(log,"service_status",-1);
  std::cout<<"LATE_OFF_TRACE "<<log<<"\n";
 }
 fakeFrameTrace=false;frameLogCount=0;connect();
 std::cout<<"Late OFF final check passed: pending-cloud and final-OFF locks preserve real65ms deadline/counts\n";
}

int main() {
 fakeNotify=[](const AParcel* p){auto f=parse(p);auto callback=handler;callback(f);};
 gateTests();
 lateOffAfterAdmissionTests();
 // UID 0 alone cannot attach a pool or complete a frame. Missing/wrong SID
 // must be rejected before reading even an empty parcel; status stays usable
 // by the separate administrative root controller.
 AParcel sidInput,sidOutput;
 for(const char* sid:{"u:r:su:s0", "u:r:shell:s0", static_cast<const char*>(nullptr)}){
  fakeCallingSid=sid;
  assert(transact(nullptr,1,&sidInput,&sidOutput)==STATUS_PERMISSION_DENIED);
  assert(transact(nullptr,2,&sidInput,&sidOutput)==STATUS_PERMISSION_DENIED);
  assert(sidInput.cursor==0&&sidOutput.bytes.empty());
 }
 fakeCallingSid="u:r:su:s0";
 assert(transact(nullptr,3,&sidInput,&sidOutput)==STATUS_OK);
 fakeCallingSid=kProcessorSid;
 assert(transact(nullptr,999,&sidInput,&sidOutput)==STATUS_UNKNOWN_TRANSACTION);
 // Inject real operator-new failures at make_shared, each scratch vector and
 // DeathCookie. Production catches them before crossing the Binder callback.
 auto c=connect();auto previous=c;const int initialMappings=liveMappings.load();
 char fileName[]="/tmp/taku-ai-attach-XXXXXX";int sourceFd=mkstemp(fileName);
 assert(sourceFd>=0&&ftruncate(sourceFd,kPoolBytes)==0);unlink(fileName);
 for(int failAt=0;failAt<7;++failAt){
  AParcel input,output;input.bytes.reserve(128);output.bytes.reserve(8);
  int receivedFd=dup(sourceFd);assert(receivedFd>=0);
  AParcel_writeInt32(&input,1);AParcel_writeInt64(&input,100);
  writeValue(&input,AIBinder_new(nullptr,nullptr));AParcel_writeInt32(&input,kPoolBytes);writeValue(&input,receivedFd);
  int failures=injectedAllocationFailures.load();failAllocationAfter=failAt;
  assert(transact(nullptr,1,&input,&output)==STATUS_OK);failAllocationAfter=-1;
  int32_t result=0;assert(!AParcel_readInt32(&output,&result)&&result==-4);
  assert(injectedAllocationFailures.load()==failures+1&&bridge().active==previous);
  assert(fcntl(receivedFd,F_GETFD)==-1&&errno==EBADF&&liveMappings.load()==initialMappings);
  assert(c->alive);for(auto& slot:c->slots)assert(slot.state==State::Free);
 }
 close(sourceFd);
 // Both wire layouts retain exact FD-size validation. A bad attach never
 // replaces the live connection; legacy services retain their 720p bound.
 assert(attachPool(kStillProtocolVersion,kStillPoolBytes,kStillPoolBytes-4)==-1);
 assert(bridge().active==previous&&previous->alive);
 assert(attachPool(kProtocolVersion,kStillPoolBytes,kStillPoolBytes)==-1);
 assert(attachPool(99,kPoolBytes,kPoolBytes)==-1);
 assert(attachPool(kProtocolVersion,kPoolBytes,kPoolBytes)==0);
 auto legacy=bridge().active;
 assert(legacy->protocolVersion==kProtocolVersion&&legacy->poolBytes==kPoolBytes&&legacy->frameBytes==kFrameBytes&&legacy->maxHeight==720);
 std::vector<uint8_t> stillPixels(size_t(kMaxWidth)*kStillMaxHeight*4+16,0x42);
 const size_t stillBytes=stillPixels.size()-16;
 assert(!processRgba(stillPixels.data(),kMaxWidth*4,stillBytes,kMaxWidth,kStillMaxHeight,1,123,5));
 for(auto p:stillPixels)assert(p==0x42);
 assert(attachPool(kStillProtocolVersion,kStillPoolBytes,kStillPoolBytes)==0);
 auto large=bridge().active;
 assert(large->protocolVersion==kStillProtocolVersion&&large->poolBytes==kStillPoolBytes&&large->frameBytes==kStillFrameBytes&&large->maxHeight==960);
 assert(large->input(2)==static_cast<uint8_t*>(large->mapping)+size_t(4)*kStillFrameBytes);
 assert(large->output(2)+kStillFrameBytes==static_cast<uint8_t*>(large->mapping)+kStillPoolBytes);
 handler=[&](Frame f){
  assert(f.width==kMaxWidth&&f.height==kStillMaxHeight);
  std::memset(large->output(f.slot),0x91,stillBytes);finish(f);
 };
 assert(processRgba(stillPixels.data(),kMaxWidth*4,stillBytes,kMaxWidth,kStillMaxHeight,1,123,5));
 for(size_t i=0;i<stillBytes;++i)assert(stillPixels[i]==0x91);
 for(size_t i=stillBytes;i<stillPixels.size();++i)assert(stillPixels[i]==0x42);
 std::vector<uint8_t> oversized(size_t(kMaxWidth)*(kStillMaxHeight+2)*4,0x42);
 assert(!processRgba(oversized.data(),kMaxWidth*4,oversized.size(),kMaxWidth,kStillMaxHeight+2,1,123,5));
 for(auto p:oversized)assert(p==0x42);
 c=connect();
 constexpr size_t width=16,height=8,stride=width*4+9,capacity=height*stride;
 std::array<uint8_t,capacity+16> pixels;pixels.fill(0x42);
 auto reset=[&]{pixels.fill(0x42);};
 auto run=[&]{return processRgba(pixels.data(),stride,capacity,width,height,1,123,5);};
 handler=[&](Frame f){assert(f.camera==1&&f.frame==123&&f.stream==5&&f.rotation==0&&f.mirror==0);std::memset(c->output(f.slot),0x91,width*height*4);finish(f);};
 assert(run());
 for(size_t row=0;row<height;++row){for(size_t x=0;x<width*4;++x)assert(pixels[row*stride+x]==0x91);for(size_t x=width*4;x<stride;++x)assert(pixels[row*stride+x]==0x42);}
 for(size_t x=capacity;x<pixels.size();++x)assert(pixels[x]==0x42);
 // A deque may retain capacity, so keep arming the actual thread-local global
 // allocator until the next push requires a block. The worker's allocator is
 // separate. A failed enqueue must publish no request and restore every slot.
 bool queueFailure=false;
 for(int attempt=0;attempt<2000&&!queueFailure;++attempt){
  reset();auto failed=bridge().metrics.failed.load(),sent=bridge().metrics.submitted.load();
  auto fallback=bridge().metrics.fallback.load(),applied=bridge().metrics.applied.load();
  auto failures=injectedAllocationFailures.load();failAllocationAfter=0;
  bool result=run();failAllocationAfter=-1;
  queueFailure=injectedAllocationFailures.load()>failures;
  if(queueFailure){
   assert(!result&&bridge().metrics.failed.load()==failed+1&&bridge().metrics.submitted.load()==sent);
   assert(bridge().metrics.fallback.load()==fallback+1&&bridge().metrics.applied.load()==applied);
   for(auto p:pixels)assert(p==0x42);
   std::lock_guard lock(c->mutex);for(auto& slot:c->slots)assert(slot.state==State::Free);
  }else assert(result);
 }
 assert(queueFailure);reset();
 // Three wrong completions retire three slots; busy bypass is immediate and raw.
 reset();handler=[&](Frame f){retired.push_back(f);f.sequence++;finish(f);};
 for(int i=0;i<3;++i){auto at=Clock::now();assert(!run());assert(Clock::now()-at<std::chrono::milliseconds(100));for(auto p:pixels)assert(p==0x42);}
 auto at=Clock::now();assert(!run());assert(Clock::now()-at<std::chrono::milliseconds(10));assert(retired.size()==3);
 for(const auto& f:retired)finish(f,2);
 for(auto& slot:c->slots)assert(slot.state==State::Free);
 // Correct completion with failed status cannot write output.
 handler=[&](Frame f){std::memset(c->output(f.slot),0x99,width*height*4);finish(f,2);};
 assert(!run());for(auto p:pixels)assert(p==0x42);
 // A configuration serial change invalidates an otherwise successful frame.
 handler=[&](Frame f){fakeGeneration++;finish(f);};assert(!run());for(auto p:pixels)assert(p==0x42);
 // The callback can disconnect a pending connection; wait wakes without 65ms delay.
 handler=[&](Frame){c->disconnect();};at=Clock::now();assert(!run());assert(Clock::now()-at<std::chrono::milliseconds(30));
 // No service also leaves bytes unchanged; no camera error or stale replacement.
 {std::lock_guard lock(bridge().mutex);bridge().active.reset();}
 assert(!run());for(auto p:pixels)assert(p==0x42);
 // Unsupported dimensions and invalid capacity are rejected before any write.
 assert(!processRgba(pixels.data(),stride,2,width,height,1,123,5));
 auto& m=bridge().metrics;assert(m.rejected.load()==3&&m.busy.load()==1&&m.applied.load()>=1);
 assert(m.fallback.load()+m.applied.load()==m.finished.load());
 // An explicit still marker is required: neither a v2 pool alone nor the
 // JPEG marker on a legacy v1 processor can extend the original 65 ms bound.
 for(int version:{kProtocolVersion,kStillProtocolVersion}){
  c=connect(version);
  for(bool jpeg:{false,true}){
   const int64_t expected=jpeg&&version==kStillProtocolVersion?kStillDeadlineNs:kDeadlineNs;
   handler=[&](Frame f){assert(f.deadline-f.copied==expected);finish(f);};
   const auto prior=jpegLogs.size();bool copied=false;
   assert(bridge().process(width,height,1,123,5,[](uint8_t*){return true;},
    [&](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){assert(jpegLogs.size()==prior);copied=true;return true;},jpeg));
   assert(copied&&jpegLogs.size()==prior+(jpeg?1:0));
  }
 }
 // A real 85 ms processing interval succeeds for marked v2 JPEG only.
 // Legacy JPEG and v2 video still time out without calling the output copy.
 for(int version:{kProtocolVersion,kStillProtocolVersion})for(bool jpeg:{false,true}){
  c=connect(version);std::promise<void> completed;auto done=completed.get_future();
  handler=[&](Frame f){std::this_thread::sleep_for(std::chrono::milliseconds(85));finish(f);completed.set_value();};
  bool copied=false;
  bool applied=bridge().process(width,height,1,124,7,[](uint8_t*){return true;},
   [&](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){copied=true;return true;},jpeg);
  assert(applied==(jpeg&&version==kStillProtocolVersion)&&copied==applied);
  assert(done.wait_for(std::chrono::seconds(1))==std::future_status::ready);
 }
 // Exercise the actual YUV staging write with padded planes. The libyuv
 // conversion itself is an explicit test double; bridge copy/guards are real.
 c=connect(kStillProtocolVersion);
 std::array<uint8_t,(width+3)*height> yPlane;
 std::array<uint8_t,(width/2+3)*(height/2)> uPlane,vPlane;
 auto resetYuv=[&]{yPlane.fill(0x42);uPlane.fill(0x42);vPlane.fill(0x42);};
 resetYuv();android_ycbcr layout{yPlane.data(),uPlane.data(),vPlane.data(),width+3,width/2+3,1};
 libyuv::inputConversionSucceeds=true;libyuv::outputConversionSucceeds=true;
 Frame jpegIdentity{};
 handler=[&](Frame f){jpegIdentity=f;assert(f.deadline-f.copied==kStillDeadlineNs);std::memset(c->output(f.slot),0x91,width*height*4);finish(f);};
 assert(processYuv(layout,width,height,1,125,9,true));
 for(size_t row=0;row<height;++row)for(size_t col=0;col<width+3;++col)assert(yPlane[row*(width+3)+col]==(col<width?0x91:0x42));
 for(size_t row=0;row<height/2;++row)for(size_t col=0;col<width/2+3;++col){assert(uPlane[row*(width/2+3)+col]==(col<width/2?0x91:0x42));assert(vPlane[row*(width/2+3)+col]==(col<width/2?0x91:0x42));}
 auto proof=jpegLog();assert(proof.find("\"status\":\"applied\",\"applied\":true")!=std::string::npos);
 assertNumber(proof,"frame_id",jpegIdentity.sequence);assertNumber(proof,"timestamp_ns",jpegIdentity.copied);
 assertNumber(proof,"deadline_ns",jpegIdentity.deadline);assertNumber(proof,"stream_id",9);
 // A completed service result with failed YUV conversion must log fallback
 // and leave every destination byte intact. Completion alone is never proof.
 resetYuv();libyuv::outputConversionSucceeds=false;
 assert(!processYuv(layout,width,height,1,126,9,true));
 for(auto p:yPlane)assert(p==0x42);for(auto p:uPlane)assert(p==0x42);for(auto p:vPlane)assert(p==0x42);
 assert(jpegLog().find("\"status\":\"fallback\",\"applied\":false")!=std::string::npos);
 // Fill failure and unsupported layout both emit a per-JPEG fallback.
 libyuv::inputConversionSucceeds=false;
 assert(!processYuv(layout,width,height,1,127,9,true));
 auto invalid=layout;invalid.y=nullptr;
 assert(!processYuv(invalid,width,height,1,128,9,true));assertNumber(jpegLog(),"frame_id",0);
 {std::lock_guard lock(bridge().mutex);bridge().active.reset();}
 libyuv::inputConversionSucceeds=true;
 assert(!processYuv(layout,width,height,1,129,9,true));assertNumber(jpegLog(),"frame_id",0);
 logJpegBypass(width,height,1,130,9);
 assert(jpegLog().find("\"event\":\"jpeg_bypass\"")!=std::string::npos);
 for(const auto& proof:jpegLogs)std::cout<<"JPEG_PROOF "<<proof<<"\n";
 // Cloud continuity runs the production process/copy path, not a policy
 // simulation. Raw inputs are 0x42 and cloud clothes are 0x91; row padding
 // and capacity guards must remain untouched on both direct and held output.
 auto cloudPixels=[&](bool applied){
  for(size_t row=0;row<height;++row)for(size_t col=0;col<stride;++col)
   assert(pixels[row*stride+col]==((applied&&col<width*4)?0x91:0x42));
  for(size_t col=capacity;col<pixels.size();++col)assert(pixels[col]==0x42);
 };
 auto seedCloud=[&](int64_t validUntil){
  reset();handler=[&,validUntil](Frame f){std::memset(c->output(f.slot),0x91,width*height*4);finish(f,kCloudAppliedStatus,validUntil);};
  assert(run());cloudPixels(true);
  std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==validUntil);
 };
 c=connect();seedCloud(nowNs()+800000000);
 int64_t originalExpiry=cloudExpiry(c);
 reset();std::promise<void> slowCompleted;auto slowDone=slowCompleted.get_future();
 handler=[&](Frame f){std::this_thread::sleep_for(std::chrono::milliseconds(85));
  std::memset(c->output(f.slot),0x91,width*height*4);finish(f,kCloudAppliedStatus,originalExpiry);slowCompleted.set_value();};
 at=Clock::now();assert(run());assert(Clock::now()-at<std::chrono::milliseconds(100));cloudPixels(true);
 assert(slowDone.wait_for(std::chrono::seconds(1))==std::future_status::ready);
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==originalExpiry);}
 // Three genuine expired slots then slot-busy retain the last garment frame.
 // Neither repeated copies nor an acknowledged late cloud result extends age.
 retired.clear();handler=[&](Frame f){retired.push_back(f);f.sequence++;finish(f);};
 for(int i=0;i<3;++i){reset();assert(run());cloudPixels(true);}
 reset();at=Clock::now();assert(run());assert(Clock::now()-at<std::chrono::milliseconds(10));cloudPixels(true);
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==originalExpiry);}
 for(const auto& f:retired)finish(f,kCloudAppliedStatus,originalExpiry);
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==originalExpiry);for(auto& slot:c->slots)assert(slot.state==State::Free);}
 // Old-model/ordinary effect success can never create or keep a cloud cache.
 reset();handler=[&](Frame f){std::memset(c->output(f.slot),0x91,width*height*4);finish(f,0);};assert(run());
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==0);}
 reset();handler=[&](Frame f){finish(f,2);};assert(!run());cloudPixels(false);
 // A real freshness deadline is not extended even if the processor keeps
 // injecting that same remote output. After expiry, a failure returns raw.
 seedCloud(nowNs()+110000000);originalExpiry=cloudExpiry(c);
 seedCloud(originalExpiry);std::this_thread::sleep_for(std::chrono::milliseconds(130));
 reset();handler=[&](Frame f){finish(f,2);};assert(!run());cloudPixels(false);
 assert(bridge().metrics.cloudExpired.load()>=1);
 // OFF invalidates without requiring a processing call, before old cloud
 // completion can be used. A new generation cannot revive earlier pixels.
 seedCloud(nowNs()+800000000);fakeEnabled=false;assert(!requested());
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==0);}
 reset();assert(!run());cloudPixels(false);fakeEnabled=true;fakeGeneration++;
 handler=[&](Frame f){finish(f,2);};assert(!run());cloudPixels(false);
 seedCloud(nowNs()+800000000);fakeGeneration++;reset();
 handler=[&](Frame f){finish(f,2);};assert(!run());cloudPixels(false);
 // A replaced authenticated connection owns a different bounded cache even
 // when its camera/stream and test epoch happen to match the old values.
 seedCloud(nowNs()+800000000);auto oldConnection=c;c=connect();
 assert(!oldConnection->alive&&allCloudEmpty(oldConnection));
 reset();handler=[&](Frame f){finish(f,2);};assert(!run());cloudPixels(false);
 // A different stream or dimension cannot consume the cached garment frame.
 seedCloud(nowNs()+800000000);reset();handler=[&](Frame f){finish(f,2);};
 assert(!processRgba(pixels.data(),stride,capacity,width,height,1,124,6));cloudPixels(false);
 seedCloud(nowNs()+800000000);reset();handler=[&](Frame f){finish(f,2);};
 assert(!processRgba(pixels.data(),stride,capacity,width-2,height,1,124,5));cloudPixels(false);
 // A valid completion from an older segment may finish its own still-live
 // slot, but must not seed continuity after its stream dimensions changed.
 c=connect();std::promise<Frame> oldDispatched;auto dispatched=oldDispatched.get_future();
 std::array<uint8_t,capacity+16> oldPixels;oldPixels.fill(0x42);
 handler=[&](Frame f){if(f.width==width)oldDispatched.set_value(f);else{std::memset(c->output(f.slot),0x42,f.width*f.height*4);finish(f);}};
 auto oldWork=std::async(std::launch::async,[&]{return processRgba(oldPixels.data(),stride,capacity,width,height,1,125,5);});
 assert(dispatched.wait_for(std::chrono::seconds(1))==std::future_status::ready);auto oldFrame=dispatched.get();
 reset();assert(processRgba(pixels.data(),stride,capacity,width-2,height,1,126,5));cloudPixels(false);
 std::memset(c->output(oldFrame.slot),0x91,width*height*4);finish(oldFrame,kCloudAppliedStatus,nowNs()+800000000);
 assert(oldWork.wait_for(std::chrono::seconds(1))==std::future_status::ready);oldWork.get();
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==0);}
 reset();handler=[&](Frame f){finish(f,2);};assert(!run());cloudPixels(false);
 // Completion opt-in is exact: unknown status, missing cloud extension or
 // trailing fields on legacy success are rejected without consuming the slot.
 // A normal failure acknowledgement then releases each malformed request.
 auto malformed=[&](Frame f,int status,bool extension,bool trailing){
  AParcel p;AParcel_writeInt64(&p,f.epoch);AParcel_writeInt32(&p,f.slot);
  AParcel_writeInt64(&p,f.sequence);AParcel_writeInt64(&p,f.generation);
  AParcel_writeInt32(&p,f.width);AParcel_writeInt32(&p,f.height);AParcel_writeInt32(&p,f.format);
  AParcel_writeInt64(&p,f.copied);AParcel_writeInt32(&p,status);
  if(extension)AParcel_writeInt64(&p,nowNs()+800000000);if(trailing)AParcel_writeInt32(&p,42);
  assert(bridge().complete(&p)==STATUS_BAD_VALUE);finish(f,2);
 };
 for(int variant=0;variant<3;++variant){reset();handler=[&,variant](Frame f){malformed(f,variant==0?99:variant==1?kCloudAppliedStatus:0,false,variant==2);};assert(!run());cloudPixels(false);}
 // Authenticated but nonsensical expiry is a failed frame, not unbounded hold.
 reset();handler=[&](Frame f){finish(f,kCloudAppliedStatus,nowNs()+kCloudHoldNs+100000000);};assert(!run());cloudPixels(false);
 // The same cloud hold path goes through the actual padded YUV copier;
 // the libyuv math alone remains the explicit test double described above.
 c=connect(kStillProtocolVersion);resetYuv();libyuv::inputConversionSucceeds=true;libyuv::outputConversionSucceeds=true;
 const auto yuvExpiry=nowNs()+800000000;
 handler=[&](Frame f){std::memset(c->output(f.slot),0x91,width*height*4);finish(f,kCloudAppliedStatus,yuvExpiry);};
 assert(processYuv(layout,width,height,1,127,5));resetYuv();handler=[&](Frame f){finish(f,2);};
 assert(processYuv(layout,width,height,1,128,5));
 for(size_t row=0;row<height;++row)for(size_t col=0;col<width+3;++col)assert(yPlane[row*(width+3)+col]==(col<width?0x91:0x42));
 for(size_t row=0;row<height/2;++row)for(size_t col=0;col<width/2+3;++col){assert(uPlane[row*(width/2+3)+col]==(col<width/2?0x91:0x42));assert(vPlane[row*(width/2+3)+col]==(col<width/2?0x91:0x42));}
 {std::lock_guard lock(c->mutex);assert(cloudExpiry(c)==yuvExpiry);}
 // Detach invalidates cached pixels and wakes any waiter; no new connection
 // is required for the next request to choose the raw fail-open output.
 seedCloud(nowNs()+800000000);AParcel detachInput,detachOutput;AParcel_writeInt64(&detachInput,c->epoch);
 assert(bridge().detach(&detachInput,&detachOutput)==STATUS_OK&&!c->alive&&cloudExpiry(c)==0);
 reset();assert(!run());cloudPixels(false);
 // Preview/encoder alternate without clearing one another's cache. Each
 // stream has distinct synthetic pixels, so accidental cross-use is visible.
 static_assert(kCloudCacheSlots==2&&kCloudMaxCacheBytes==9830400);
 auto runStream=[&](int stream,int frameWidth=width,int camera=1){
  return processRgba(pixels.data(),stride,capacity,frameWidth,height,camera,130,stream);
 };
 auto checkByte=[&](uint8_t value,int frameWidth=width){
  for(size_t row=0;row<height;++row)for(size_t col=0;col<stride;++col)
   assert(pixels[row*stride+col]==(col<size_t(frameWidth)*4?value:0x42));
  for(size_t col=capacity;col<pixels.size();++col)assert(pixels[col]==0x42);
 };
 auto seedStream=[&](int stream,uint8_t value,int64_t until){
  reset();handler=[&,value,until](Frame f){std::memset(c->output(f.slot),value,f.width*f.height*4);finish(f,kCloudAppliedStatus,until);};
  assert(runStream(stream));checkByte(value);assert(cloudExpiry(c,stream)==until);
 };
 c=connect();int64_t dualExpiry=nowNs()+900000000;
 seedStream(5,0x91,dualExpiry);seedStream(6,0xa6,dualExpiry);
 size_t cacheBytes=0;for(const auto& cache:c->cloudCaches){assert(cache.pixels.size()==size_t(c->frameBytes));cacheBytes+=cache.pixels.size();}
 assert(cacheBytes==size_t(kCloudCacheSlots)*c->frameBytes&&cacheBytes<=size_t(kCloudMaxCacheBytes));
 std::promise<void> dualSlowCompleted;auto dualSlowDone=dualSlowCompleted.get_future();int slowCount=0;
 handler=[&](Frame f){std::this_thread::sleep_for(std::chrono::milliseconds(85));
  std::memset(c->output(f.slot),f.stream==5?0x91:0xa6,f.width*f.height*4);
  finish(f,kCloudAppliedStatus,dualExpiry);if(++slowCount==2)dualSlowCompleted.set_value();};
 reset();assert(runStream(5));checkByte(0x91);reset();assert(runStream(6));checkByte(0xa6);
 assert(dualSlowDone.wait_for(std::chrono::seconds(1))==std::future_status::ready);
 assert(cloudExpiry(c,5)==dualExpiry&&cloudExpiry(c,6)==dualExpiry);
 // Retire all three real HAL slots while alternating streams. Busy cache
 // hits are immediate, retain the corresponding image and allocate nothing.
 retired.clear();handler=[&](Frame f){retired.push_back(f);f.sequence++;finish(f);};
 for(int stream:{5,6,5}){reset();assert(runStream(stream));checkByte(stream==5?0x91:0xa6);}
 for(int stream:{6,5}){
  reset();const auto allocationFailures=injectedAllocationFailures.load();failAllocationAfter=0;
  at=Clock::now();assert(runStream(stream));failAllocationAfter=-1;
  assert(injectedAllocationFailures.load()==allocationFailures&&Clock::now()-at<std::chrono::milliseconds(10));
  checkByte(stream==5?0x91:0xa6);
 }
 for(const auto& f:retired)finish(f,2);
 assert(cloudExpiry(c,5)==dualExpiry&&cloudExpiry(c,6)==dualExpiry);
 // A normal stream-6 effect clears only stream 6; stream 5 is still dressed.
 reset();handler=[&](Frame f){std::memset(c->output(f.slot),0x42,f.width*f.height*4);finish(f,0);};
 assert(runStream(6));cloudPixels(false);assert(cloudExpiry(c,6)==0&&cloudExpiry(c,5)==dualExpiry);
 reset();handler=[&](Frame f){finish(f,2);};assert(runStream(5));checkByte(0x91);
 // Reconfiguring stream 5 cannot reuse its old size and does not affect 6.
 seedStream(6,0xa6,dualExpiry);reset();handler=[&](Frame f){finish(f,2);};
 assert(!runStream(5,width-2));cloudPixels(false);assert(cloudExpiry(c,5)==0&&cloudExpiry(c,6)==dualExpiry);
 reset();assert(runStream(6));checkByte(0xa6);reset();assert(!runStream(5));cloudPixels(false);
 // A third stream evicts LRU, never either stream at random, never grows the
 // memory bound, and does not allow a later miss to borrow its victim's image.
 c=connect();dualExpiry=nowNs()+800000000;seedStream(5,0x91,dualExpiry);seedStream(6,0xa6,dualExpiry);
 reset();handler=[&](Frame f){finish(f,2);};assert(runStream(5));checkByte(0x91); // 6 is LRU.
 seedStream(7,0xb7,dualExpiry);assert(cloudExpiry(c,6)==0&&cloudExpiry(c,5)==dualExpiry&&cloudExpiry(c,7)==dualExpiry);
 reset();handler=[&](Frame f){finish(f,2);};assert(runStream(5));checkByte(0x91);reset();assert(runStream(7));checkByte(0xb7);
 reset();assert(!runStream(6));cloudPixels(false);
 cacheBytes=0;for(const auto& cache:c->cloudCaches)cacheBytes+=cache.pixels.size();assert(cacheBytes<=size_t(kCloudMaxCacheBytes));
 // Late stream-5 callback after eviction AND reuse of its original cache slot
 // still cannot seed it: index, identity AND incarnation must all match.
 c=connect();dualExpiry=nowNs()+800000000;std::promise<Frame> evictedDispatched;
 auto evictedFuture=evictedDispatched.get_future();bool capturedOld=false;oldPixels.fill(0x42);
 handler=[&](Frame f){
  if(f.stream==5&&!capturedOld){capturedOld=true;evictedDispatched.set_value(f);return;}
  if(f.stream==5){finish(f,2);return;}
  std::memset(c->output(f.slot),f.stream==6?0xa6:0xb7,f.width*f.height*4);finish(f,kCloudAppliedStatus,dualExpiry);
 };
 auto evictedWork=std::async(std::launch::async,[&]{return processRgba(oldPixels.data(),stride,capacity,width,height,1,131,5);});
 assert(evictedFuture.wait_for(std::chrono::seconds(1))==std::future_status::ready);auto evictedFrame=evictedFuture.get();
 reset();assert(runStream(6));checkByte(0xa6);reset();assert(runStream(7));checkByte(0xb7);
 reset();assert(runStream(6));checkByte(0xa6); // 7 now LRU, occupying original stream-5 cache slot.
 reset();assert(!runStream(5));cloudPixels(false);assert(cloudExpiry(c,5)==0&&cloudExpiry(c,6)==dualExpiry);
 std::memset(c->output(evictedFrame.slot),0x91,width*height*4);finish(evictedFrame,kCloudAppliedStatus,dualExpiry);
 assert(evictedWork.wait_for(std::chrono::seconds(1))==std::future_status::ready);evictedWork.get();
 assert(cloudExpiry(c,5)==0&&cloudExpiry(c,6)==dualExpiry);
 // An earlier ordinary completion in the same stream also cannot erase a
 // newer cloud cache merely because asynchronous callbacks finished out of order.
 c=connect();std::promise<Frame> ordinaryDispatched;auto ordinaryFuture=ordinaryDispatched.get_future();oldPixels.fill(0x42);
 handler=[&](Frame f){ordinaryDispatched.set_value(f);};
 auto ordinaryWork=std::async(std::launch::async,[&]{return processRgba(oldPixels.data(),stride,capacity,width,height,1,132,5);});
 assert(ordinaryFuture.wait_for(std::chrono::seconds(1))==std::future_status::ready);auto ordinaryFrame=ordinaryFuture.get();
 dualExpiry=nowNs()+800000000;seedStream(5,0x91,dualExpiry);
 std::memset(c->output(ordinaryFrame.slot),0x42,width*height*4);finish(ordinaryFrame,0);
 assert(ordinaryWork.wait_for(std::chrono::seconds(1))==std::future_status::ready);ordinaryWork.get();assert(cloudExpiry(c,5)==dualExpiry);
 reset();handler=[&](Frame f){finish(f,2);};assert(runStream(5));checkByte(0x91);
 // Expiring only one stream preserves the other; context changes clear both.
 c=connect();seedStream(5,0x91,nowNs()+90000000);dualExpiry=nowNs()+800000000;seedStream(6,0xa6,dualExpiry);
 std::this_thread::sleep_for(std::chrono::milliseconds(110));reset();handler=[&](Frame f){finish(f,2);};
 assert(!runStream(5));cloudPixels(false);reset();assert(runStream(6));checkByte(0xa6);assert(cloudExpiry(c,6)==dualExpiry);
 seedStream(5,0x91,nowNs()+800000000);fakeEnabled=false;assert(!requested()&&allCloudEmpty(c));fakeEnabled=true;fakeGeneration++;
 seedStream(5,0x91,nowNs()+800000000);seedStream(6,0xa6,nowNs()+800000000);fakeGeneration++;
 reset();handler=[&](Frame f){finish(f,2);};assert(!runStream(5)&&allCloudEmpty(c));cloudPixels(false);
 seedStream(5,0x91,nowNs()+800000000);seedStream(6,0xa6,nowNs()+800000000);
 reset();handler=[&](Frame f){finish(f,2);};assert(!runStream(5,width,0)&&allCloudEmpty(c));cloudPixels(false);
 seedStream(5,0x91,nowNs()+800000000);seedStream(6,0xa6,nowNs()+800000000);oldConnection=c;c=connect();
 assert(!oldConnection->alive&&allCloudEmpty(oldConnection)&&allCloudEmpty(c));
 seedStream(5,0x91,nowNs()+800000000);seedStream(6,0xa6,nowNs()+800000000);
 AParcel dualDetach,dualDetachOut;AParcel_writeInt64(&dualDetach,c->epoch);assert(bridge().detach(&dualDetach,&dualDetachOut)==STATUS_OK&&allCloudEmpty(c));
 std::cout<<"Dual-stream continuity passed: interleaved preview/encoder 85ms timeout and 3-slot busy preserve distinct pixels without allocation; per-stream size/normal-result/expiry isolation; deterministic third-stream LRU eviction and same-slot old-callback rejection; camera/generation/OFF/epoch/detach clear both; fixed <=9830400-byte preallocated RGBA storage\n";
 std::cout<<"Cloud continuity passed: actual 85ms timeout and 3-slot busy keep 0x91 without raw 0x42; 1000ms original remote expiry never renewed; ordinary status0, OFF, generation, stream, dimension, late segment, epoch replacement and detach isolation; exact status4 expiry wire; no mapper pointer retention\n";
 // Disconnect must participate in the predicate mutex; otherwise a notify
 // between predicate evaluation and wait entry can be lost.
 auto d=std::make_shared<Connection>();std::promise<void> entered;
 auto enteredFuture=entered.get_future();std::unique_lock held(d->mutex);
 auto disconnected=std::async(std::launch::async,[&]{entered.set_value();d->disconnect();});
 enteredFuture.wait();assert(disconnected.wait_for(std::chrono::milliseconds(10))==std::future_status::timeout);
 held.unlock();assert(disconnected.wait_for(std::chrono::milliseconds(30))==std::future_status::ready);assert(!d->alive);
 // All production state/copy/allocator tests above ran with DEBUG disabled.
 assert(frameLogCount==0);
 fakeFrameTrace=true;c=connect(kStillProtocolVersion);int traceFrame=200;
 auto traceRun=[&]{return processRgba(pixels.data(),stride,capacity,width,height,1,traceFrame++,5);};
 auto oneTrace=[&](auto call,const char* reason,bool applied){
  const size_t before=frameLogCount;assert(call()==applied);assert(frameLogCount==before+1);
  auto row=frameLog();assert(row.find(std::string("\"outcome\":\"")+reason+"\"")!=std::string::npos);
  assert(row.find(applied?"\"applied\":true":"\"applied\":false")!=std::string::npos);return row;
 };
 handler=[&](Frame f){std::memset(c->output(f.slot),0x91,width*height*4);finish(f);};
 reset();auto traced=oneTrace(traceRun,"applied",true);checkByte(0x91);
 assertNumber(traced,"generation",fakeGeneration);assertNumber(traced,"epoch",c->epoch);assertNumber(traced,"service_status",0);
 oneTrace([&]{return processRgba(nullptr,stride,capacity,width,height,1,traceFrame++,5);},"invalid_rgba",false);
 oneTrace([&]{return processRgba(pixels.data(),stride,capacity,width-1,height,1,traceFrame++,5);},"invalid_dimensions",false);
 oneTrace([&]{return bridge().process(width,height,1,traceFrame++,5,[](uint8_t*){return false;},
  [](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){assert(false);return false;});},"input_failed",false);
 oneTrace([&]{return bridge().process(width,height,1,traceFrame++,5,[](uint8_t*){
  std::this_thread::sleep_for(std::chrono::milliseconds(70));return true;},
  [](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){assert(false);return false;});},"input_timeout",false);
 // Fixed test logger storage lets global operator-new fault injection also
 // prove enabled tracing adds no C++ allocation to the actual busy path.
 {std::lock_guard lock(c->mutex);for(auto& slot:c->slots)slot.state=State::Writing;}
 const size_t busyTraceBefore=frameLogCount;const auto allocBefore=injectedAllocationFailures.load();
 failAllocationAfter=0;assert(!traceRun());failAllocationAfter=-1;
 assert(injectedAllocationFailures.load()==allocBefore&&frameLogCount==busyTraceBefore+1);
 assert(frameLog().find("\"outcome\":\"busy\"")!=std::string::npos);
 {std::lock_guard lock(c->mutex);for(auto& slot:c->slots)slot.state=State::Free;}
 reset();handler=[&](Frame f){finish(f,2);};traced=oneTrace(traceRun,"service_error",false);cloudPixels(false);
 assertNumber(traced,"service_status",2);
 oneTrace([&]{return bridge().process(width,height,1,traceFrame++,5,[](uint8_t*){return true;},
  [](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){return false;});},"service_error",false);
 handler=[&](Frame f){finish(f);};
 oneTrace([&]{return bridge().process(width,height,1,traceFrame++,5,[](uint8_t*){return true;},
  [](const uint8_t*,std::vector<uint8_t>&,int64_t,int64_t){return false;});},"copy_failed",false);
 handler=[&](Frame f){fakeGeneration++;finish(f);};oneTrace(traceRun,"configuration_changed",false);
 c=connect(kStillProtocolVersion);std::promise<void> traceTimedOut;auto traceTimeoutDone=traceTimedOut.get_future();
 handler=[&](Frame f){std::this_thread::sleep_for(std::chrono::milliseconds(85));finish(f);traceTimedOut.set_value();};
 traced=oneTrace(traceRun,"timeout",false);assertNumber(traced,"service_status",-1);
 assert(traceTimeoutDone.wait_for(std::chrono::seconds(1))==std::future_status::ready);
 c=connect(kStillProtocolVersion);seedCloud(nowNs()+900000000);reset();handler=[&](Frame f){finish(f,2);};
 traced=oneTrace(traceRun,"cloud_held",true);cloudPixels(true);assertNumber(traced,"service_status",2);
 handler=[&](Frame){c->disconnect();};oneTrace(traceRun,"disconnected",false);
 {std::lock_guard lock(bridge().mutex);bridge().active.reset();}
 oneTrace(traceRun,"no_service",false);
 fakeEnabled=false;const auto requestsBefore=bridge().metrics.requests.load();
 traced=oneTrace(traceRun,"disabled",false);assert(bridge().metrics.requests.load()==requestsBefore);
 assert(traced.find("\"counted_request\":false")!=std::string::npos);
 c=connect(kStillProtocolVersion);libyuv::inputConversionSucceeds=true;libyuv::outputConversionSucceeds=true;
 handler=[&](Frame f){std::memset(c->output(f.slot),0x91,width*height*4);finish(f);};
 traced=oneTrace([&]{return processYuv(layout,width,height,1,traceFrame++,9,true);},"applied",true);
 auto jpegProof=jpegLog();
 // Applied JPEG trace shares the exact post-write clock sample, not a later
 // RAII/logging timestamp. Python verifies these identities as parsed JSON.
 std::cout<<"JPEG_TIE "<<jpegProof<<"\n";
 oneTrace([&]{return processYuv(invalid,width,height,1,traceFrame++,9,true);},"invalid_yuv",false);
 oneTrace([&]{logJpegBypass(width,height,1,traceFrame++,9);return false;},"disabled",false);
 for(size_t i=0;i<frameLogCount;i++)std::cout<<"FRAME_PROOF "<<frameLogs[i].data()<<"\n";
 fakeFrameTrace=false;const size_t disabledCount=frameLogCount;
 handler=[&](Frame f){finish(f);};traceRun();assert(frameLogCount==disabledCount);
 std::cout<<"Optional frame trace passed: disabled emits zero, exactly one terminal reason per attempt, unchanged service statuses, busy-path no allocation, generation and post-write JPEG identity\n";
 std::cout<<"Actual bridge logic passed: v1/v2 exact pool layouts, 1280x960 guarded copy, v2-only 250ms JPEG and legacy/video 65ms, actual YUV-copy JPEG proof, attach/deque allocator faults with FD/map/slot cleanup, disconnect predicate lock, identity, retired timeouts, bounded busy/death fallback, generation, failed status, RGBA padding/guards, exact decisions\n";
}
'''


def main():
    with tempfile.TemporaryDirectory(prefix="taku-ai-bridge-test-") as temp:
        work = Path(temp)
        includes = work / "include"
        includes.mkdir()
        (includes / "test-common.h").write_text(COMMON)
        for relative in ("android/binder_ibinder.h", "android/binder_auto_utils.h",
                         "android/binder_parcel.h", "android/binder_stability.h", "android/binder_ibinder_platform.h", "android/log.h",
                         "system/graphics.h", "sys/system_properties.h", "cutils/ashmem.h", "libyuv/convert.h",
                         "libyuv/convert_argb.h"):
            path = includes / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('#include "test-common.h"\n')
        harness = work / "test.cpp"
        harness.write_text(HARNESS)
        executable = work / "test"
        subprocess.run(["clang++", "-std=c++20", "-pthread", "-g", "-O1",
                        "-fsanitize=address,undefined", "-fno-omit-frame-pointer",
                        "-I" + str(includes), "-I" + str(HERE), str(harness),
                        "-o", str(executable)], check=True)
        environment = dict(os.environ, ASAN_OPTIONS="detect_leaks=0")
        result = subprocess.run([str(executable)], check=True, env=environment, timeout=15,
                                text=True, stdout=subprocess.PIPE)
        gate_traces = [json.loads(line.removeprefix('GATE_TRACE ')) for line in result.stdout.splitlines()
                       if line.startswith('GATE_TRACE ')]
        assert len(gate_traces) == 2
        for row in gate_traces:
            assert row['deadline_ns'] - row['copied_ns'] == 65000000
            assert row['finished_ns'] >= row['copied_ns'] + row['gate_wait_ns'] > row['copied_ns']
        assert gate_traces[0]['outcome'] == 'disabled' and gate_traces[0]['counted_request'] is False
        assert gate_traces[1]['outcome'] == 'switch_gate_timeout' and gate_traces[1]['counted_request'] is True
        late_off_traces = [json.loads(line.removeprefix('LATE_OFF_TRACE ')) for line in result.stdout.splitlines()
                           if line.startswith('LATE_OFF_TRACE ')]
        assert len(late_off_traces) == 2
        assert {row['frame_number'] for row in late_off_traces} == {810, 811}
        for row in late_off_traces:
            assert row['deadline_ns'] - row['copied_ns'] == 65000000
            assert row['finished_ns'] >= row['deadline_ns']
            assert row['counted_request'] is True and row['applied'] is False
            assert row['outcome'] == 'switch_gate_timeout'
            assert row['sequence'] == 0 and row['epoch'] > 0 and row['generation'] > 0
            assert row['service_status'] == -1 and row['jpeg'] is False
            assert row['gate_wait_ns'] == 0  # Delay is cleanup, not a held gate.
            assert all(row[key] == 0 for key in ('copy_in_ns', 'wait_ns', 'roundtrip_ns', 'copy_out_ns'))
        proofs = [json.loads(line.removeprefix('JPEG_PROOF ')) for line in result.stdout.splitlines()
                  if line.startswith('JPEG_PROOF ')]
        assert len(proofs) >= 9, 'JPEG success/failure/bypass proofs missing'
        for proof in proofs:
            assert all(name in proof for name in ('camera_id', 'frame_number', 'stream_id', 'width', 'height', 'status', 'applied'))
            if proof['event'] == 'jpeg_bypass':
                assert proof['status'] == 'bypass' and proof['applied'] is False
                continue
            assert proof['event'] == 'jpeg_result'
            assert all(isinstance(proof[name], int) for name in ('frame_id', 'timestamp_ns', 'deadline_ns', 'finished_ns'))
            assert proof['status'] == ('applied' if proof['applied'] else 'fallback')
            if proof['applied']:
                assert 0 < proof['timestamp_ns'] <= proof['finished_ns'] < proof['deadline_ns']
        traces = [json.loads(line.removeprefix('FRAME_PROOF ')) for line in result.stdout.splitlines()
                  if line.startswith('FRAME_PROOF ')]
        ties = [json.loads(line.removeprefix('JPEG_TIE ')) for line in result.stdout.splitlines()
                if line.startswith('JPEG_TIE ')]
        assert len(traces) >= 16 and len(ties) == 1
        reasons = {row['outcome'] for row in traces}
        assert {'applied', 'disabled', 'invalid_rgba', 'invalid_yuv', 'invalid_dimensions',
                'input_failed', 'input_timeout', 'busy', 'service_error', 'copy_failed',
                'configuration_changed', 'timeout', 'cloud_held', 'disconnected', 'no_service'} <= reasons
        for row in traces:
            assert row['event'] == 'frame_result' and row['outcome'] != 'unclassified'
            assert all(isinstance(row[key], int) for key in ('camera_id', 'frame_number', 'stream_id', 'width', 'height',
                'sequence', 'generation', 'epoch', 'copied_ns', 'deadline_ns', 'finished_ns', 'service_status',
                'copy_in_ns', 'wait_ns', 'roundtrip_ns', 'copy_out_ns'))
            assert row['copied_ns'] > 0 and row['finished_ns'] >= row['copied_ns']
            assert all(row[key] >= 0 for key in ('copy_in_ns', 'wait_ns', 'roundtrip_ns', 'copy_out_ns'))
            assert row['applied'] == (row['outcome'] in ('applied', 'cloud_held'))
            if row['outcome'] == 'disabled':
                assert row['counted_request'] is False and row['applied'] is False
        jpeg = ties[0]
        matched = [row for row in traces if row['jpeg'] and row['applied'] and row['sequence'] == jpeg['frame_id']]
        assert len(matched) == 1
        trace = matched[0]
        assert all(trace[a] == jpeg[b] for a, b in (('camera_id', 'camera_id'), ('frame_number', 'frame_number'),
            ('stream_id', 'stream_id'), ('copied_ns', 'timestamp_ns'), ('deadline_ns', 'deadline_ns'), ('finished_ns', 'finished_ns')))
        print(result.stdout)


if __name__ == "__main__":
    main()
