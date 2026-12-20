#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <dlfcn.h>
#include <unistd.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <time.h>

#define TAG "lh_inject"
#define LH_DIR "/data/local/tmp/loghunter"
#define LH_DEX LH_DIR "/lh_inject.dex"
#define LH_ODEX LH_DIR "/odex"
#define BOOT_CLASS "com/aicode/feature/loghunter/root/RootBoot"
#define MARK LH_DIR "/.loaded"

static JavaVM *g_vm = NULL;
static volatile int g_booted = 0;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static void lh_log(const char *msg) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "%s", msg);
}

/* 写一个标记文件：自检时可以据此判断「LD_PRELOAD 到底有没有生效」 */
static void write_mark(const char *what) {
    FILE *f = fopen(MARK, "a");
    if (f != NULL) {
        fprintf(f, "pid=%d %s time=%ld\n", (int) getpid(), what, (long) time(NULL));
        fclose(f);
    }
}

static void clear_exc(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
}

typedef jint (*GetCreatedJavaVMs_t)(JavaVM **, jsize, jsize *);

/* 从 libart.so 里取已经创建好的 JavaVM（LD_PRELOAD 场景下没有 JNI_OnLoad 可用） */
static const char *ART_PATHS[] = {
    "libart.so",
    "/apex/com.android.runtime/lib64/libart.so",
    "/apex/com.android.runtime/lib/libart.so",
    "/system/lib64/libart.so",
    "/system/lib/libart.so"
};

static JavaVM *find_vm(void) {
    for (unsigned i = 0; i < sizeof(ART_PATHS) / sizeof(ART_PATHS[0]); i++) {
        void *art = dlopen(ART_PATHS[i], RTLD_NOW);
        if (art == NULL) continue;
        GetCreatedJavaVMs_t fn = (GetCreatedJavaVMs_t) dlsym(art, "JNI_GetCreatedJavaVMs");
        if (fn == NULL) continue;
        JavaVM *vms[4];
        jsize n = 0;
        if (fn(vms, 4, &n) == JNI_OK && n > 0) {
            lh_log("已拿到 JavaVM");
            return vms[0];
        }
    }
    return NULL;
}

static void do_boot(JNIEnv *env) {
    FILE *f = fopen(LH_DEX, "rb");
    if (f == NULL) {
        lh_log("找不到运行时 dex: " LH_DEX);
        return;
    }
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (size <= 0) { fclose(f); lh_log("dex 大小异常"); return; }
    char *buffer = (char *) malloc((size_t) size);
    if (buffer == NULL) { fclose(f); return; }
    size_t got = fread(buffer, 1, (size_t) size, f);
    fclose(f);
    if (got != (size_t) size) { free(buffer); lh_log("dex 读取不完整"); return; }

    jbyteArray bytes = (*env)->NewByteArray(env, (jsize) size);
    if (bytes == NULL) { free(buffer); return; }
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize) size, (const jbyte *) buffer);
    free(buffer);
    clear_exc(env);

    jclass clsLoaderCls = (*env)->FindClass(env, "java/lang/ClassLoader");
    if (clsLoaderCls == NULL) { clear_exc(env); lh_log("找不到 ClassLoader"); return; }
    jmethodID getSystem = (*env)->GetStaticMethodID(env, clsLoaderCls, "getSystemClassLoader",
                                                    "()Ljava/lang/ClassLoader;");
    jobject parent = (*env)->CallStaticObjectMethod(env, clsLoaderCls, getSystem);
    clear_exc(env);

    jobject loader = NULL;
    jclass memCls = (*env)->FindClass(env, "dalvik/system/InMemoryDexClassLoader");
    clear_exc(env);
    if (memCls != NULL) {
        jclass bbCls = (*env)->FindClass(env, "java/nio/ByteBuffer");
        clear_exc(env);
        if (bbCls != NULL) {
            jmethodID wrap = (*env)->GetStaticMethodID(env, bbCls, "wrap", "([B)Ljava/nio/ByteBuffer;");
            jobject bb = (*env)->CallStaticObjectMethod(env, bbCls, wrap, bytes);
            clear_exc(env);
            jmethodID ctor = (*env)->GetMethodID(env, memCls, "<init>",
                                                 "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
            if (ctor != NULL && bb != NULL) {
                loader = (*env)->NewObject(env, memCls, ctor, bb, parent);
                clear_exc(env);
            }
        }
    }
    if (loader == NULL) {
        jclass dexCls = (*env)->FindClass(env, "dalvik/system/DexClassLoader");
        clear_exc(env);
        if (dexCls != NULL) {
            jmethodID ctor = (*env)->GetMethodID(env, dexCls, "<init>",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/ClassLoader;)V");
            if (ctor != NULL) {
                jstring a = (*env)->NewStringUTF(env, LH_DEX);
                jstring b = (*env)->NewStringUTF(env, LH_ODEX);
                jstring c = (*env)->NewStringUTF(env, LH_DIR);
                loader = (*env)->NewObject(env, dexCls, ctor, a, b, c, parent);
                clear_exc(env);
            }
        }
    }
    if (loader == NULL) { lh_log("无法创建运行时 ClassLoader"); return; }

    jmethodID loadClass = (*env)->GetMethodID(env, clsLoaderCls, "loadClass",
                                              "(Ljava/lang/String;)Ljava/lang/Class;");
    if (loadClass == NULL) { clear_exc(env); return; }
    jstring bootName = (*env)->NewStringUTF(env, BOOT_CLASS);
    jclass bootCls = (jclass) (*env)->CallObjectMethod(env, loader, loadClass, bootName);
    clear_exc(env);
    if (bootCls == NULL) { lh_log("找不到 RootBoot 类"); return; }

    jmethodID bootMethod = (*env)->GetStaticMethodID(env, bootCls, "boot", "(Ljava/lang/String;)V");
    if (bootMethod == NULL) { clear_exc(env); lh_log("找不到 boot 方法"); return; }
    jstring dirArg = (*env)->NewStringUTF(env, LH_DIR);
    (*env)->CallStaticVoidMethod(env, bootCls, bootMethod, dirArg);
    clear_exc(env);
    lh_log("RootBoot 已调用");
    write_mark("boot-called");
}

static void *boot_thread(void *arg) {
    (void) arg;
    /* LD_PRELOAD 发生在进程最早期，ART 可能还没起来：轮询等待，最多 20 秒 */
    for (int i = 0; i < 200 && g_vm == NULL; i++) {
        g_vm = find_vm();
        if (g_vm == NULL) usleep(100 * 1000);
    }
    if (g_vm == NULL) {
        lh_log("等待超时，拿不到 JavaVM");
        return NULL;
    }
    JNIEnv *env = NULL;
    if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) != JNI_OK || env == NULL) {
        lh_log("AttachCurrentThread 失败");
        return NULL;
    }
    do_boot(env);
    (*g_vm)->DetachCurrentThread(g_vm);
    return NULL;
}

static void start_once(void) {
    pthread_mutex_lock(&g_lock);
    if (g_booted) { pthread_mutex_unlock(&g_lock); return; }
    g_booted = 1;
    pthread_mutex_unlock(&g_lock);
    pthread_t tid;
    pthread_create(&tid, NULL, boot_thread, NULL);
    pthread_detach(tid);
}

/*
 * 关键：LD_PRELOAD 进来的库，链接器只会调用构造函数，不会调用 JNI_OnLoad
 * （JNI_OnLoad 是 ART 在 System.loadLibrary 时才回调的），所以入口必须放这里。
 */
__attribute__((constructor))
static void lh_constructor(void) {
    lh_log("lh_inject 构造函数已执行");
    write_mark("loaded");
    start_once();
}

/* 备用入口：若本库是被 Java 侧 System.loadLibrary 加载的 */
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) reserved;
    g_vm = vm;
    lh_log("lh_inject JNI_OnLoad 已执行");
    write_mark("jni_onload");
    start_once();
    return JNI_VERSION_1_6;
}
