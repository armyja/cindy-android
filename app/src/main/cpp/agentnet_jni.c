#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "cindy_agent_net.h"

// The upstream engine needs exclusive access during every command. Opaque IDs
// also let us reject stale handles without dereferencing a released pointer.
typedef struct Entry {
    jlong id;
    CindyAgentNetEngine *engine;
    struct Entry *next;
} Entry;

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static Entry *engines;
static jlong last_id;

// Callers must keep the registry locked through the operation on the engine.
static CindyAgentNetEngine *find_engine_locked(jlong id) {
    for (Entry *entry = engines; entry; entry = entry->next)
        if (entry->id == id) return entry->engine;
    return NULL;
}

static void clear_input(uint8_t *data, size_t length) {
    // A create payload can contain identity material. Support API 28, where
    // bionic does not yet expose memset_explicit.
    volatile uint8_t *bytes = data;
    for (size_t i = 0; i < length; ++i) bytes[i] = 0;
    free(data);
}

static uint8_t *read_input(JNIEnv *env, jbyteArray input, size_t *length) {
    if (!input) return NULL;
    jsize size = (*env)->GetArrayLength(env, input);
    if (size <= 0 || size > 2 * 1024 * 1024) return NULL; // upstream MAX_COMMAND
    *length = (size_t)size;
    uint8_t *data = malloc(*length);
    if (!data) return NULL;
    (*env)->GetByteArrayRegion(env, input, 0, size, (jbyte *)data);
    if ((*env)->ExceptionCheck(env)) {
        clear_input(data, *length);
        return NULL;
    }
    return data;
}

JNIEXPORT jlong JNICALL
Java_dev_armyja_cindylite_agentnet_NativeEngine_nativeCreate(
        JNIEnv *env, jobject self, jbyteArray options) {
    (void)self;
    size_t length;
    uint8_t *data = read_input(env, options, &length);
    if (!data) return 0;
    CindyAgentNetEngine *engine = cindy_agent_net_create(data, length);
    clear_input(data, length);
    if (!engine) return 0;

    Entry *entry = malloc(sizeof(*entry));
    jlong id = 0;
    pthread_mutex_lock(&lock);
    if (entry && last_id < INT64_MAX) {
        id = ++last_id;
        *entry = (Entry){id, engine, engines};
        engines = entry;
    }
    pthread_mutex_unlock(&lock);
    if (!id) {
        cindy_agent_net_destroy(engine);
        free(entry);
    }
    return id;
}

JNIEXPORT jlong JNICALL
Java_dev_armyja_cindylite_agentnet_NativeEngine_nativePump(
        JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    pthread_mutex_lock(&lock);
    CindyAgentNetEngine *engine = find_engine_locked(handle);
    int64_t result = engine ? cindy_agent_net_pump(engine) : -1;
    pthread_mutex_unlock(&lock);
    return (jlong)result;
}

JNIEXPORT jbyteArray JNICALL
Java_dev_armyja_cindylite_agentnet_NativeEngine_nativeCommand(
        JNIEnv *env, jobject self, jlong handle, jbyteArray input) {
    (void)self;
    size_t length;
    uint8_t *data = read_input(env, input, &length);
    if (!data) return NULL;
    pthread_mutex_lock(&lock);
    CindyAgentNetEngine *engine = find_engine_locked(handle);
    char *result = engine ? cindy_agent_net_command(engine, data, length) : NULL;
    pthread_mutex_unlock(&lock);
    clear_input(data, length);
    if (!result) return NULL;

    // Rust returns owned, NUL-terminated UTF-8 JSON. Preserve the exact bytes
    // rather than passing JSON through JNI's modified UTF-8 representation.
    size_t size = strlen(result);
    jbyteArray output = NULL;
    if (size <= INT32_MAX) {
        output = (*env)->NewByteArray(env, (jsize)size);
        if (output) (*env)->SetByteArrayRegion(env, output, 0, (jsize)size, (const jbyte *)result);
    }
    cindy_agent_net_free_string(result);
    return output;
}

JNIEXPORT void JNICALL
Java_dev_armyja_cindylite_agentnet_NativeEngine_nativeDestroy(
        JNIEnv *env, jobject self, jlong handle) {
    (void)env;
    (void)self;
    pthread_mutex_lock(&lock);
    Entry **slot = &engines;
    while (*slot && (*slot)->id != handle) slot = &(*slot)->next;
    Entry *entry = *slot;
    if (entry) *slot = entry->next;
    pthread_mutex_unlock(&lock);
    if (entry) {
        cindy_agent_net_destroy(entry->engine);
        free(entry);
    }
}
