// Use real infrastructure time for X.509 validity, leaving Android/JS wall time
// under benchmark control. Node exports the OpenSSL symbols used here.
#include <node.h>
#include <openssl/ssl.h>
#include <stdint.h>
#include <time.h>

static thread_local int64_t epoch_ms;
static thread_local int64_t boot_ms;
static thread_local bool configured;

static int verify_at_real_time(X509_STORE_CTX *store, void *unused) {
  (void)unused;
  struct timespec now;
  if (!configured || clock_gettime(CLOCK_BOOTTIME, &now) != 0) {
    X509_STORE_CTX_set_error(store, X509_V_ERR_APPLICATION_VERIFICATION);
    return 0;
  }
  int64_t elapsed = (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000 - boot_ms;
  if (elapsed < 0 || elapsed > INT64_C(604800000)) {
    X509_STORE_CTX_set_error(store, X509_V_ERR_APPLICATION_VERIFICATION);
    return 0;
  }
  X509_VERIFY_PARAM_set_time(X509_STORE_CTX_get0_param(store),
                            (time_t)((epoch_ms + elapsed) / 1000));
  // Keep OpenSSL's complete chain verification and Node's hostname check.
  return X509_verify_cert(store);
}

static void fail(v8::Isolate *isolate, const char *message) {
  isolate->ThrowException(v8::Exception::Error(
      v8::String::NewFromUtf8(isolate, message).ToLocalChecked()));
}

static void configure(const v8::FunctionCallbackInfo<v8::Value> &args) {
  auto context = args.GetIsolate()->GetCurrentContext();
  if (args.Length() != 2 || !args[0]->IsNumber() || !args[1]->IsNumber()) {
    return fail(args.GetIsolate(), "invalid TLS clock anchor");
  }
  int64_t epoch = args[0]->IntegerValue(context).FromMaybe(-1);
  int64_t boot = args[1]->IntegerValue(context).FromMaybe(-1);
  if (epoch <= 0 || boot < 0) return fail(args.GetIsolate(), "invalid TLS clock anchor");
  epoch_ms = epoch;
  boot_ms = boot;
  configured = true;
}

static void install(const v8::FunctionCallbackInfo<v8::Value> &args) {
  if (!configured || args.Length() != 1 || !args[0]->IsExternal()) {
    return fail(args.GetIsolate(), "TLS clock requires a native SecureContext");
  }
  // SecureContext._external is a V8 External, not a Node-API ExternalWrapper.
  auto context = static_cast<SSL_CTX *>(args[0].As<v8::External>()->Value());
  if (!context) return fail(args.GetIsolate(), "TLS clock received a closed context");
  SSL_CTX_set_cert_verify_callback(context, verify_at_real_time, NULL);
}

static void boottime(const v8::FunctionCallbackInfo<v8::Value> &args) {
  struct timespec now;
  if (clock_gettime(CLOCK_BOOTTIME, &now) != 0) {
    return fail(args.GetIsolate(), "could not read the infrastructure clock");
  }
  args.GetReturnValue().Set(v8::Number::New(args.GetIsolate(),
      (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000));
}

NODE_MODULE_INIT() {
  NODE_SET_METHOD(exports, "configure", configure);
  NODE_SET_METHOD(exports, "install", install);
  NODE_SET_METHOD(exports, "boottime", boottime);
}
