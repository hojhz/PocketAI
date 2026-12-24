//! Hand-written JNI bindings (no external crates).
//!
//! Layout source: NDK 27.2.12479018 sysroot `usr/include/jni.h`,
//! `struct JNINativeInterface`. Every field is one pointer-sized slot
//! (aarch64 / LP64). Slot indices were derived by parsing jni.h and
//! cross-checked with clang `-fdump-record-layouts` (see tools/):
//! sizeof(JNINativeInterface) == 1864 -> 233 slots of 8 bytes.
//!
//! Verified offsets (bytes -> slot):
//!   ExceptionClear        136  -> 17
//!   DeleteLocalRef        184  -> 23
//!   NewString            1304  -> 163
//!   GetStringLength      1312  -> 164
//!   GetStringChars       1320  -> 165
//!   ReleaseStringChars   1328  -> 166
//!   GetArrayLength       1368  -> 171
//!   GetObjectArrayElement 1384 -> 173
//!   NewByteArray         1408  -> 176
//!   GetByteArrayRegion   1600  -> 200
//!   GetIntArrayRegion    1624  -> 203
//!   SetByteArrayRegion   1664  -> 208
//!   SetIntArrayRegion    1688  -> 211
//!   ExceptionCheck       1824  -> 228

#![allow(non_camel_case_types)]

use core::ffi::c_void;
use core::mem;
use core::ptr;

pub type jboolean = u8;
pub type jbyte = i8;
pub type jchar = u16;
pub type jint = i32;
pub type jlong = i64;
pub type jfloat = f32;
pub type jsize = i32;

pub type jobject = *mut c_void;
pub type jstring = *mut c_void;
pub type jarray = *mut c_void;
pub type jobjectArray = *mut c_void;
pub type jbyteArray = *mut c_void;
pub type jintArray = *mut c_void;

pub const JNI_FALSE: jboolean = 0;
pub const JNI_TRUE: jboolean = 1;
pub const JNI_VERSION_1_6: jint = 0x0001_0006;

/// `JNIEnv*` as received by a JNI native function.
///
/// In C++ `JNIEnv` is `_JNIEnv`, whose single member is
/// `const struct JNINativeInterface* functions`. So `JNIEnv*` is a pointer to
/// a pointer to the function table, and the native function passes the same
/// `env` value as the first argument to table entries.
pub type JniEnvPtr = *const *const JNINativeInterface;

const IDX_EXCEPTION_CLEAR: usize = 17;
const IDX_DELETE_LOCAL_REF: usize = 23;
const IDX_NEW_STRING: usize = 163;
const IDX_GET_STRING_LENGTH: usize = 164;
const IDX_GET_STRING_CHARS: usize = 165;
const IDX_RELEASE_STRING_CHARS: usize = 166;
const IDX_GET_ARRAY_LENGTH: usize = 171;
const IDX_GET_OBJECT_ARRAY_ELEMENT: usize = 173;
const IDX_NEW_BYTE_ARRAY: usize = 176;
const IDX_GET_BYTE_ARRAY_REGION: usize = 200;
const IDX_GET_INT_ARRAY_REGION: usize = 203;
const IDX_SET_BYTE_ARRAY_REGION: usize = 208;
const IDX_SET_INT_ARRAY_REGION: usize = 211;
const IDX_EXCEPTION_CHECK: usize = 228;

const SLOT_COUNT: usize = 233;

/// Repr of `struct JNINativeInterface` (a plain array of function pointers).
#[repr(C)]
pub struct JNINativeInterface {
    slots: [*const c_void; SLOT_COUNT],
}

const _: () = assert!(mem::size_of::<JNINativeInterface>() == 1864);
const _: () = assert!(mem::size_of::<*const c_void>() == mem::size_of::<extern "system" fn()>());

#[inline]
unsafe fn slot(env: JniEnvPtr, index: usize) -> *const c_void {
    let table: *const JNINativeInterface = *env;
    (*table).slots[index]
}

#[allow(dead_code)]
pub unsafe fn exception_clear(env: JniEnvPtr) {
    let f: extern "system" fn(JniEnvPtr) =
        mem::transmute::<*const c_void, extern "system" fn(JniEnvPtr)>(slot(env, IDX_EXCEPTION_CLEAR));
    f(env);
}

pub unsafe fn exception_check(env: JniEnvPtr) -> bool {
    let f: extern "system" fn(JniEnvPtr) -> jboolean = mem::transmute(slot(env, IDX_EXCEPTION_CHECK));
    f(env) != 0
}

pub unsafe fn delete_local_ref(env: JniEnvPtr, obj: jobject) {
    let f: extern "system" fn(JniEnvPtr, jobject) = mem::transmute(slot(env, IDX_DELETE_LOCAL_REF));
    f(env, obj);
}

pub unsafe fn new_string(env: JniEnvPtr, chars: *const jchar, len: jsize) -> jstring {
    let f: extern "system" fn(JniEnvPtr, *const jchar, jsize) -> jstring =
        mem::transmute(slot(env, IDX_NEW_STRING));
    f(env, chars, len)
}

pub unsafe fn get_string_length(env: JniEnvPtr, value: jstring) -> jsize {
    let f: extern "system" fn(JniEnvPtr, jstring) -> jsize =
        mem::transmute(slot(env, IDX_GET_STRING_LENGTH));
    f(env, value)
}

pub unsafe fn get_string_chars(env: JniEnvPtr, value: jstring) -> *const jchar {
    let f: extern "system" fn(JniEnvPtr, jstring, *mut jboolean) -> *const jchar =
        mem::transmute(slot(env, IDX_GET_STRING_CHARS));
    f(env, value, ptr::null_mut())
}

pub unsafe fn release_string_chars(env: JniEnvPtr, value: jstring, chars: *const jchar) {
    let f: extern "system" fn(JniEnvPtr, jstring, *const jchar) =
        mem::transmute(slot(env, IDX_RELEASE_STRING_CHARS));
    f(env, value, chars);
}

pub unsafe fn get_array_length(env: JniEnvPtr, array: jarray) -> jsize {
    let f: extern "system" fn(JniEnvPtr, jarray) -> jsize =
        mem::transmute(slot(env, IDX_GET_ARRAY_LENGTH));
    f(env, array)
}

pub unsafe fn get_object_array_element(
    env: JniEnvPtr,
    array: jobjectArray,
    index: jsize,
) -> jobject {
    let f: extern "system" fn(JniEnvPtr, jobjectArray, jsize) -> jobject =
        mem::transmute(slot(env, IDX_GET_OBJECT_ARRAY_ELEMENT));
    f(env, array, index)
}

pub unsafe fn new_byte_array(env: JniEnvPtr, len: jsize) -> jbyteArray {
    let f: extern "system" fn(JniEnvPtr, jsize) -> jbyteArray =
        mem::transmute(slot(env, IDX_NEW_BYTE_ARRAY));
    f(env, len)
}

pub unsafe fn set_byte_array_region(
    env: JniEnvPtr,
    array: jbyteArray,
    start: jsize,
    len: jsize,
    buf: *const jbyte,
) {
    let f: extern "system" fn(JniEnvPtr, jbyteArray, jsize, jsize, *const jbyte) =
        mem::transmute(slot(env, IDX_SET_BYTE_ARRAY_REGION));
    f(env, array, start, len, buf);
}

pub unsafe fn get_byte_array_region(
    env: JniEnvPtr,
    array: jbyteArray,
    start: jsize,
    len: jsize,
    buf: *mut jbyte,
) {
    let f: extern "system" fn(JniEnvPtr, jbyteArray, jsize, jsize, *mut jbyte) =
        mem::transmute(slot(env, IDX_GET_BYTE_ARRAY_REGION));
    f(env, array, start, len, buf);
}

pub unsafe fn get_int_array_region(
    env: JniEnvPtr,
    array: jintArray,
    start: jsize,
    len: jsize,
    buf: *mut jint,
) {
    let f: extern "system" fn(JniEnvPtr, jintArray, jsize, jsize, *mut jint) =
        mem::transmute(slot(env, IDX_GET_INT_ARRAY_REGION));
    f(env, array, start, len, buf);
}

pub unsafe fn set_int_array_region(
    env: JniEnvPtr,
    array: jintArray,
    start: jsize,
    len: jsize,
    buf: *const jint,
) {
    let f: extern "system" fn(JniEnvPtr, jintArray, jsize, jsize, *const jint) =
        mem::transmute(slot(env, IDX_SET_INT_ARRAY_REGION));
    f(env, array, start, len, buf);
}
