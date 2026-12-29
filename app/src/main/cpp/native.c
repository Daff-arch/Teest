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
static void* runOne(void* p) {
    struct mCore* c = p;
    c->runFrame(c);
    return NULL;
}

JNIEXPORT jfloat JNICALL
Java_com_example_triplelink_MainActivity_bench(JNIEnv* env, jobject self, jstring path) {
    if (!core) return -1;
    void* state = malloc(core->stateSize(core));
    if (!state || !core->saveState(core, state)) { free(state); return -1; }

    const char* file = (*env)->GetStringUTFChars(env, path, 0);
    struct mCore* c[3] = {0};
    color_t* v[3] = {0};
    int ready = 0;
    for (int i = 0; i < 3; ++i) {
        c[i] = mCoreFind(file);
        if (!c[i] || !c[i]->init(c[i])) { c[i] = NULL; break; }
        mCoreInitConfig(c[i], NULL);
        v[i] = malloc(256 * 224 * sizeof(color_t));
        c[i]->setVideoBuffer(c[i], v[i], 240);
        if (!mCoreLoadFile(c[i], file)) break;
        c[i]->reset(c[i]);
        if (!c[i]->loadState(c[i], state)) break;
        c[i]->setKeys(c[i], 1);
        ++ready;
    }

    float result = -1;
    if (ready == 3) {
        struct timespec a, b;
        clock_gettime(CLOCK_MONOTONIC, &a);
        for (int f = 0; f < 1800; ++f) {
            pthread_t t1, t2;
            pthread_create(&t1, NULL, runOne, c[1]);
            pthread_create(&t2, NULL, runOne, c[2]);
            c[0]->runFrame(c[0]);
            pthread_join(t1, NULL);
            pthread_join(t2, NULL);
        }
        clock_gettime(CLOCK_MONOTONIC, &b);
        result = ((b.tv_sec - a.tv_sec) * 1e3 + (b.tv_nsec - a.tv_nsec) / 1e6) / 1800;
    }

    for (int i = 0; i < 3; ++i) {
        if (c[i]) c[i]->deinit(c[i]);
        free(v[i]);
    }
    free(state);
    (*env)->ReleaseStringUTFChars(env, path, file);
    return result;
}
