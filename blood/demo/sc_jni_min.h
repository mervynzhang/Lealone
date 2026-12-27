/* Minimal ABI-compatible JNI declarations used by sc_jvm_bridge.c.
 * This removes the compile-time dependency on a JDK include directory; the JVM
 * shared library is discovered and loaded dynamically at runtime.
 */
#ifndef SC_JNI_MIN_H
#define SC_JNI_MIN_H

#include <stdarg.h>

#ifndef JNICALL
#define JNICALL
#endif

#define JNI_FALSE 0
#define JNI_TRUE 1
#define JNI_OK 0
#define JNI_ERR (-1)
#define JNI_EDETACHED (-2)
#define JNI_EVERSION (-3)
#define JNI_VERSION_1_8 0x00010008

typedef unsigned char jboolean;
typedef signed char jbyte;
typedef unsigned short jchar;
typedef short jshort;
typedef int jint;
typedef long long jlong;
typedef float jfloat;
typedef double jdouble;
typedef jint jsize;

struct _jobject;
typedef struct _jobject *jobject;
typedef jobject jclass;
typedef jobject jthrowable;
typedef jobject jstring;
typedef jobject jarray;
typedef jarray jobjectArray;
typedef jobject jweak;
struct _jfieldID;
typedef struct _jfieldID *jfieldID;
struct _jmethodID;
typedef struct _jmethodID *jmethodID;

struct JNINativeInterface_;
struct JNIInvokeInterface_;
typedef const struct JNINativeInterface_ *JNIEnv;
typedef const struct JNIInvokeInterface_ *JavaVM;

struct JNINativeInterface_ {
    void *reserved0;
    void *reserved1;
    void *reserved2;
    void *reserved3;
    void *GetVersion;
    void *DefineClass;
    jclass (*FindClass)(JNIEnv *env, const char *name);
    void *FromReflectedMethod;
    void *FromReflectedField;
    void *ToReflectedMethod;
    void *GetSuperclass;
    void *IsAssignableFrom;
    void *ToReflectedField;
    void *Throw;
    void *ThrowNew;
    jthrowable (*ExceptionOccurred)(JNIEnv *env);
    void *ExceptionDescribe;
    void (*ExceptionClear)(JNIEnv *env);
    void *FatalError;
    jint (*PushLocalFrame)(JNIEnv *env, jint capacity);
    jobject (*PopLocalFrame)(JNIEnv *env, jobject result);
    jobject (*NewGlobalRef)(JNIEnv *env, jobject obj);
    void (*DeleteGlobalRef)(JNIEnv *env, jobject gref);
    void *DeleteLocalRef;
    void *IsSameObject;
    void *NewLocalRef;
    void *EnsureLocalCapacity;
    void *AllocObject;
    jobject (*NewObject)(JNIEnv *env, jclass clazz, jmethodID methodID, ...);
    void *NewObjectV;
    void *NewObjectA;
    jclass (*GetObjectClass)(JNIEnv *env, jobject obj);
    void *IsInstanceOf;
    jmethodID (*GetMethodID)(JNIEnv *env, jclass clazz, const char *name, const char *sig);
    jobject (*CallObjectMethod)(JNIEnv *env, jobject obj, jmethodID methodID, ...);
    void *CallObjectMethodV;
    void *CallObjectMethodA;
    void *CallBooleanMethod;
    void *CallBooleanMethodV;
    void *CallBooleanMethodA;
    void *CallByteMethod;
    void *CallByteMethodV;
    void *CallByteMethodA;
    void *CallCharMethod;
    void *CallCharMethodV;
    void *CallCharMethodA;
    void *CallShortMethod;
    void *CallShortMethodV;
    void *CallShortMethodA;
    jint (*CallIntMethod)(JNIEnv *env, jobject obj, jmethodID methodID, ...);
    void *CallIntMethodV;
    void *CallIntMethodA;
    void *CallLongMethod;
    void *CallLongMethodV;
    void *CallLongMethodA;
    void *CallFloatMethod;
    void *CallFloatMethodV;
    void *CallFloatMethodA;
    void *CallDoubleMethod;
    void *CallDoubleMethodV;
    void *CallDoubleMethodA;
    void (*CallVoidMethod)(JNIEnv *env, jobject obj, jmethodID methodID, ...);
    void *CallVoidMethodV;
    void *CallVoidMethodA;
    void *CallNonvirtualObjectMethod;
    void *CallNonvirtualObjectMethodV;
    void *CallNonvirtualObjectMethodA;
    void *CallNonvirtualBooleanMethod;
    void *CallNonvirtualBooleanMethodV;
    void *CallNonvirtualBooleanMethodA;
    void *CallNonvirtualByteMethod;
    void *CallNonvirtualByteMethodV;
    void *CallNonvirtualByteMethodA;
    void *CallNonvirtualCharMethod;
    void *CallNonvirtualCharMethodV;
    void *CallNonvirtualCharMethodA;
    void *CallNonvirtualShortMethod;
    void *CallNonvirtualShortMethodV;
    void *CallNonvirtualShortMethodA;
    void *CallNonvirtualIntMethod;
    void *CallNonvirtualIntMethodV;
    void *CallNonvirtualIntMethodA;
    void *CallNonvirtualLongMethod;
    void *CallNonvirtualLongMethodV;
    void *CallNonvirtualLongMethodA;
    void *CallNonvirtualFloatMethod;
    void *CallNonvirtualFloatMethodV;
    void *CallNonvirtualFloatMethodA;
    void *CallNonvirtualDoubleMethod;
    void *CallNonvirtualDoubleMethodV;
    void *CallNonvirtualDoubleMethodA;
    void *CallNonvirtualVoidMethod;
    void *CallNonvirtualVoidMethodV;
    void *CallNonvirtualVoidMethodA;
    jfieldID (*GetFieldID)(JNIEnv *env, jclass clazz, const char *name, const char *sig);
    void *GetObjectField;
    void *GetBooleanField;
    void *GetByteField;
    void *GetCharField;
    void *GetShortField;
    void *GetIntField;
    void *GetLongField;
    void *GetFloatField;
    void *GetDoubleField;
    void *SetObjectField;
    void *SetBooleanField;
    void *SetByteField;
    void *SetCharField;
    void *SetShortField;
    void *SetIntField;
    void *SetLongField;
    void *SetFloatField;
    void *SetDoubleField;
    jmethodID (*GetStaticMethodID)(JNIEnv *env, jclass clazz, const char *name, const char *sig);
    jobject (*CallStaticObjectMethod)(JNIEnv *env, jclass clazz, jmethodID methodID, ...);
    void *CallStaticObjectMethodV;
    void *CallStaticObjectMethodA;
    void *CallStaticBooleanMethod;
    void *CallStaticBooleanMethodV;
    void *CallStaticBooleanMethodA;
    void *CallStaticByteMethod;
    void *CallStaticByteMethodV;
    void *CallStaticByteMethodA;
    void *CallStaticCharMethod;
    void *CallStaticCharMethodV;
    void *CallStaticCharMethodA;
    void *CallStaticShortMethod;
    void *CallStaticShortMethodV;
    void *CallStaticShortMethodA;
    jint (*CallStaticIntMethod)(JNIEnv *env, jclass clazz, jmethodID methodID, ...);
    void *CallStaticIntMethodV;
    void *CallStaticIntMethodA;
    void *CallStaticLongMethod;
    void *CallStaticLongMethodV;
    void *CallStaticLongMethodA;
    void *CallStaticFloatMethod;
    void *CallStaticFloatMethodV;
    void *CallStaticFloatMethodA;
    void *CallStaticDoubleMethod;
    void *CallStaticDoubleMethodV;
    void *CallStaticDoubleMethodA;
    void (*CallStaticVoidMethod)(JNIEnv *env, jclass cls, jmethodID methodID, ...);
    void *CallStaticVoidMethodV;
    void *CallStaticVoidMethodA;
    jfieldID (*GetStaticFieldID)(JNIEnv *env, jclass clazz, const char *name, const char *sig);
    jobject (*GetStaticObjectField)(JNIEnv *env, jclass clazz, jfieldID fieldID);
    void *GetStaticBooleanField;
    void *GetStaticByteField;
    void *GetStaticCharField;
    void *GetStaticShortField;
    void *GetStaticIntField;
    void *GetStaticLongField;
    void *GetStaticFloatField;
    void *GetStaticDoubleField;
    void *SetStaticObjectField;
    void *SetStaticBooleanField;
    void *SetStaticByteField;
    void *SetStaticCharField;
    void *SetStaticShortField;
    void *SetStaticIntField;
    void *SetStaticLongField;
    void *SetStaticFloatField;
    void *SetStaticDoubleField;
    void *NewString;
    void *GetStringLength;
    void *GetStringChars;
    void *ReleaseStringChars;
    jstring (*NewStringUTF)(JNIEnv *env, const char *utf);
    void *GetStringUTFLength;
    const char *(*GetStringUTFChars)(JNIEnv *env, jstring str, jboolean *isCopy);
    void (*ReleaseStringUTFChars)(JNIEnv *env, jstring str, const char *chars);
    void *GetArrayLength;
    jobjectArray (*NewObjectArray)(JNIEnv *env, jsize len, jclass clazz, jobject init);
    void *GetObjectArrayElement;
    void (*SetObjectArrayElement)(JNIEnv *env, jobjectArray array, jsize index, jobject val);
    void *NewBooleanArray;
    void *NewByteArray;
    void *NewCharArray;
    void *NewShortArray;
    void *NewIntArray;
    void *NewLongArray;
    void *NewFloatArray;
    void *NewDoubleArray;
    void *GetBooleanArrayElements;
    void *GetByteArrayElements;
    void *GetCharArrayElements;
    void *GetShortArrayElements;
    void *GetIntArrayElements;
    void *GetLongArrayElements;
    void *GetFloatArrayElements;
    void *GetDoubleArrayElements;
    void *ReleaseBooleanArrayElements;
    void *ReleaseByteArrayElements;
    void *ReleaseCharArrayElements;
    void *ReleaseShortArrayElements;
    void *ReleaseIntArrayElements;
    void *ReleaseLongArrayElements;
    void *ReleaseFloatArrayElements;
    void *ReleaseDoubleArrayElements;
    void *GetBooleanArrayRegion;
    void *GetByteArrayRegion;
    void *GetCharArrayRegion;
    void *GetShortArrayRegion;
    void *GetIntArrayRegion;
    void *GetLongArrayRegion;
    void *GetFloatArrayRegion;
    void *GetDoubleArrayRegion;
    void *SetBooleanArrayRegion;
    void *SetByteArrayRegion;
    void *SetCharArrayRegion;
    void *SetShortArrayRegion;
    void *SetIntArrayRegion;
    void *SetLongArrayRegion;
    void *SetFloatArrayRegion;
    void *SetDoubleArrayRegion;
    void *RegisterNatives;
    void *UnregisterNatives;
    void *MonitorEnter;
    void *MonitorExit;
    void *GetJavaVM;
    void *GetStringRegion;
    void *GetStringUTFRegion;
    void *GetPrimitiveArrayCritical;
    void *ReleasePrimitiveArrayCritical;
    void *GetStringCritical;
    void *ReleaseStringCritical;
    void *NewWeakGlobalRef;
    void *DeleteWeakGlobalRef;
    jboolean (*ExceptionCheck)(JNIEnv *env);
};

struct JNIInvokeInterface_ {
    void *reserved0;
    void *reserved1;
    void *reserved2;
    jint (*DestroyJavaVM)(JavaVM *vm);
    jint (*AttachCurrentThread)(JavaVM *vm, void **penv, void *args);
    jint (*DetachCurrentThread)(JavaVM *vm);
    jint (*GetEnv)(JavaVM *vm, void **penv, jint version);
    jint (*AttachCurrentThreadAsDaemon)(JavaVM *vm, void **penv, void *args);
};

typedef struct JavaVMOption {
    char *optionString;
    void *extraInfo;
} JavaVMOption;

typedef struct JavaVMInitArgs {
    jint version;
    jint nOptions;
    JavaVMOption *options;
    jboolean ignoreUnrecognized;
} JavaVMInitArgs;

typedef jint (*ScJniCreateJavaVM)(JavaVM **pvm, void **penv, void *args);

#endif
