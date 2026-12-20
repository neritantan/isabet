// Camera HardwareBuffer -> EGLImage -> GL_TEXTURE_EXTERNAL_OES, for
// org.isabet.app.camera.HwBufferImporter. Must be called on a thread with a
// current EGL context. No pixel copy: the GPU samples the camera's buffer.
#include <jni.h>
#include <android/hardware_buffer_jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>

#define TAG "IsabetHwBuf"

static PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getClientBuffer;
static PFNEGLCREATEIMAGEKHRPROC createImage;
static PFNEGLDESTROYIMAGEKHRPROC destroyImage;
static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC targetTexture;

static int load(void) {
    if (targetTexture) return 1;
    getClientBuffer = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC) eglGetProcAddress("eglGetNativeClientBufferANDROID");
    createImage = (PFNEGLCREATEIMAGEKHRPROC) eglGetProcAddress("eglCreateImageKHR");
    destroyImage = (PFNEGLDESTROYIMAGEKHRPROC) eglGetProcAddress("eglDestroyImageKHR");
    targetTexture = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC) eglGetProcAddress("glEGLImageTargetTexture2DOES");
    if (!getClientBuffer || !createImage || !destroyImage || !targetTexture) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "EGL image extensions missing");
        targetTexture = NULL;
        return 0;
    }
    return 1;
}

JNIEXPORT jlong JNICALL
Java_org_isabet_app_camera_HwBufferImporter_nativeCreate(JNIEnv *env, jclass cls, jobject hardwareBuffer) {
    if (!load()) return 0;
    AHardwareBuffer *ahb = AHardwareBuffer_fromHardwareBuffer(env, hardwareBuffer);
    if (!ahb) return 0;
    EGLClientBuffer cb = getClientBuffer(ahb);
    EGLint attrs[] = {EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE};
    EGLImageKHR img = createImage(eglGetCurrentDisplay(), EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, cb, attrs);
    if (img == EGL_NO_IMAGE_KHR) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "eglCreateImageKHR failed: 0x%x", eglGetError());
        return 0;
    }
    return (jlong) (intptr_t) img;
}

JNIEXPORT jboolean JNICALL
Java_org_isabet_app_camera_HwBufferImporter_nativeBind(JNIEnv *env, jclass cls, jlong image) {
    if (!load() || !image) return JNI_FALSE;
    targetTexture(GL_TEXTURE_EXTERNAL_OES, (GLeglImageOES) (intptr_t) image);
    GLenum err = glGetError();
    if (err != GL_NO_ERROR) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "glEGLImageTargetTexture2DOES: 0x%x", err);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_org_isabet_app_camera_HwBufferImporter_nativeDestroy(JNIEnv *env, jclass cls, jlong image) {
    if (load() && image) destroyImage(eglGetCurrentDisplay(), (EGLImageKHR) (intptr_t) image);
}
