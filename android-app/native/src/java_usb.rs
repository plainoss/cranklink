//! JNI adapter bridging Android USB Host bulk transfers to `cranklink::platform::Port`.
use cranklink::platform::Port;
use jni::{
    objects::{GlobalRef, JByteArray, JObject, JString, JValue},
    JNIEnv, JavaVM,
};
use std::{
    io::{self, Read, Write},
    sync::Arc,
    time::Duration,
};

pub(crate) struct JavaUsbPort {
    vm: Arc<JavaVM>,
    object: GlobalRef,
    timeout_ms: i32,
}

impl JavaUsbPort {
    pub(crate) fn new(env: &mut JNIEnv<'_>, object: GlobalRef) -> anyhow::Result<Self> {
        Ok(Self {
            vm: Arc::new(env.get_java_vm()?),
            object,
            timeout_ms: 100,
        })
    }

    fn call<T>(
        &self,
        op: impl FnOnce(&mut JNIEnv<'_>, &JObject<'_>) -> jni::errors::Result<T>,
    ) -> io::Result<T> {
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|e| io::Error::other(format!("attach native USB thread: {e}")))?;
        env.with_local_frame(16, |env| match op(env, self.object.as_obj()) {
            Ok(result) => Ok(result),
            Err(error) => {
                let exception = env.exception_occurred().ok();
                let _ = env.exception_clear();
                let message = exception.filter(|e| !e.is_null()).and_then(|exception| {
                    let text = env
                        .call_method(exception, "toString", "()Ljava/lang/String;", &[])
                        .ok()?
                        .l()
                        .ok()?;
                    let string: String = env.get_string(&JString::from(text)).ok()?.into();
                    Some(string)
                });
                let _ = env.exception_clear();
                anyhow::bail!(
                    "Android USB: {}",
                    message.unwrap_or_else(|| error.to_string())
                )
            }
        })
        .map_err(io::Error::other)
    }
}

impl Read for JavaUsbPort {
    fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
        if bytes.is_empty() {
            return Ok(0);
        }
        let max_len = bytes.len().min(i32::MAX as usize) as i32;
        let timeout = self.timeout_ms;
        let data = self.call(|env, object| {
            let array = env
                .call_method(
                    object,
                    "read",
                    "(II)[B",
                    &[JValue::Int(max_len), JValue::Int(timeout)],
                )?
                .l()?;
            env.convert_byte_array(JByteArray::from(array))
        })?;
        if data.is_empty() {
            return Err(io::Error::new(
                io::ErrorKind::TimedOut,
                "USB read timed out",
            ));
        }
        if data.len() > bytes.len() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "Android USB read exceeded requested buffer",
            ));
        }
        bytes[..data.len()].copy_from_slice(&data);
        Ok(data.len())
    }
}

impl Write for JavaUsbPort {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.is_empty() {
            return Ok(0);
        }
        let timeout = self.timeout_ms;
        let written = self.call(|env, object| {
            let array = env.byte_array_from_slice(bytes)?;
            env.call_method(
                object,
                "write",
                "([BI)I",
                &[JValue::Object(array.as_ref()), JValue::Int(timeout)],
            )?
            .i()
        })?;
        if written < 0 || written as usize != bytes.len() {
            return Err(io::Error::other(format!(
                "incomplete Android USB write {written}/{}",
                bytes.len()
            )));
        }
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Port for JavaUsbPort {
    fn set_timeout(&mut self, timeout: Duration) -> io::Result<()> {
        self.timeout_ms = timeout.as_millis().clamp(1, i32::MAX as u128) as i32;
        Ok(())
    }
}

impl Drop for JavaUsbPort {
    fn drop(&mut self) {
        let _ = self.call(|env, object| {
            env.call_method(object, "close", "()V", &[])?;
            Ok(())
        });
    }
}
