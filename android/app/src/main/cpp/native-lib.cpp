#include <jni.h>
#include <string>
#include <vector>
#include <cstdlib>
#include <dlfcn.h>
#include "node.h"

extern "C" JNIEXPORT jint JNICALL
Java_dev_p2pbeam_app_NodeRuntimeBridge_startNodeWithArguments(
        JNIEnv *env,
        jobject /* this */,
        jobjectArray arguments,
        jstring dataDir) {
    // Promote libnode.so symbols to global visibility so N-API addons can resolve napi_* symbols.
    dlopen("libnode.so", RTLD_NOW | RTLD_GLOBAL);
    const char *cNativeDir = getenv("P2PBEAM_NATIVE_LIB_DIR");
    if (cNativeDir && cNativeDir[0] != '\0') {
        std::string nodePath = std::string(cNativeDir) + "/libnode.so";
        dlopen(nodePath.c_str(), RTLD_NOW | RTLD_GLOBAL);
    }
    const char *cDataDir = env->GetStringUTFChars(dataDir, nullptr);
    setenv("P2PBEAM_DATA_DIR", cDataDir, 1);
    setenv("HOME", cDataDir, 1);
    env->ReleaseStringUTFChars(dataDir, cDataDir);

    jsize argc = env->GetArrayLength(arguments);
    std::vector<std::string> storage;
    storage.reserve(argc);
    size_t totalBytes = 0;

    for (jsize i = 0; i < argc; i++) {
        auto jStr = (jstring) env->GetObjectArrayElement(arguments, i);
        const char *raw = env->GetStringUTFChars(jStr, nullptr);
        storage.emplace_back(raw);
        totalBytes += storage.back().size() + 1;
        env->ReleaseStringUTFChars(jStr, raw);
        env->DeleteLocalRef(jStr);
    }

    std::vector<char> contiguous(totalBytes);
    std::vector<char *> argv(argc);
    size_t offset = 0;
    for (jsize i = 0; i < argc; i++) {
        memcpy(contiguous.data() + offset, storage[i].c_str(), storage[i].size() + 1);
        argv[i] = contiguous.data() + offset;
        offset += storage[i].size() + 1;
    }

    return node::Start(argc, argv.data());
}
