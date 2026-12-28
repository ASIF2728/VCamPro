#!/system/bin/sh
# Runs after boot completes: ensures permissions and a late load if needed.
MODDIR=${0%/*}

until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done

if [ ! -e /dev/video42 ] && [ -f "$MODDIR/v4l2loopback.ko" ]; then
  insmod "$MODDIR/v4l2loopback.ko" video_nr=42 card_label="VCamPro" exclusive_caps=1 2>/dev/null
fi

if [ -e /dev/video42 ]; then
  chmod 0666 /dev/video42
  chown media:media /dev/video42 2>/dev/null
fi
