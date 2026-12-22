// Copyright (c) 2026 Shane Smith / Sassy Consulting LLC. All rights reserved.
// Proprietary source. This notice is Copyright Management Information (17 U.S.C. 1202); removal or alteration prohibited.
//! JNI calls that never leave a Java exception pending (NATIVE-004).
//!
//! When a Java method throws, the `jni` crate returns `Err(JavaException)` but
//! leaves the exception pending. Any further JNI call other than the exception
//! functions is then undefined behaviour (a hard abort under CheckJNI), and on
//! Rust-owned threads that never return to Java the exception is never
//! delivered, so every later call on that thread fails too. These wrappers
//! log and clear it at the failure site.

use jni::descriptors::Desc;
use jni::objects::{JClass, JObject, JValue, JValueOwned};
use jni::strings::JNIString;
use jni::JNIEnv;

pub trait JniClean<'local> {
    /// Log and clear a pending Java exception, if any.
    fn clear_exception(&mut self);

    fn call_clean<'other, O, S, T>(
        &mut self,
        obj: O,
        name: S,
        sig: T,
        args: &[JValue],
    ) -> jni::errors::Result<JValueOwned<'local>>
    where
        O: AsRef<JObject<'other>>,
        S: Into<JNIString>,
        T: Into<JNIString> + AsRef<str>;

    fn call_static_clean<'other, C, S, T>(
        &mut self,
        class: C,
        name: S,
        sig: T,
        args: &[JValue],
    ) -> jni::errors::Result<JValueOwned<'local>>
    where
        C: Desc<'local, JClass<'other>>,
        S: Into<JNIString>,
        T: Into<JNIString> + AsRef<str>;

    fn find_class_clean<S>(&mut self, name: S) -> jni::errors::Result<JClass<'local>>
    where
        S: Into<JNIString>;
}

impl<'local> JniClean<'local> for JNIEnv<'local> {
    fn clear_exception(&mut self) {
        if self.exception_check().unwrap_or(false) {
            let _ = self.exception_describe();
            let _ = self.exception_clear();
        }
    }

    fn call_clean<'other, O, S, T>(
        &mut self,
        obj: O,
        name: S,
        sig: T,
        args: &[JValue],
    ) -> jni::errors::Result<JValueOwned<'local>>
    where
        O: AsRef<JObject<'other>>,
        S: Into<JNIString>,
        T: Into<JNIString> + AsRef<str>,
    {
        let r = self.call_method(obj, name, sig, args);
        if r.is_err() {
            self.clear_exception();
        }
        r
    }

    fn call_static_clean<'other, C, S, T>(
        &mut self,
        class: C,
        name: S,
        sig: T,
        args: &[JValue],
    ) -> jni::errors::Result<JValueOwned<'local>>
    where
        C: Desc<'local, JClass<'other>>,
        S: Into<JNIString>,
        T: Into<JNIString> + AsRef<str>,
    {
        let r = self.call_static_method(class, name, sig, args);
        if r.is_err() {
            self.clear_exception();
        }
        r
    }

    fn find_class_clean<S>(&mut self, name: S) -> jni::errors::Result<JClass<'local>>
    where
        S: Into<JNIString>,
    {
        let r = self.find_class(name);
        if r.is_err() {
            self.clear_exception();
        }
        r
    }
}
