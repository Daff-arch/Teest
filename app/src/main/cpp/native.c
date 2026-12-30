#include <jni.h>
#include <pthread.h>
#include <stdbool.h>
#include <string.h>
#include <time.h>
#include <android/bitmap.h>
#include <mgba/core/core.h>
#include <mgba/core/lockstep.h>
#include <mgba/internal/gba/gba.h>
#include <mgba/internal/gba/sio.h>
#include <mgba/internal/gba/sio/lockstep.h>
#include <mgba/core/blip_buf.h>
#include <fcntl.h>
#include <stdio.h>
#include <mgba-util/vfs.h>

static int N = 3;
#define FRAME_NS 16742706LL

struct Player {
    int16_t ring[8192 * 2];
    unsigned head, tail;
    struct mCore* core;
    struct GBASIOLockstepNode node;
    pthread_t thread;
    pthread_cond_t cond;
    int awake;
    unsigned waitMask;
    int32_t posted;
    int keys;
    int frames;
    color_t video[256 * 224];
    uint32_t front[240 * 160];
};

static struct Player pl[3];
static struct GBASIOLockstep lockstep;
static pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t screenMutex = PTHREAD_MUTEX_INITIALIZER;
static bool active, run, paused;

static void doLock(struct mLockstep* l) { pthread_mutex_lock(&mutex); }
static void doUnlock(struct mLockstep* l) { pthread_mutex_unlock(&mutex); }

static void wake(struct Player* p) {
    p->awake = 1;
    pthread_cond_broadcast(&p->cond);
}

static bool doSignal(struct mLockstep* l, unsigned mask) {
    pl[0].waitMask &= ~mask;
    if (!pl[0].waitMask && pl[0].awake < 1) {
        wake(&pl[0]);
        return true;
    }
    return false;
}

static bool doWait(struct mLockstep* l, unsigned mask) {
    pl[0].waitMask |= mask;
    if (pl[0].awake > 0) {
        pl[0].awake = 0;
        return true;
    }
    return false;
}

static void doAdd(struct mLockstep* l, int id, int32_t cycles) {
    if (id) {
        pl[id].posted += cycles;
        return;
    }
    for (int i = 1; i < l->attached; ++i) {
        if (pl[i].node.d.p->mode > SIO_MULTI) continue;
        pl[i].posted += cycles;
        if (pl[i].awake < 1) pl[i].node.nextEvent += pl[i].posted;
        wake(&pl[i]);
    }
}

static int32_t doUse(struct mLockstep* l, int id, int32_t cycles) {
    pl[id].posted -= cycles;
    if (pl[id].posted <= 0) pl[id].awake = 0;
    return pl[id].posted;
}

static int32_t doUnused(struct mLockstep* l, int id) {
    return pl[id].posted;
}

static void doUnload(struct mLockstep* l, int id) {
    if (id) {
        pl[id].posted = 0;
        pl[0].waitMask &= ~(1 << id);
        if (!pl[0].waitMask && pl[0].awake < 1) wake(&pl[0]);
    } else {
        for (int i = 1; i < l->attached; ++i) {
            pl[i].posted += lockstep.players[0]->eventDiff;
            if (pl[i].awake < 1) {
                pl[i].node.nextEvent += pl[i].posted;
                wake(&pl[i]);
            }
        }
    }
}

static void* runPlayer(void* arg) {
    struct Player* p = arg;
    int id = p - pl;
    uint32_t seen = p->core->frameCounter(p->core);
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    long long next = t.tv_sec * 1000000000LL + t.tv_nsec;

    while (true) {
        pthread_mutex_lock(&mutex);
        while (run && (paused || p->awake < 1)) pthread_cond_wait(&p->cond, &mutex);
        bool go = run;
        pthread_mutex_unlock(&mutex);
        if (!go) break;

        p->core->setKeys(p->core, __atomic_load_n(&p->keys, __ATOMIC_RELAXED));
        p->core->runLoop(p->core);

        uint32_t now = p->core->frameCounter(p->core);
        if (now == seen) continue;
        seen = now;

        pthread_mutex_lock(&screenMutex);
        for (int i = 0; i < 240 * 160; ++i) p->front[i] = p->video[i] | 0xFF000000;
        p->frames++;
        blip_t* left = p->core->getAudioChannel(p->core, 0);
        blip_t* right = p->core->getAudioChannel(p->core, 1);
        short sound[2048 * 2];
        int count = blip_samples_avail(left);
        if (count > 2048) count = 2048;
        blip_read_samples(left, sound, count, 1);
        blip_read_samples(right, sound + 1, count, 1);
        for (int i = 0; i < count; ++i) {
            unsigned at = p->head++ % 8192;
            p->ring[at * 2] = sound[i * 2];
            p->ring[at * 2 + 1] = sound[i * 2 + 1];
        }
        pthread_mutex_unlock(&screenMutex);

        next += FRAME_NS;
        clock_gettime(CLOCK_MONOTONIC, &t);
        long long real = t.tv_sec * 1000000000LL + t.tv_nsec;
        if (next < real - 50000000LL) next = real;

        pthread_mutex_lock(&mutex);
        bool needed = id && (pl[0].waitMask & (1 << id));
        pthread_mutex_unlock(&mutex);
        if (!needed && next > real) {
            struct timespec until = { next / 1000000000LL, next % 1000000000LL };
            clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &until, NULL);
        }
    }
    return NULL;
}

static void stopAll(void) {
    if (active) {
        pthread_mutex_lock(&mutex);
        run = false;
        for (int i = 0; i < N; ++i) pthread_cond_broadcast(&pl[i].cond);
        pthread_mutex_unlock(&mutex);
        for (int i = 0; i < N; ++i) pthread_join(pl[i].thread, NULL);
        for (int i = N - 1; i >= 0; --i) {
            struct GBA* gba = pl[i].core->board;
            GBASIOSetDriver(&gba->sio, NULL, SIO_MULTI);
            GBASIOSetDriver(&gba->sio, NULL, SIO_NORMAL_32);
        }
        active = false;
    }
    for (int i = 0; i < N; ++i) {
        if (pl[i].core) pl[i].core->deinit(pl[i].core);
        pl[i].core = NULL;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_example_triplelink_MainActivity_start(JNIEnv* env, jobject self, jstring path) {
    stopAll();
    memset(pl, 0, sizeof(pl));
    const char* file = (*env)->GetStringUTFChars(env, path, 0);
    int ready = 0;
    for (int i = 0; i < N; ++i) {
        struct mCore* c = mCoreFind(file);
        if (!c || !c->init(c)) break;
        pl[i].core = c;
        pthread_cond_init(&pl[i].cond, NULL);
        pl[i].awake = 1;
        mCoreInitConfig(c, NULL);
        c->setVideoBuffer(c, pl[i].video, 240);
        c->setAudioBufferSize(c, 2048);
        if (c->platform(c) != mPLATFORM_GBA || !mCoreLoadFile(c, file)) break;
        char code[32] = {0};
        c->getGameCode(c, code);
        char save[512];
        snprintf(save, sizeof(save), "%s.%s.p%d.sav", file, code, i + 1);
        struct VFile* vf = VFileOpen(save, O_CREAT | O_RDWR);
        if (vf) c->loadSave(c, vf);
        c->reset(c);
        blip_set_rates(c->getAudioChannel(c, 0), c->frequency(c), 32768);
        blip_set_rates(c->getAudioChannel(c, 1), c->frequency(c), 32768);
        ++ready;
    }
    (*env)->ReleaseStringUTFChars(env, path, file);
    if (ready < N) {
        stopAll();
        return false;
    }

    mLockstepInit(&lockstep.d);
    GBASIOLockstepInit(&lockstep);
    lockstep.d.lock = doLock;
    lockstep.d.unlock = doUnlock;
    lockstep.d.signal = doSignal;
    lockstep.d.wait = doWait;
    lockstep.d.addCycles = doAdd;
    lockstep.d.useCycles = doUse;
    lockstep.d.unusedCycles = doUnused;
    lockstep.d.unload = doUnload;

    for (int i = 0; i < N; ++i) {
        struct GBA* gba = pl[i].core->board;
        GBASIOLockstepNodeCreate(&pl[i].node);
        GBASIOLockstepAttachNode(&lockstep, &pl[i].node);
        GBASIOSetDriver(&gba->sio, &pl[i].node.d, SIO_MULTI);
        GBASIOSetDriver(&gba->sio, &pl[i].node.d, SIO_NORMAL_32);
    }

    run = true;
    paused = false;
    for (int i = 0; i < N; ++i) pthread_create(&pl[i].thread, NULL, runPlayer, &pl[i]);
    active = true;
    return true;
}

JNIEXPORT void JNICALL
Java_com_example_triplelink_MainActivity_stop(JNIEnv* env, jobject self) {
    stopAll();
}

JNIEXPORT void JNICALL
Java_com_example_triplelink_MainActivity_pause(JNIEnv* env, jobject self, jboolean value) {
    pthread_mutex_lock(&mutex);
    paused = value;
    for (int i = 0; active && i < N; ++i) pthread_cond_broadcast(&pl[i].cond);
    pthread_mutex_unlock(&mutex);
}

JNIEXPORT void JNICALL
Java_com_example_triplelink_MainActivity_keys(JNIEnv* env, jobject self, jint player, jint keys) {
    if (player < 0 || player >= N) return;
    __atomic_store_n(&pl[player].keys, keys, __ATOMIC_RELAXED);
}

JNIEXPORT jint JNICALL
Java_com_example_triplelink_MainActivity_draw(JNIEnv* env, jobject self, jobject bitmap, jint player) {
    void* pixels;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) return 0;
    pthread_mutex_lock(&screenMutex);
    memcpy(pixels, pl[player].front, sizeof(pl[player].front));
    int frames = pl[player].frames;
    pthread_mutex_unlock(&screenMutex);
    AndroidBitmap_unlockPixels(env, bitmap);
    return frames;
}
JNIEXPORT jint JNICALL
Java_com_example_triplelink_MainActivity_audio(JNIEnv* env, jobject self, jint player, jshortArray out) {
    static const int MAX = 1024;
    jshort data[1024 * 2];
    struct Player* p = &pl[player];
    pthread_mutex_lock(&screenMutex);
    if (p->head - p->tail > 4096) p->tail = p->head - 1024;
    int count = p->head - p->tail;
    if (count > MAX) count = MAX;
    for (int i = 0; i < count; ++i) {
        unsigned at = p->tail++ % 8192;
        data[i * 2] = p->ring[at * 2];
        data[i * 2 + 1] = p->ring[at * 2 + 1];
    }
    pthread_mutex_unlock(&screenMutex);
    (*env)->SetShortArrayRegion(env, out, 0, count * 2, data);
    return count * 2;
}
JNIEXPORT void JNICALL
Java_com_example_triplelink_MainActivity_setPlayers(JNIEnv* env, jobject self, jint count) {
    stopAll();
    N = count == 2 ? 2 : 3;
}
