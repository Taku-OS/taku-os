#!/usr/bin/env python3
# SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
"""Run actual bridge under both property names and retire one stream without its sibling.

Reuses the existing explicit Binder/libyuv host doubles. This verifies production
bridge state/copy logic, not Android mapping, Binder SID enforcement or Pixel HAL.
"""
from pathlib import Path
import importlib.util
import os
import subprocess
import tempfile

HERE = Path(__file__).resolve().parent
PIPELINE = HERE.parents[1]
NATIVE = PIPELINE / "ai-effect/native"

MAIN = r'''
int main() {
 assert(!std::strcmp(kAiPropertyName,TAKU_TEST_EXPECTED_AI_PROPERTY));
 // Closing an unused stream must not initialize worker/Binder/shared state.
 assert(!existingBridge.load());
 invalidateCloudStream(1,5);invalidateCloudStream(-1,5);invalidateCloudStream(1,-1);
 assert(!existingBridge.load());
 fakeNotify=[](const AParcel* p){auto f=parse(p);auto callback=handler;callback(f);};
 auto c=connect(kStillProtocolVersion);
 // Busy attach must fail before any large pool allocation, close its FD, and
 // preserve the exact current connection. Reserve parcel storage before faulting
 // the allocator so this observes only the real production attachment path.
 AIBinder owner;fakeCallingSid=kGateControllerSid;
 auto capability=gateCall(0,&owner);
 // Exact Pixel broker identity receives the switch transaction and nothing else.
 fakeUid=1000;fakeCallingSid=kPixelBrokerSid;
 if (!std::strcmp(kAiPropertyName,"sys.taku.camera.ai")) assert(gateCall(0,&owner).status==0);
 else { AParcel in,out;assert(transact(nullptr,5,&in,&out)==STATUS_PERMISSION_DENIED); }
 for (int code : {1,2,3,4,6}) {
  AParcel in,out;assert(transact(nullptr,code,&in,&out)==STATUS_PERMISSION_DENIED);
 }
 for (auto sid : {static_cast<const char*>(nullptr),"u:r:system_app:s0",kGateControllerSid}) {
  fakeCallingSid=sid;AParcel in,out;assert(transact(nullptr,5,&in,&out)==STATUS_PERMISSION_DENIED);
 }
 fakeCallingSid=kPixelBrokerSid;
 for (int uid : {0,2000,10001}) {
  fakeUid=uid;AParcel in,out;assert(transact(nullptr,5,&in,&out)==STATUS_PERMISSION_DENIED);
 }
 fakeUid=0;fakeCallingSid=kGateControllerSid;
 auto ready=gateCall(1,&owner,0,capability.epoch,capability.serial,1,0,150000000);
 assert(ready.status==0);
 char name[]="/tmp/taku-pixel-busy-XXXXXX";int fd=mkstemp(name);unlink(name);
 assert(fd>=0&&ftruncate(fd,kStillPoolBytes)==0);
 AParcel attachInput,attachOutput;attachInput.bytes.reserve(128);attachOutput.bytes.reserve(4);
 auto* processor=AIBinder_new(nullptr,nullptr);
 AParcel_writeInt32(&attachInput,kStillProtocolVersion);AParcel_writeInt64(&attachInput,900);
 writeValue(&attachInput,processor);AParcel_writeInt32(&attachInput,kStillPoolBytes);writeValue(&attachInput,fd);
 fakeCallingSid=kProcessorSid;
 const auto failures=injectedAllocationFailures.load();failAllocationAfter=0;
 assert(transact(nullptr,1,&attachInput,&attachOutput)==STATUS_OK);
 assert(failAllocationAfter==0&&injectedAllocationFailures==failures);
 failAllocationAfter=-1;
 int32_t attachment=0;assert(!AParcel_readInt32(&attachOutput,&attachment)&&attachment==-5);
 assert(fcntl(fd,F_GETFD)==-1&&errno==EBADF&&bridge().active==c&&c->alive);
 fakeCallingSid=kGateControllerSid;
 assert(gateCall(3,&owner,ready.id,capability.epoch,capability.serial,1,0,150000000).status==0);
 fakeCallingSid=kProcessorSid;
 constexpr int width=4,height=4;
 std::array<uint8_t,width*height*4> pixels{};
 const auto expiry=nowNs()+900000000;
 auto seed=[&](int stream,uint8_t value){
  pixels.fill(0x42);
  handler=[&,value](Frame f){std::memset(c->output(f.slot),value,width*height*4);finish(f,kCloudAppliedStatus,expiry);};
  assert(processRgba(pixels.data(),width*4,pixels.size(),width,height,1,30,stream));
  for(auto byte:pixels)assert(byte==value);
  assert(cloudExpiry(c,stream)==expiry);
 };
 seed(5,0x91);seed(6,0xa6);
 invalidateCloudStream(0,5);invalidateCloudStream(1,999);
 assert(cloudExpiry(c,5)==expiry&&cloudExpiry(c,6)==expiry);
 int64_t retiredSegment=0;
 for(const auto& cache:c->cloudCaches)if(cache.stream==5)retiredSegment=cache.segment;
 assert(retiredSegment>0);
 invalidateCloudStream(1,5);
 assert(cloudExpiry(c,5)==0&&cloudExpiry(c,6)==expiry);
 for(const auto& cache:c->cloudCaches)if(cache.stream<0)assert(cache.segment>retiredSegment);
 handler=[&](Frame f){finish(f,2);};pixels.fill(0x42);
 assert(processRgba(pixels.data(),width*4,pixels.size(),width,height,1,31,6));
 for(auto byte:pixels)assert(byte==0xa6);
 pixels.fill(0x42);
 assert(!processRgba(pixels.data(),width*4,pixels.size(),width,height,1,32,5));
 for(auto byte:pixels)assert(byte==0x42);

 // A completion sent after exact stream retirement cannot seed the retired cache.
 seed(5,0x91);
 std::promise<Frame> dispatched;
 handler=[&](Frame f){dispatched.set_value(f);};
 std::array<uint8_t,width*height*4> latePixels{};
 auto inFlight=std::async(std::launch::async,[&]{return processRgba(latePixels.data(),width*4,latePixels.size(),width,height,1,33,5);});
 auto frame=dispatched.get_future().get();
 invalidateCloudStream(1,5);
 std::memset(c->output(frame.slot),0x91,width*height*4);finish(frame,kCloudAppliedStatus,expiry);
 assert(inFlight.wait_for(std::chrono::seconds(1))==std::future_status::ready);inFlight.get();
 assert(cloudExpiry(c,5)==0&&cloudExpiry(c,6)==expiry);
 // A new producer ID and connection survive an obsolete producer close.
 c=connect(kStillProtocolVersion);seed(105,0xb7);seed(106,0xc8);
 invalidateCloudStream(1,5);
 assert(cloudExpiry(c,105)==expiry&&cloudExpiry(c,106)==expiry);
 c->disconnect();
 std::cout<<"Bridge portability passed: property="<<kAiPropertyName
          <<"; busy attach allocation-free/FD closed, exact stream retirement, sibling pixels preserved, late completion isolated, unused close allocation-free; ASan/UBSan\n";
}
'''


def main():
    spec = importlib.util.spec_from_file_location("taku_existing_bridge_test", NATIVE / "test-bridge.py")
    support = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(support)
    find_original = "inline const prop_info* __system_property_find(const char*) { static prop_info p; return &p; }"
    find_checked = r'''#include <cassert>
#ifndef TAKU_TEST_EXPECTED_AI_PROPERTY
#define TAKU_TEST_EXPECTED_AI_PROPERTY "vendor.taku.camera.ai"
#endif
inline const prop_info* __system_property_find(const char* name) {
 assert(!std::strcmp(name,TAKU_TEST_EXPECTED_AI_PROPERTY));static prop_info p;return &p;
}'''
    assert support.COMMON.count(find_original) == 1
    common = support.COMMON.replace(find_original, find_checked)
    harness_prefix, separator, _ = support.HARNESS.partition("int main() {")
    assert separator
    with tempfile.TemporaryDirectory(prefix="taku-pixel-native-") as directory:
        stage = Path(directory)
        includes = stage / "include"
        includes.mkdir()
        (includes / "test-common.h").write_text(common)
        for relative in ("android/binder_ibinder.h", "android/binder_auto_utils.h",
                         "android/binder_parcel.h", "android/binder_stability.h",
                         "android/binder_ibinder_platform.h", "android/log.h", "system/graphics.h",
                         "sys/system_properties.h", "cutils/ashmem.h", "libyuv/convert.h", "libyuv/convert_argb.h"):
            target = includes / relative
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text('#include "test-common.h"\n')
        source = stage / "test.cpp"
        source.write_text(harness_prefix + MAIN)
        for name, definition in (("vendor", "vendor.taku.camera.ai"), ("pixel", "sys.taku.camera.ai")):
            executable = stage / name
            arguments = [os.environ.get("CXX", "clang++"), "-std=c++20", "-pthread", "-g", "-O1",
                         "-fsanitize=address,undefined", "-fno-omit-frame-pointer",
                         '-DTAKU_TEST_EXPECTED_AI_PROPERTY="' + definition + '"',
                         "-I" + str(includes), "-I" + str(NATIVE), str(source), "-o", str(executable)]
            if name == "pixel":
                arguments.insert(1, '-DTAKU_AI_PROPERTY_NAME="' + definition + '"')
            subprocess.run(arguments, check=True)
            subprocess.run([str(executable)], check=True, timeout=15,
                           env=dict(os.environ, ASAN_OPTIONS="detect_leaks=0"))


if __name__ == "__main__":
    main()
