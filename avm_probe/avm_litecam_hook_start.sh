#!/system/bin/sh
# Start ecarx_avm with the frame-capture hook.
# The hook .so is bind-mounted over an unused vendor lib so the Android linker
# namespace (permitted_paths=/odm:/vendor) accepts the LD_PRELOAD path.
export LD_PRELOAD=/vendor/lib64/libCamera_max9286mipiyuv_Face_Capture.so
exec /vendor/bin/ecarx_avm
