// Pins the calling thread to a set of CPUs, for org.isabet.app.camera.CpuAffinity.
// Threads it creates afterwards (e.g. MediaPipe's and ONNX Runtime's pools)
// inherit the mask.
#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <errno.h>
#include <string.h>
#include <android/log.h>

JNIEXPORT jint JNICALL
Java_org_isabet_app_camera_CpuAffinity_nativePin(JNIEnv *env, jclass cls, jlong mask) {
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int c = 0; c < 64; c++) if (mask & (1LL << c)) CPU_SET(c, &set);
    if (sched_setaffinity(0, sizeof(set), &set) != 0) {
        __android_log_print(ANDROID_LOG_WARN, "IsabetCpu", "sched_setaffinity: %s", strerror(errno));
        return -errno;
    }
    return 0;
}
