package org.aevix.ipc;

/** One configured scope row, tagged with the module it belongs to for batched reads. */
parcelable ModuleScopeEntry {
    String modulePackage;
    String packageName;
    int userId;
}
