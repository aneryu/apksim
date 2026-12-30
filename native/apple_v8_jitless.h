// Local macOS shim for standalone Android V8 libraries under Apple Silicon W^X.
// Android builds of standalone V8 map JIT code pages RWX via mprotect(PROT_READ | PROT_WRITE | PROT_EXEC) without
// MAP_JIT; macOS returns EACCES and V8 aborts on CHECK_EQ(ENOMEM, errno). When an app-space ELF exports V8's embedder
// entry points, enforce --jitless before V8::Initialize and guard embedder Object/Value/Promise/Wasm calls against the
// empty handles produced when WebAssembly is absent in jitless mode.
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <string.h>

typedef void (*V8SetFlagsLenFn)(const char *, size_t);
typedef void (*V8SetFlagsCStrFn)(const char *);
typedef int (*V8InitIntFn)(int);
typedef int (*V8InitVoidFn)(void);
typedef void *(*V8IsoCurFn)(void);
typedef void *(*V8StrUtf8Fn)(void *, const char *, int, int);
typedef void *(*V8ThrowFn)(void *, void *);
typedef void *(*V8ResNewFn)(void *);
typedef void *(*V8ResPromFn)(void *);
typedef uint32_t (*V8ResRejFn)(void *, void *, void *);
typedef void *(*V8PromThen3Fn)(void *, void *, void *, void *);
typedef void *(*V8PromThen2Fn)(void *, void *, void *);
typedef uint32_t (*V8ObjHasFn)(void *, void *, void *);
typedef void *(*V8ObjGetFn)(void *, void *, void *);
typedef void *(*V8ObjCtxFn)(void *, void *);
typedef void *(*V8ObjSelfFn)(void *);
typedef uint32_t (*V8ObjSetFn)(void *, void *, void *, void *);
typedef uint32_t (*V8ObjDefFn)(void *, void *, void *, void *, int);
typedef void *(*V8FnCallFn)(void *, void *, void *, int, void **);
typedef int (*V8ValPredFn)(const void *);
typedef int (*V8ValBoolFn)(const void *, void *);

static struct {
  V8SetFlagsLenFn set_flags_len;
  V8SetFlagsCStrFn set_flags_cstr;
  V8InitIntFn init_int;
  V8InitVoidFn init_void;
  V8IsoCurFn iso_cur;
  V8StrUtf8Fn str_utf8;
  V8ThrowFn throw_exc;
  V8ResNewFn res_new;
  V8ResPromFn res_prom;
  V8ResRejFn res_rej;
  V8PromThen3Fn prom_then3;
  V8PromThen2Fn prom_then2;
  V8ObjHasFn obj_has;
  V8ObjGetFn obj_get;
  V8ObjGetFn obj_gopd;
  V8ObjGetFn obj_gp;
  V8ObjCtxFn obj_gpn;
  V8ObjSelfFn obj_gproto;
  V8ObjSetFn obj_set;
  V8ObjSetFn obj_cdp;
  V8ObjSetFn obj_sp;
  V8ObjDefFn obj_dop;
  V8FnCallFn fn_call;
  V8ValPredFn is_obj;
  V8ValPredFn is_fn;
  V8ValPredFn is_wasm;
  V8ValPredFn is_bool;
  V8ValPredFn is_num;
  V8ValPredFn is_numobj;
  V8ValPredFn is_strobj;
  V8ValPredFn is_bigint;
  V8ValPredFn is_ext;
  V8ValBoolFn bool_val;
} apple_v8;

static void apple_v8_enforce_wx(void) {
  if (apple_v8.set_flags_len) apple_v8.set_flags_len("--jitless", 9);
  else if (apple_v8.set_flags_cstr) apple_v8.set_flags_cstr("--jitless");
}

static void apple_v8_set_flags_len(const char *s, size_t n) {
  V8SetFlagsLenFn fn = apple_v8.set_flags_len;
  if (fn) {
    if (s && n) fn(s, n);
    fn("--jitless", 9);
  }
}

static void apple_v8_set_flags_cstr(const char *s) {
  V8SetFlagsCStrFn fn = apple_v8.set_flags_cstr;
  if (fn) {
    if (s && *s) fn(s);
    fn("--jitless");
  }
}

static int apple_v8_init_int(int arg) {
  apple_v8_enforce_wx();
  return apple_v8.init_int ? apple_v8.init_int(arg) : 0;
}

static int apple_v8_init_void(void) {
  apple_v8_enforce_wx();
  return apple_v8.init_void ? apple_v8.init_void() : 0;
}

static void *apple_v8_make_rejected_promise(void *ctx) {
  if (!ctx || !apple_v8.res_new || !apple_v8.res_prom) return NULL;
  void *res = apple_v8.res_new(ctx);
  if (!res) return NULL;
  if (apple_v8.res_rej && apple_v8.iso_cur && apple_v8.str_utf8) {
    void *iso = apple_v8.iso_cur();
    void *msg = iso ? apple_v8.str_utf8(iso, "WebAssembly disabled in jitless mode", 0, -1) : NULL;
    if (msg) apple_v8.res_rej(res, ctx, msg);
  }
  return apple_v8.res_prom(res);
}

static void *apple_v8_prom_then3(void *self, void *ctx, void *on_ok, void *on_err) {
  if (!ctx || !apple_v8.prom_then3) return NULL;
  if (!self) self = apple_v8_make_rejected_promise(ctx);
  if (!self) return NULL;
  if (on_ok && on_err) return apple_v8.prom_then3(self, ctx, on_ok, on_err);
  if (on_ok && apple_v8.prom_then2) return apple_v8.prom_then2(self, ctx, on_ok);
  return self;
}

static void *apple_v8_prom_then2(void *self, void *ctx, void *handler) {
  if (!ctx || !apple_v8.prom_then2) return NULL;
  if (!self) self = apple_v8_make_rejected_promise(ctx);
  if (!self) return NULL;
  return handler ? apple_v8.prom_then2(self, ctx, handler) : self;
}

static void *apple_v8_wasm_fail(void *iso) {
  if (iso && apple_v8.throw_exc && apple_v8.str_utf8) {
    void *msg = apple_v8.str_utf8(iso, "WebAssembly disabled in jitless mode", 0, -1);
    if (msg) apple_v8.throw_exc(iso, msg);
  }
  return NULL;
}

static uint32_t apple_v8_obj_has(void *self, void *ctx, void *key) {
  return self && ctx && key && apple_v8.obj_has ? apple_v8.obj_has(self, ctx, key) : 0;
}
static void *apple_v8_obj_get(void *self, void *ctx, void *key) {
  return self && ctx && key && apple_v8.obj_get ? apple_v8.obj_get(self, ctx, key) : NULL;
}
static void *apple_v8_obj_gopd(void *self, void *ctx, void *name) {
  return self && ctx && name && apple_v8.obj_gopd ? apple_v8.obj_gopd(self, ctx, name) : NULL;
}
static void *apple_v8_obj_gp(void *self, void *ctx, void *key) {
  return self && ctx && key && apple_v8.obj_gp ? apple_v8.obj_gp(self, ctx, key) : NULL;
}
static void *apple_v8_obj_gpn(void *self, void *ctx) {
  return self && ctx && apple_v8.obj_gpn ? apple_v8.obj_gpn(self, ctx) : NULL;
}
static void *apple_v8_obj_gproto(void *self) {
  return self && apple_v8.obj_gproto ? apple_v8.obj_gproto(self) : NULL;
}
static uint32_t apple_v8_obj_set(void *self, void *ctx, void *key, void *val) {
  return self && ctx && key && val && apple_v8.obj_set ? apple_v8.obj_set(self, ctx, key, val) : 0x0101u;
}
static uint32_t apple_v8_obj_cdp(void *self, void *ctx, void *name, void *val) {
  return self && ctx && name && val && apple_v8.obj_cdp ? apple_v8.obj_cdp(self, ctx, name, val) : 0x0101u;
}
static uint32_t apple_v8_obj_sp(void *self, void *ctx, void *key, void *val) {
  return self && ctx && key && val && apple_v8.obj_sp ? apple_v8.obj_sp(self, ctx, key, val) : 0x0101u;
}
static uint32_t apple_v8_obj_dop(void *self, void *ctx, void *name, void *val, int attr) {
  return self && ctx && name && val && apple_v8.obj_dop ? apple_v8.obj_dop(self, ctx, name, val, attr) : 0x0101u;
}

static void *apple_v8_fn_call(void *self, void *ctx, void *recv, int argc, void **argv) {
  if (!self || !ctx || !apple_v8.fn_call) return NULL;
  if (!recv && apple_v8.iso_cur && apple_v8.str_utf8) {
    void *iso = apple_v8.iso_cur();
    if (iso) recv = apple_v8.str_utf8(iso, "", 0, 0);
    if (!recv) return NULL;
  }
  return apple_v8.fn_call(self, ctx, recv, argc, argv);
}

#define APPLE_V8_PRED(fn, field) \
  static int fn(const void *self) { return self && apple_v8.field ? apple_v8.field(self) : 0; }
APPLE_V8_PRED(apple_v8_is_obj, is_obj)
APPLE_V8_PRED(apple_v8_is_fn, is_fn)
APPLE_V8_PRED(apple_v8_is_wasm, is_wasm)
APPLE_V8_PRED(apple_v8_is_bool, is_bool)
APPLE_V8_PRED(apple_v8_is_num, is_num)
APPLE_V8_PRED(apple_v8_is_numobj, is_numobj)
APPLE_V8_PRED(apple_v8_is_strobj, is_strobj)
APPLE_V8_PRED(apple_v8_is_bigint, is_bigint)
APPLE_V8_PRED(apple_v8_is_ext, is_ext)
#undef APPLE_V8_PRED

static int apple_v8_bool_val(const void *self, void *iso) {
  return self && iso && apple_v8.bool_val ? apple_v8.bool_val(self, iso) : 0;
}

static void *apple_v8_wrap(Module *self, const char *name, void *p) {
  if (!p || (self && self->space)) return p;
  if (strncmp(name, "_ZN2v8", 6) && strncmp(name, "_ZNK2v8", 7)) return p;
  static const struct {
    const char *sym;
    void **slot;
    void *wrapper;
  } wraps[] = {
      {"_ZN2v82V818SetFlagsFromStringEPKcm", (void **)&apple_v8.set_flags_len, (void *)apple_v8_set_flags_len},
      {"_ZN2v82V818SetFlagsFromStringEPKc", (void **)&apple_v8.set_flags_cstr, (void *)apple_v8_set_flags_cstr},
      {"_ZN2v82V810InitializeEi", (void **)&apple_v8.init_int, (void *)apple_v8_init_int},
      {"_ZN2v82V810InitializeEv", (void **)&apple_v8.init_void, (void *)apple_v8_init_void},
      {"_ZN2v87Promise4ThenENS_5LocalINS_7ContextEEENS1_INS_8FunctionEEES5_", (void **)&apple_v8.prom_then3, (void *)apple_v8_prom_then3},
      {"_ZN2v87Promise4ThenENS_5LocalINS_7ContextEEENS1_INS_8FunctionEEE", (void **)&apple_v8.prom_then2, (void *)apple_v8_prom_then2},
      {"_ZN2v816WasmModuleObject7CompileEPNS_7IsolateENS_10MemorySpanIKhEE", NULL, (void *)apple_v8_wasm_fail},
      {"_ZN2v816WasmModuleObject7CompileEPNS_7IsolateENS_10MemorySpanIKhEENS_5LocalINS_5ValueEEE", NULL, (void *)apple_v8_wasm_fail},
      {"_ZN2v816WasmModuleObject11DeserializeEPNS_7IsolateENS_10MemorySpanIKhEES5_NS_5LocalINS_5ValueEEE", NULL, (void *)apple_v8_wasm_fail},
      {"_ZN2v816WasmModuleObject11DeserializeEPNS_7IsolateENS_10MemorySpanIKhEES4_NS_5LocalINS_5ValueEEE", NULL, (void *)apple_v8_wasm_fail},
      {"_ZN2v86Object3HasENS_5LocalINS_7ContextEEENS1_INS_5ValueEEE", (void **)&apple_v8.obj_has, (void *)apple_v8_obj_has},
      {"_ZN2v86Object3GetENS_5LocalINS_7ContextEEENS1_INS_5ValueEEE", (void **)&apple_v8.obj_get, (void *)apple_v8_obj_get},
      {"_ZN2v86Object24GetOwnPropertyDescriptorENS_5LocalINS_7ContextEEENS1_INS_4NameEEE", (void **)&apple_v8.obj_gopd, (void *)apple_v8_obj_gopd},
      {"_ZN2v86Object10GetPrivateENS_5LocalINS_7ContextEEENS1_INS_7PrivateEEE", (void **)&apple_v8.obj_gp, (void *)apple_v8_obj_gp},
      {"_ZN2v86Object16GetPropertyNamesENS_5LocalINS_7ContextEEE", (void **)&apple_v8.obj_gpn, (void *)apple_v8_obj_gpn},
      {"_ZN2v86Object14GetPrototypeV2Ev", (void **)&apple_v8.obj_gproto, (void *)apple_v8_obj_gproto},
      {"_ZN2v86Object3SetENS_5LocalINS_7ContextEEENS1_INS_5ValueEEES5_", (void **)&apple_v8.obj_set, (void *)apple_v8_obj_set},
      {"_ZN2v86Object18CreateDataPropertyENS_5LocalINS_7ContextEEENS1_INS_4NameEEENS1_INS_5ValueEEE", (void **)&apple_v8.obj_cdp, (void *)apple_v8_obj_cdp},
      {"_ZN2v86Object10SetPrivateENS_5LocalINS_7ContextEEENS1_INS_7PrivateEEENS1_INS_5ValueEEE", (void **)&apple_v8.obj_sp, (void *)apple_v8_obj_sp},
      {"_ZN2v86Object17DefineOwnPropertyENS_5LocalINS_7ContextEEENS1_INS_4NameEEENS1_INS_5ValueEEENS_17PropertyAttributeE", (void **)&apple_v8.obj_dop, (void *)apple_v8_obj_dop},
      {"_ZN2v88Function4CallENS_5LocalINS_7ContextEEENS1_INS_5ValueEEEiPS5_", (void **)&apple_v8.fn_call, (void *)apple_v8_fn_call},
      {"_ZNK2v85Value8IsObjectEv", (void **)&apple_v8.is_obj, (void *)apple_v8_is_obj},
      {"_ZNK2v85Value10IsFunctionEv", (void **)&apple_v8.is_fn, (void *)apple_v8_is_fn},
      {"_ZNK2v85Value18IsWasmModuleObjectEv", (void **)&apple_v8.is_wasm, (void *)apple_v8_is_wasm},
      {"_ZNK2v85Value9IsBooleanEv", (void **)&apple_v8.is_bool, (void *)apple_v8_is_bool},
      {"_ZNK2v85Value8IsNumberEv", (void **)&apple_v8.is_num, (void *)apple_v8_is_num},
      {"_ZNK2v85Value14IsNumberObjectEv", (void **)&apple_v8.is_numobj, (void *)apple_v8_is_numobj},
      {"_ZNK2v85Value14IsStringObjectEv", (void **)&apple_v8.is_strobj, (void *)apple_v8_is_strobj},
      {"_ZNK2v85Value8IsBigIntEv", (void **)&apple_v8.is_bigint, (void *)apple_v8_is_bigint},
      {"_ZNK2v85Value10IsExternalEv", (void **)&apple_v8.is_ext, (void *)apple_v8_is_ext},
      {"_ZNK2v85Value12BooleanValueEPNS_7IsolateE", (void **)&apple_v8.bool_val, (void *)apple_v8_bool_val},
  };
  for (size_t i = 0; i < sizeof wraps / sizeof wraps[0]; i++) {
    if (!strcmp(name, wraps[i].sym)) {
      if (wraps[i].slot) *wraps[i].slot = p;
      return wraps[i].wrapper;
    }
  }
  return p;
}

static void apple_v8_on_load(Module *m) {
  if (m->space) return;
  V8SetFlagsLenFn sf_len = (V8SetFlagsLenFn)lookup_in(m, "_ZN2v82V818SetFlagsFromStringEPKcm");
  V8SetFlagsCStrFn sf_cstr = (V8SetFlagsCStrFn)lookup_in(m, "_ZN2v82V818SetFlagsFromStringEPKc");
  V8InitIntFn vi_int = (V8InitIntFn)lookup_in(m, "_ZN2v82V810InitializeEi");
  V8InitVoidFn vi_void = (V8InitVoidFn)lookup_in(m, "_ZN2v82V810InitializeEv");
  if (vi_int) apple_v8.init_int = vi_int;
  if (vi_void) apple_v8.init_void = vi_void;
  if (sf_len || sf_cstr) {
    if (sf_len) apple_v8.set_flags_len = sf_len;
    if (sf_cstr) apple_v8.set_flags_cstr = sf_cstr;
    apple_v8.iso_cur = (V8IsoCurFn)lookup_in(m, "_ZN2v87Isolate10GetCurrentEv");
    apple_v8.str_utf8 = (V8StrUtf8Fn)lookup_in(m, "_ZN2v86String11NewFromUtf8EPNS_7IsolateEPKcNS_13NewStringTypeEi");
    apple_v8.throw_exc = (V8ThrowFn)lookup_in(m, "_ZN2v87Isolate14ThrowExceptionENS_5LocalINS_5ValueEEE");
    apple_v8.res_new = (V8ResNewFn)lookup_in(m, "_ZN2v87Promise8Resolver3NewENS_5LocalINS_7ContextEEE");
    apple_v8.res_prom = (V8ResPromFn)lookup_in(m, "_ZN2v87Promise8Resolver10GetPromiseEv");
    apple_v8.res_rej = (V8ResRejFn)lookup_in(m, "_ZN2v87Promise8Resolver6RejectENS_5LocalINS_7ContextEEENS2_INS_5ValueEEE");
    apple_v8.prom_then3 = (V8PromThen3Fn)lookup_in(m, "_ZN2v87Promise4ThenENS_5LocalINS_7ContextEEENS1_INS_8FunctionEEES5_");
    apple_v8.prom_then2 = (V8PromThen2Fn)lookup_in(m, "_ZN2v87Promise4ThenENS_5LocalINS_7ContextEEENS1_INS_8FunctionEEE");
    apple_v8_enforce_wx();
  }
}
