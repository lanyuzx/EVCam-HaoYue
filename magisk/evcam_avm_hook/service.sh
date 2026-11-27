#!/system/bin/sh
# On this head unit ecarx_avm is started before Magisk mounts the module
# overlay, so the first boot instance is the stock binary. Restart it once
# after boot so the overlaid wrapper (and LD_PRELOAD hook) is used.
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done
sleep 3
stop ecarx_avm
sleep 2
start ecarx_avm
