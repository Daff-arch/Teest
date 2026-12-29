#include <jni.h>
#include <mgba/core/version.h>

JNIEXPORT jstring JNICALL
Java_com_example_triplelink_MainActivity_coreVersion(JNIEnv* env, jobject self) {
    return (*env)->NewStringUTF(env, projectVersion);
}
