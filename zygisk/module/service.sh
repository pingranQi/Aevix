# Extract the directory path and change directory 
MODDIR="${0%/*}"
cd "$MODDIR" || exit 1

# A root manager may provide BusyBox while manual bootstrap uses toybox. Only shadow the
# resource cache after both namespace creation and propagation isolation succeed. On failure,
# start the daemon without the shadow rather than risking a global /data/resource-cache mount.
if unshare -m true 2>/dev/null; then
  unshare -m /system/bin/sh -c '
      if mount -o rslave none /; then
        VECTOR_SHADOW_OK=1 exec "$0" "$@"
      else
        echo "Aevix: mount namespace is shared; starting without resource-cache shadow" >&2
        VECTOR_NO_SHADOW=1 exec "$0" "$@"
      fi
  ' "$MODDIR/daemon" "$@" &
else
  echo "Aevix: private mount namespace unavailable; starting without resource-cache shadow" >&2
  VECTOR_NO_SHADOW=1 "$MODDIR/daemon" "$@" &
fi
