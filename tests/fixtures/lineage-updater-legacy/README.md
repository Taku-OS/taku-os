# Legacy Updater source fixtures (`6d50e0bf1b`)

These two files are the preimages from `LineageOS/android_packages_apps_Updater`
commit `6d50e0bf1b16fe7bca818375a3e734f4959e2e57` that changed in the rebase to
`c5f34c1ff81f4bcce6aa535cf4f2c627ecd02c45`. Existing upstream license headers
are retained.

`tests/product-branding.test.py` overlays them onto a temporary copy of
`../lineage-updater` (whose remaining preimages are byte-identical across both
commits) to apply the hash-pinned predecessor branding layers (`v3`–`v11`) and
verify that `image/apply-product-branding.py` rejects stale caches and mixed
checkouts non-destructively without writing success receipts.
