// Local JNI null-jfieldID guard for probes of ART-only fields.
// On Android (ART), native probes of ART-private fields succeed in GetFieldID/GetStaticFieldID and immediately pass
// the returned jfieldID without a null check. On HotSpot those fields are absent, leaving a pending NoSuchFieldError
// and a NULL jfieldID that crashes HotSpot if dereferenced. Intercept field accessors and ToReflectedField so NULL
// jfieldIDs return 0/NULL (leaving the pending exception untouched). Set APKSIM_TRACE_JNI_NULL=1 to log hits.
#pragma once
#include <jni.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// Sentinel jfieldID and readable zeroed buffer for ART's java.lang.reflect.Executable.artMethod (J).
// On API >= 30, native JNI-hooking probes look up Executable.artMethod and immediately scan words at the returned
// address without checking for NULL or a pending NoSuchFieldError. Returning a sentinel + zeroed buffer lets such
// probes fail cleanly without segfaulting HotSpot.
static int art_method_field_sentinel;
static uint64_t art_method_zero_buf[128];

static struct {
  jclass executable;
  jfieldID (JNICALL *GetFieldID)(JNIEnv *, jclass, const char *, const char *);
  jfieldID (JNICALL *GetStaticFieldID)(JNIEnv *, jclass, const char *, const char *);
  jobject (JNICALL *ToReflectedField)(JNIEnv *, jclass, jfieldID, jboolean);
  jobject (JNICALL *GetObjectField)(JNIEnv *, jobject, jfieldID);
  jboolean (JNICALL *GetBooleanField)(JNIEnv *, jobject, jfieldID);
  jbyte (JNICALL *GetByteField)(JNIEnv *, jobject, jfieldID);
  jchar (JNICALL *GetCharField)(JNIEnv *, jobject, jfieldID);
  jshort (JNICALL *GetShortField)(JNIEnv *, jobject, jfieldID);
  jint (JNICALL *GetIntField)(JNIEnv *, jobject, jfieldID);
  jlong (JNICALL *GetLongField)(JNIEnv *, jobject, jfieldID);
  jfloat (JNICALL *GetFloatField)(JNIEnv *, jobject, jfieldID);
  jdouble (JNICALL *GetDoubleField)(JNIEnv *, jobject, jfieldID);
  void (JNICALL *SetObjectField)(JNIEnv *, jobject, jfieldID, jobject);
  void (JNICALL *SetBooleanField)(JNIEnv *, jobject, jfieldID, jboolean);
  void (JNICALL *SetByteField)(JNIEnv *, jobject, jfieldID, jbyte);
  void (JNICALL *SetCharField)(JNIEnv *, jobject, jfieldID, jchar);
  void (JNICALL *SetShortField)(JNIEnv *, jobject, jfieldID, jshort);
  void (JNICALL *SetIntField)(JNIEnv *, jobject, jfieldID, jint);
  void (JNICALL *SetLongField)(JNIEnv *, jobject, jfieldID, jlong);
  void (JNICALL *SetFloatField)(JNIEnv *, jobject, jfieldID, jfloat);
  void (JNICALL *SetDoubleField)(JNIEnv *, jobject, jfieldID, jdouble);
  jobject (JNICALL *GetStaticObjectField)(JNIEnv *, jclass, jfieldID);
  jboolean (JNICALL *GetStaticBooleanField)(JNIEnv *, jclass, jfieldID);
  jbyte (JNICALL *GetStaticByteField)(JNIEnv *, jclass, jfieldID);
  jchar (JNICALL *GetStaticCharField)(JNIEnv *, jclass, jfieldID);
  jshort (JNICALL *GetStaticShortField)(JNIEnv *, jclass, jfieldID);
  jint (JNICALL *GetStaticIntField)(JNIEnv *, jclass, jfieldID);
  jlong (JNICALL *GetStaticLongField)(JNIEnv *, jclass, jfieldID);
  jfloat (JNICALL *GetStaticFloatField)(JNIEnv *, jclass, jfieldID);
  jdouble (JNICALL *GetStaticDoubleField)(JNIEnv *, jclass, jfieldID);
  void (JNICALL *SetStaticObjectField)(JNIEnv *, jclass, jfieldID, jobject);
  void (JNICALL *SetStaticBooleanField)(JNIEnv *, jclass, jfieldID, jboolean);
  void (JNICALL *SetStaticByteField)(JNIEnv *, jclass, jfieldID, jbyte);
  void (JNICALL *SetStaticCharField)(JNIEnv *, jclass, jfieldID, jchar);
  void (JNICALL *SetStaticShortField)(JNIEnv *, jclass, jfieldID, jshort);
  void (JNICALL *SetStaticIntField)(JNIEnv *, jclass, jfieldID, jint);
  void (JNICALL *SetStaticLongField)(JNIEnv *, jclass, jfieldID, jlong);
  void (JNICALL *SetStaticFloatField)(JNIEnv *, jclass, jfieldID, jfloat);
  void (JNICALL *SetStaticDoubleField)(JNIEnv *, jclass, jfieldID, jdouble);
  int trace;
} jni_null_guard;

static __thread char jni_null_last_miss[128];

static void jni_null_note_miss(const char *name, const char *sig) {
  if (!jni_null_guard.trace) return;
  snprintf(jni_null_last_miss, sizeof jni_null_last_miss, "%s %s", name ? name : "?", sig ? sig : "?");
}

static void jni_null_trace(const char *fn) {
  if (!jni_null_guard.trace) return;
  static _Atomic int logged;
  if (atomic_fetch_add(&logged, 1) < 32) {
    if (jni_null_last_miss[0]) {
      fprintf(stderr, "[apksim] jni null jfieldID in %s (last missed: %s; leaving exception pending)\n",
          fn, jni_null_last_miss);
    } else {
      fprintf(stderr, "[apksim] jni null jfieldID in %s (leaving exception pending)\n", fn);
    }
  }
}

static jfieldID JNICALL s_ng_GetFieldID(JNIEnv *env, jclass cls, const char *name, const char *sig) {
  if (cls && name && sig && sig[0] == 'J' && sig[1] == '\0' && !strcmp(name, "artMethod") &&
      jni_null_guard.executable && !(*env)->ExceptionCheck(env) &&
      (*env)->IsAssignableFrom(env, cls, jni_null_guard.executable)) {
    return (jfieldID)&art_method_field_sentinel;
  }
  jfieldID id = jni_null_guard.GetFieldID(env, cls, name, sig);
  if (!id) jni_null_note_miss(name, sig);
  return id;
}

static jfieldID JNICALL s_ng_GetStaticFieldID(JNIEnv *env, jclass cls, const char *name, const char *sig) {
  jfieldID id = jni_null_guard.GetStaticFieldID(env, cls, name, sig);
  if (!id) jni_null_note_miss(name, sig);
  return id;
}

static jobject JNICALL s_ng_ToReflectedField(JNIEnv *env, jclass cls, jfieldID id, jboolean is_static) {
  if (__builtin_expect(!id || id == (jfieldID)&art_method_field_sentinel, 0)) {
    if (!id) jni_null_trace("ToReflectedField");
    return NULL;
  }
  return jni_null_guard.ToReflectedField(env, cls, id, is_static);
}

#define NG_GET_FIELD(Name, Ret, Zero) \
  static Ret JNICALL s_ng_Get##Name##Field(JNIEnv *env, jobject obj, jfieldID id) { \
    if (__builtin_expect(!id || id == (jfieldID)&art_method_field_sentinel, 0)) { \
      if (!id) jni_null_trace("Get" #Name "Field"); \
      return (Zero); \
    } \
    return jni_null_guard.Get##Name##Field(env, obj, id); \
  } \
  static Ret JNICALL s_ng_GetStatic##Name##Field(JNIEnv *env, jclass cls, jfieldID id) { \
    if (__builtin_expect(!id || id == (jfieldID)&art_method_field_sentinel, 0)) { \
      if (!id) jni_null_trace("GetStatic" #Name "Field"); \
      return (Zero); \
    } \
    return jni_null_guard.GetStatic##Name##Field(env, cls, id); \
  }

#define NG_SET_FIELD(Name, Val) \
  static void JNICALL s_ng_Set##Name##Field(JNIEnv *env, jobject obj, jfieldID id, Val v) { \
    if (__builtin_expect(!id || id == (jfieldID)&art_method_field_sentinel, 0)) { \
      if (!id) jni_null_trace("Set" #Name "Field"); \
      return; \
    } \
    jni_null_guard.Set##Name##Field(env, obj, id, v); \
  } \
  static void JNICALL s_ng_SetStatic##Name##Field(JNIEnv *env, jclass cls, jfieldID id, Val v) { \
    if (__builtin_expect(!id || id == (jfieldID)&art_method_field_sentinel, 0)) { \
      if (!id) jni_null_trace("SetStatic" #Name "Field"); \
      return; \
    } \
    jni_null_guard.SetStatic##Name##Field(env, cls, id, v); \
  }

NG_GET_FIELD(Object, jobject, NULL)
NG_GET_FIELD(Boolean, jboolean, 0)
NG_GET_FIELD(Byte, jbyte, 0)
NG_GET_FIELD(Char, jchar, 0)
NG_GET_FIELD(Short, jshort, 0)
NG_GET_FIELD(Int, jint, 0)
NG_GET_FIELD(Float, jfloat, 0.0f)
NG_GET_FIELD(Double, jdouble, 0.0)

static jlong JNICALL s_ng_GetLongField(JNIEnv *env, jobject obj, jfieldID id) {
  if (__builtin_expect(!id, 0)) { jni_null_trace("GetLongField"); return 0; }
  if (__builtin_expect(id == (jfieldID)&art_method_field_sentinel, 0)) return (jlong)(uintptr_t)art_method_zero_buf;
  return jni_null_guard.GetLongField(env, obj, id);
}
static jlong JNICALL s_ng_GetStaticLongField(JNIEnv *env, jclass cls, jfieldID id) {
  if (__builtin_expect(!id || id == (jfieldID)&art_method_field_sentinel, 0)) {
    if (!id) jni_null_trace("GetStaticLongField");
    return 0;
  }
  return jni_null_guard.GetStaticLongField(env, cls, id);
}

NG_SET_FIELD(Object, jobject)
NG_SET_FIELD(Boolean, jboolean)
NG_SET_FIELD(Byte, jbyte)
NG_SET_FIELD(Char, jchar)
NG_SET_FIELD(Short, jshort)
NG_SET_FIELD(Int, jint)
NG_SET_FIELD(Long, jlong)
NG_SET_FIELD(Float, jfloat)
NG_SET_FIELD(Double, jdouble)

#undef NG_GET_FIELD
#undef NG_SET_FIELD

static void jni_null_guard_install(JNIEnv *env, struct JNINativeInterface_ *table) {
  const char *t = getenv("APKSIM_TRACE_JNI_NULL");
  jni_null_guard.trace = (t && t[0] == '1' && t[1] == '\0');
  jclass exec = (*env)->FindClass(env, "java/lang/reflect/Executable");
  if (exec) {
    jni_null_guard.executable = (*env)->NewGlobalRef(env, exec);
    (*env)->DeleteLocalRef(env, exec);
  } else {
    (*env)->ExceptionClear(env);
  }
#define NG_WIRE(Slot) do { jni_null_guard.Slot = table->Slot; table->Slot = s_ng_##Slot; } while (0)
  NG_WIRE(GetFieldID);
  NG_WIRE(GetStaticFieldID);
  NG_WIRE(ToReflectedField);
  NG_WIRE(GetObjectField); NG_WIRE(GetBooleanField); NG_WIRE(GetByteField);
  NG_WIRE(GetCharField); NG_WIRE(GetShortField); NG_WIRE(GetIntField);
  NG_WIRE(GetLongField); NG_WIRE(GetFloatField); NG_WIRE(GetDoubleField);
  NG_WIRE(SetObjectField); NG_WIRE(SetBooleanField); NG_WIRE(SetByteField);
  NG_WIRE(SetCharField); NG_WIRE(SetShortField); NG_WIRE(SetIntField);
  NG_WIRE(SetLongField); NG_WIRE(SetFloatField); NG_WIRE(SetDoubleField);
  NG_WIRE(GetStaticObjectField); NG_WIRE(GetStaticBooleanField); NG_WIRE(GetStaticByteField);
  NG_WIRE(GetStaticCharField); NG_WIRE(GetStaticShortField); NG_WIRE(GetStaticIntField);
  NG_WIRE(GetStaticLongField); NG_WIRE(GetStaticFloatField); NG_WIRE(GetStaticDoubleField);
  NG_WIRE(SetStaticObjectField); NG_WIRE(SetStaticBooleanField); NG_WIRE(SetStaticByteField);
  NG_WIRE(SetStaticCharField); NG_WIRE(SetStaticShortField); NG_WIRE(SetStaticIntField);
  NG_WIRE(SetStaticLongField); NG_WIRE(SetStaticFloatField); NG_WIRE(SetStaticDoubleField);
#undef NG_WIRE
}
