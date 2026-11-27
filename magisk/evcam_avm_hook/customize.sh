#!/system/bin/sh
# Magisk module installer: make sure the wrapper / real binary / hook are
# executable regardless of zip permission bits.
SKIPUNZIP=0
ui_print "- Installing EVCam AVM hook"
set_perm $MODPATH/system/vendor/bin/ecarx_avm 0 0 0755
set_perm $MODPATH/system/vendor/bin/ecarx_avm.real 0 0 0755
set_perm $MODPATH/system/vendor/lib64/evcam_avm_hook.so 0 0 0644
set_perm $MODPATH/service.sh 0 0 0755
ui_print "- Done. Reboot to load the hook."
