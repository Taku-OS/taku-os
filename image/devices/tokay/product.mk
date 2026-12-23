TAKU_RELEASE_HARDENED ?= true
_taku_device_debug_packages :=
_taku_device_system_ext_properties :=

# Opt in only for a personal Pixel image. No subscription or account data ships.
# Upstream 0.9.0 explicitly disallows commercial bundled sales in its app statement.
ifeq ($(TAKU_PREINSTALL_PERSONAL_PROXY),true)
_taku_device_debug_packages := TakuPersonalProxy
endif

TAKU_ENABLE_PIXEL_OTA ?= true
ifeq ($(TAKU_ENABLE_PIXEL_OTA),true)
_taku_device_system_ext_properties := lineage.updater.uri=https://worker.taku.ai/os-update/v1/canary/{device}/{type}/{incr}
endif

# The image builder stages this file only for a source-matched Camera runtime (dev variant).
ifneq ($(filter userdebug eng,$(TARGET_BUILD_VARIANT)),)
ifeq ($(TAKU_RELEASE_HARDENED),false)
-include vendor/taku/pixel-camera-runtime/product.mk
endif
endif

# Optional LIVE preview is development-only and retains the hardened release default.
ifneq ($(filter userdebug eng,$(TARGET_BUILD_VARIANT)),)
ifeq ($(TAKU_PREINSTALL_LIVE_TRYON),true)
PRODUCT_PACKAGES_DEBUG += TakuProactivity TakuShoppingObserver
ifneq ($(TAKU_PREINSTALL_TRYON),true)
$(call soong_config_set,taku_tryon,preinstall,true)
PRODUCT_PACKAGES_DEBUG += TakuTryOn
endif
endif
endif

# Include in the existing product node to preserve Android inheritance ordering.
# Offline QA defaults to preinstalled. The Nightly publisher stages pinned downloads.
TAKU_PREINSTALL_ACP ?= true
include vendor/taku/image/core/taku-core.mk
_taku_device_debug_packages :=
_taku_device_system_ext_properties :=
