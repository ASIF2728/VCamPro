#!/system/bin/sh
# Runs before zygote starts apps that may open a camera.
MODDIR=${0%/*}

# Kernel modules are built for a KERNEL, not a chipset. Drop a v4l2loopback.ko
# built for this phone's `uname -r` next to this script.
MODULE_PATH="$MODDIR/v4l2loopback.ko"

if [ ! -f "$MODULE_PATH" ]; then
  echo "vcampro: no v4l2loopback.ko shipped; skipping load" > /dev/kmsg 2>/dev/null
  exit 0
fi

# exclusive_caps=1 makes the device advertise capture caps with no writer, so
# camera apps can enumerate it before the feed service starts.
insmod "$MODULE_PATH" video_nr=42 card_label="VCamPro" exclusive_caps=1 max_buffers=4 2>/dev/null \
  || echo "vcampro: insmod failed (kernel/module vermagic mismatch?)" > /dev/kmsg 2>/dev/null

if [ -e /dev/video42 ]; then
  chmod 0666 /dev/video42
  chown media:media /dev/video42 2>/dev/null
fi
