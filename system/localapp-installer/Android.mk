LOCAL_PATH := $(call my-dir)

ifeq ($(TARGET_ARCH),arm64)
# Snapshot preparation verifies these inputs against the same archive as the on-device installer.
taku_appkit_modules :=
define taku-appkit-prebuilt
include $$(CLEAR_VARS)
LOCAL_MODULE := taku-appkit-$(notdir $(1))
LOCAL_MODULE_CLASS := $(2)
LOCAL_SRC_FILES := $(1)
LOCAL_MODULE_STEM := $(notdir $(1))
LOCAL_MODULE_PATH := $(3)
LOCAL_SYSTEM_EXT_MODULE := true
LOCAL_STRIP_MODULE := false
LOCAL_CHECK_ELF_FILES := false
include $$(BUILD_PREBUILT)
taku_appkit_modules += taku-appkit-$(notdir $(1))
endef
$(foreach f,aapt aapt2 zipalign,$(eval $(call taku-appkit-prebuilt,prebuilt/native/$(f),EXECUTABLES,$(TARGET_OUT_SYSTEM_EXT_EXECUTABLES)/taku-app-kit)))
taku_appkit_inventory := $(shell awk 'NR > 1 { print $$2 }' $(LOCAL_PATH)/../../tooling/app-kit/toolchain.device.lock)
$(foreach f,$(addprefix prebuilt/,$(filter native/lib/%,$(taku_appkit_inventory))),$(eval $(call taku-appkit-prebuilt,$(f),SHARED_LIBRARIES,$(TARGET_OUT_SYSTEM_EXT_SHARED_LIBRARIES)/taku-app-kit)))
$(foreach f,$(addprefix prebuilt/,$(filter notices/%,$(taku_appkit_inventory))),$(eval $(call taku-appkit-prebuilt,$(f),ETC,$(TARGET_OUT_SYSTEM_EXT_ETC)/taku/app-kit/notices)))
include $(CLEAR_VARS)
LOCAL_MODULE := taku-appkit-native-tools
LOCAL_REQUIRED_MODULES := $(taku_appkit_modules)
include $(BUILD_PHONY_PACKAGE)
endif
