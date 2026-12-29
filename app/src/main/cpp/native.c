#include <jni.h>
#include <android/bitmap.h>
#include <mgba/core/core.h>
#include <pthread.h>
#include <stdlib.h>
#include <time.h>

static struct mCore* core;
static color_t video[256 * 224];

JNIEXPORT jboolean JNICALL
Java_com_example_triplelink_MainActivity_load(JNIEnv* env, jobject self, jstring path) {
    const char* file = (*env)->GetStringUTFChars(env, path, 0);
    if (core) { core->deinit(core); core = NULL; }
    struct mCore* c = mCoreFind(file);
    if (c && c->init(c)) {
        mCoreInitConfig(c, NULL);
        c->setVideoBuffer(c, video, 240);
        if (mCoreLoadFile(c, file)) {
            c->reset(c);
            core = c;
        } else {
            c->deinit(c);
        }
    }
    (*env)->ReleaseStringUTFChars(env, path, file);
    return core != NULL;
}

JNIEXPORT void JNICALL
Java_com_example_triplelink_MainActivity_frame(JNIEnv* env, jobject self, jobject bitmap, jint keys) {
    if (!core) return;
    core->setKeys(core, keys);
    core->runFrame(core);
    void* pixels;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) return;
    uint32_t* out = pixels;
    for (int i = 0; i < 240 * 160; ++i) out[i] = video[i] | 0xFF000000;
    AndroidBitmap_unlockPixels(env, bitmap);
}
