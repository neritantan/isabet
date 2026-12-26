package com.mindspore.config;

/** Stand-in, see build.gradle.kts. */
public class MSContext {
    public boolean init(int threadNum, int cpuBindMode) { throw new UnsupportedOperationException(); }
    public boolean addDeviceInfo(int deviceType, boolean isEnableFloat16, int npuFrequency) { throw new UnsupportedOperationException(); }
    public void setThreadAffinity(java.util.ArrayList<Integer> coreList) { throw new UnsupportedOperationException(); }
    public void free() { throw new UnsupportedOperationException(); }
}
