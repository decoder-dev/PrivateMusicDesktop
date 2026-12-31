//! JNI adapter for this application's Android Keystore-backed session slot.
//! Resolve the app class on the JNI entry thread; workers retain only a VM and a global
//! object reference. Never expose a Java exception message or a serialized credential.
use jni::errors::Result as JniResult;
use jni::objects::{GlobalRef, JObject, JString, JValue};
use jni::{JNIEnv, JavaVM};
use pm_engine::store::BlobBackend;
use pm_engine::{Error, Result};

const CLASS: &str = "com/dec/privatemusic/player/SessionStore";

fn unavailable() -> Error {
    Error::Transport("Android session storage unavailable".to_owned())
}

// A Java throw leaves the VM thread with a pending exception. Clear it before
// returning even when the thread was already attached by Kotlin or another worker.
// Do not use ExceptionDescribe: its diagnostics may contain credential material.
fn checked<T>(env: &JNIEnv, result: JniResult<T>) -> Result<T> {
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(unavailable());
    }
    result.map_err(|_| unavailable())
}

pub(super) struct AndroidSessionBlob {
    vm: JavaVM,
    object: GlobalRef,
}

impl AndroidSessionBlob {
    pub(super) fn new(env: &mut JNIEnv, context: &JObject) -> Result<Self> {
        let vm = env.get_java_vm().map_err(|_| unavailable())?;
        let result = env.with_local_frame(16, |env| -> JniResult<GlobalRef> {
            let class = env.find_class(CLASS)?;
            // Reject a package with a broken/renamed JNI contract at startup rather
            // than reporting a successful persistent sign-in that cannot be restored.
            env.get_method_id(&class, "readBlob", "()Ljava/lang/String;")?;
            env.get_method_id(&class, "writeBlob", "(Ljava/lang/String;)V")?;
            env.get_method_id(&class, "removeBlob", "()V")?;
            let object = env.new_object(
                &class,
                "(Landroid/content/Context;)V",
                &[JValue::Object(context)],
            )?;
            env.new_global_ref(object)
        });
        let object = checked(env, result)?;
        if object.as_obj().is_null() {
            return Err(unavailable());
        }
        Ok(Self { vm, object })
    }

    fn call<T>(&self, work: impl FnOnce(&mut JNIEnv) -> JniResult<T>) -> Result<T> {
        let mut env = self.vm.attach_current_thread().map_err(|_| unavailable())?;
        // Bound local references also for many calls on an already-attached thread.
        let result = env.with_local_frame(16, work);
        checked(&env, result)
    }
}

impl BlobBackend for AndroidSessionBlob {
    fn read(&self) -> Result<Option<String>> {
        self.call(|env| {
            let raw = env
                .call_method(
                    self.object.as_obj(),
                    "readBlob",
                    "()Ljava/lang/String;",
                    &[],
                )?
                .l()?;
            if raw.is_null() {
                return Ok(None);
            }
            let raw = JString::from(raw);
            let text: String = env.get_string(&raw)?.into();
            Ok(Some(text))
        })
    }

    fn write(&self, text: &str) -> Result<()> {
        self.call(|env| {
            let raw = env.new_string(text)?;
            env.call_method(
                self.object.as_obj(),
                "writeBlob",
                "(Ljava/lang/String;)V",
                &[JValue::Object(raw.as_ref())],
            )?
            .v()
        })
    }

    fn remove(&self) -> Result<()> {
        self.call(|env| {
            env.call_method(self.object.as_obj(), "removeBlob", "()V", &[])?
                .v()
        })
    }
}
