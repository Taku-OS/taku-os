#!/system/bin/sh
# Google's Android build uses bionic. No musl shim, general shell or inherited
# provider variables. The host creates a fresh environment rooted in this HOME.
[ "$#" -le 1 ] || exit 126
export PATH=/system/bin SHELL=/system/bin/sh
export SSL_CERT_DIR=/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts
exec /system_ext/bin/taku-acp-run --taku-agy "${1:-start}"
