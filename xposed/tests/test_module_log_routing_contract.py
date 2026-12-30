#!/usr/bin/env python3
"""Guard one-shot parasitic manager Binder handoff and module log routing."""
from pathlib import Path

manager = Path("zygisk/src/main/kotlin/org/aevix/ParasiticManagerHooker.kt").read_text()
hook_start = manager.index("// Hook 2: Inject APK path into the ClassLoader")
hook_end = manager.index("// Hook 3:", hook_start)
hook = manager[hook_start:hook_end]

# The Binder handoff hook must remove itself immediately after the manager receives its Binder.
assert "var classLoaderUnhook: XC_MethodHook.Unhook? = null" in hook
assert "sendBinderToManager(pathClassLoader, managerService.asBinder())" in hook
assert "classLoaderUnhook!!.unhook()" in hook
assert hook.index("sendBinderToManager(pathClassLoader, managerService.asBinder())") < hook.index(
    "classLoaderUnhook!!.unhook()"
)

context = Path("xposed/src/main/kotlin/org/aevix/impl/AevixContext.kt").read_text()
log_start = context.index("override fun log(priority: Int, tag: String?, msg: String, tr: Throwable?)")
log = context[log_start:]

# Module logs must use the daemon-whitelisted framework tag and preserve non-default caller tags.
assert "val callerTag = tag?.trim()?.takeIf { it.isNotEmpty() && it != TAG }" in log
assert "if (callerTag != null) append('[').append(callerTag).append(\"] \")" in log
assert "Log.println(priority, TAG, fullMsg)" in log
