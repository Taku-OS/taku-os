# Taku Vanilla GSI (product C): pinned upstream lineage_gsi_arm64 + shared Taku Core.
#
# No Google services, no Pixel inputs, no OTA feed. ADB authentication stays on:
# this product never defines WITH_ADB_INSECURE. image/gsi/build.sh appends the
# release-variant block (dev, debuggable) after the last inherit-product.

# Vanilla: must be set before Core is inherited (Core defaults it to true).
TAKU_INCLUDE_GOOGLE_APPS := false

$(call inherit-product, vendor/lineage/build/target/product/lineage_gsi_arm64.mk)
$(call inherit-product, vendor/taku/image/core/taku-core.mk)

# Same value as the upstream Lineage GSI top node; Core files install below
# system/system_ext and system/product, which gsi_release.mk allow-lists.
PRODUCT_ENFORCE_ARTIFACT_PATH_REQUIREMENTS :=

# gsi_release.mk sets this only when TARGET_PRODUCT matches lineage_gsi_%. Without it
# Soong also enables AOSP's aosp_system_image (build/make/target/product/gsi/Android.bp),
# whose AOSP apps (Calendar, ...) Lineage does not ship, and analysis fails.
BUILDING_LINEAGE_GSI := true

PRODUCT_NAME := lineage_taku_gsi_arm64
# BoardConfig lookup: the GSI must keep the generic ARM64 board.
PRODUCT_DEVICE := generic_arm64
PRODUCT_BRAND := Taku
PRODUCT_MODEL := Taku GSI on ARM64
PRODUCT_MANUFACTURER := Taku

PRODUCT_SYSTEM_EXT_PROPERTIES += ro.taku.image.target=gsi

# The public ro.product.{brand,model,manufacturer,...} values follow the device's
# vendor/odm partitions; Taku's own identity lives in ro.taku.* and
# ro.product.product.*. Some vendor TEEs license the device by these values:
# TrustKernel on the Dimensity 8300 WP500 Ultra rejected "Taku GSI on ARM64",
# KeyMint stopped working, /data metadata encryption failed and the DSU boot
# died (CON-436). The product partition loads last, so this value wins.
PRODUCT_PRODUCT_PROPERTIES += ro.product.property_source_order=odm,vendor,product,system_ext,system

# Every APEX must be mountable without /data. A compressed APEX (.capex) is only
# usable after apexd decompresses it into /data/apex/decompressed; when /data is
# not usable, com.android.tethering never mounts, its netbpfload never replaces
# the /system/bin/false stub and init reboots with "netbpfload-missing".
# gsi_release.mk keys its GSI defaults on the lineage_gsi_% product name, so set
# this explicitly. verify-gsi-artifacts.py rejects any .capex in the image.
PRODUCT_COMPRESSED_APEX := false

# A GSI runs on arbitrary vendors; it must never consume the Pixel OTA feed.
PRODUCT_SYSTEM_EXT_PROPERTIES += lineage.updater.uri=http://127.0.0.1:9/gsi-no-ota
