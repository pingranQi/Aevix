# Extract the directory path and change directory 
MODDIR="${0%/*}"
cd "$MODDIR" || exit 1

# KernelSU may replay service.sh after an emulated reboot. Remove stale daemon
# instances and compiler mounts before the new daemon enters its mount namespace.
if [ "${KSU:-false}" = true ]; then
    sh "$MODDIR/emulated-soft-reboot.sh" || exit 1
fi

# BusyBox and util-linux unshare default to private propagation. That isolates the
# daemon from global mounts (including later IncrementalFS mounts), even though a later
# "mount -o rslave" succeeds as a no-op. Request a slave namespace explicitly where supported.
# Toybox has no propagation option: its new namespace starts shared, so mark it rslave inside.
# The daemon shadows /data/resource-cache only when VECTOR_SHADOW_OK is set.
if unshare --propagation slave -m true 2>/dev/null; then
  VECTOR_SHADOW_OK=1 unshare --propagation slave -m "$MODDIR/daemon" "$@" &
elif unshare -m true 2>/dev/null; then
  unshare -m /system/bin/sh -c '
      if mount -o rslave none /; then
        VECTOR_SHADOW_OK=1 exec "$0" "$@"
      else
        echo "Aevix: mount propagation isolation failed; starting without resource-cache shadow" >&2
        VECTOR_NO_SHADOW=1 exec "$0" "$@"
      fi
  ' "$MODDIR/daemon" "$@" &
else
  echo "Aevix: mount namespace unavailable; starting without resource-cache shadow" >&2
  VECTOR_NO_SHADOW=1 "$MODDIR/daemon" "$@" &
fi
