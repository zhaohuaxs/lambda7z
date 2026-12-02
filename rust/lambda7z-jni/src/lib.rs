//! JNI 薄壳：把 `sevenzip-src` 的三个操作暴露给 Java。
//!
//! 设计取舍：
//!
//! * **注册式绑定**（`JNI_OnLoad` + `RegisterNatives`）而不是 `Java_io_github_...`
//!   命名导出——名字修饰一旦被 R8 改名或包名调整就断。
//! * **工作目录必须由 Java 侧给**：`sevenzip-src` 把引擎日志写到 `LOG_DIR`，
//!   未设置时退回 `std::env::temp_dir()`，而在 Android 上那是 `/data/local/tmp`，
//!   应用进程不可写。所以 `init()` 要先调一次 `set_log_dir`。
//! * **内容走流式回调**：`native_extract_stream` 把 chunk 直接推给 Java 的
//!   `OutputStream`，不在 native 侧攒整个条目——消费方是文件就落盘、是队列就背压，
//!   内存占用与条目大小无关。
//! * **异常只抛一个类**（`Lambda7zException`，带 code + 英文摘要 + 引擎原文），
//!   子类细分留给 Java 边界做：native 少一个类名依赖，R8 少一条规则。
//! * **错误码是从中文文案反推的**（`classify`），属于过渡方案：等
//!   `sevenzip_src::Error` 结构化之后改成直接取 kind。

use std::ffi::c_void;
use std::path::Path;

use jni::objects::{JClass, JObject, JString, JThrowable, JValue};
use jni::sys::{JNI_VERSION_1_6, jbyteArray, jint};
use jni::{JNIEnv, JavaVM, NativeMethod};

/// Java 侧的入口类，必须与 `consumer-rules.pro` 的 keep 规则一致。
const FACADE_CLASS: &str = "io/github/zhaohuaxs/lambda7z/Lambda7z";
const EXCEPTION_CLASS: &str = "io/github/zhaohuaxs/lambda7z/Lambda7zException";

// 与 Lambda7zException 里的常量一一对应。
const WRONG_PASSWORD: i32 = 1;
const UNSUPPORTED_METHOD: i32 = 2;
const NOT_FOUND: i32 = 3;
const DATA_ERROR: i32 = 4;
const IO: i32 = 5;
const NEED_PASSWORD: i32 = 6;

#[unsafe(no_mangle)]
pub extern "system" fn JNI_OnLoad(vm: JavaVM, _reserved: *mut c_void) -> jint {
    let mut env = match vm.get_env() {
        Ok(env) => env,
        Err(_) => return -1,
    };
    let class = match env.find_class(FACADE_CLASS) {
        Ok(class) => class,
        Err(_) => return -1,
    };

    let methods = [
        NativeMethod {
            name: "nativeEngineName".into(),
            sig: "()Ljava/lang/String;".into(),
            fn_ptr: native_engine_name as *mut c_void,
        },
        NativeMethod {
            name: "nativeInit".into(),
            sig: "(Ljava/lang/String;)V".into(),
            fn_ptr: native_init as *mut c_void,
        },
        NativeMethod {
            name: "nativeList".into(),
            sig: "(Ljava/lang/String;Ljava/lang/String;)[B".into(),
            fn_ptr: native_list as *mut c_void,
        },
        NativeMethod {
            name: "nativeExtractStream".into(),
            sig: "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/io/OutputStream;)V"
                .into(),
            fn_ptr: native_extract_stream as *mut c_void,
        },
    ];

    match env.register_native_methods(&class, &methods) {
        Ok(()) => JNI_VERSION_1_6,
        Err(_) => -1,
    }
}

extern "system" fn native_engine_name<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    match env.new_string(sevenzip_src::engine_name()) {
        Ok(string) => string.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// 引擎日志目录。必须在第一次 list / extract 之前调用。
extern "system" fn native_init<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    work_dir: JString<'local>,
) {
    let Some(dir) = java_string(&mut env, &work_dir) else {
        return;
    };
    let path = Path::new(&dir);
    if let Err(error) = std::fs::create_dir_all(path) {
        throw(
            &mut env,
            IO,
            "cannot create the engine work directory",
            &format!("{}: {error}", path.display()),
        );
        return;
    }
    sevenzip_src::set_log_dir(path.to_path_buf());
}

/// `7zz l -slt` → Java 侧的记录格式。
extern "system" fn native_list<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive: JString<'local>,
    password: JString<'local>,
) -> jbyteArray {
    let Some(archive) = java_string(&mut env, &archive) else {
        return std::ptr::null_mut();
    };
    let password = java_string(&mut env, &password).filter(|value| !value.is_empty());

    match sevenzip_src::list(Path::new(&archive), password.as_deref()) {
        Ok(entries) => to_byte_array(&mut env, &encode_entries(&entries)),
        Err(error) => {
            let code = classify(&error.0);
            throw(&mut env, code, describe(code), &error.0);
            std::ptr::null_mut()
        }
    }
}

/// 按**原始名字节**把条目内容推给 Java 的 `OutputStream`。
///
/// POSIX 上引擎内部保存的是归档里的字节，所以用解码后的字符串只对 UTF-8 名字
/// 有效；GBK/Big5/Shift-JIS 归档必须走这条。
extern "system" fn native_extract_stream<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive: JString<'local>,
    password: JString<'local>,
    raw_hex: JString<'local>,
    sink: JObject<'local>,
) {
    let Some(archive) = java_string(&mut env, &archive) else {
        return;
    };
    let Some(raw_hex) = java_string(&mut env, &raw_hex) else {
        return;
    };
    let Some(entry) = from_hex(&raw_hex) else {
        throw(&mut env, DATA_ERROR, "entry name key is not valid hex", "");
        return;
    };
    let password = java_string(&mut env, &password).filter(|value| !value.is_empty());

    let Ok(sink) = env.new_global_ref(&sink) else {
        return;
    };
    // sink 的回调**不在调用线程上**执行：`stream_entry_raw` 内部起了一个 reader
    // 线程从管道读数据再喂给 sink。所以不能复用调用线程的 JNIEnv（那会触发
    // CheckAttachedThread 直接 abort），必须在那条线程上 attach。
    let vm = match env.get_java_vm() {
        Ok(vm) => vm,
        Err(_) => return,
    };

    let outcome = sevenzip_src::stream_entry_raw(
        Path::new(&archive),
        password.as_deref(),
        &entry,
        None,
        |chunk| {
            // attach_current_thread 在线程已 attach 时是快路径；这里每块 64 KB
            // 才走一次，开销远小于解压本身。
            let Ok(mut attached) = vm.attach_current_thread() else {
                return false;
            };
            let env = &mut *attached;
            let Ok(array) = env.byte_array_from_slice(chunk) else {
                return false;
            };
            let wrote = env
                .call_method(sink.as_obj(), "write", "([B)V", &[JValue::Object(&array)])
                .is_ok();
            // Java 侧抛异常（读端提前关闭）时不再继续喂数据。
            wrote && !env.exception_check().unwrap_or(true)
        },
    );

    if let Err(error) = outcome {
        // Java 侧已经有一个挂起的异常（通常是读端关闭），不要用新的覆盖它。
        if env.exception_check().unwrap_or(false) {
            return;
        }
        let code = classify(&error.0);
        throw(&mut env, code, describe(code), &error.0);
    }
}

// ---- 记录编码 --------------------------------------------------------------

/// 与 `Lambda7z.decodeEntries` 一一对应，字段间 `\0`、条目间 `\n`：
/// `index \0 path \0 size \0 folder(0/1) \0 encrypted(0/1) \0 modified 原文 \0 rawNameHex`。
///
/// `modified` 是 `Modified` 的原文（可能为空），时区换算交给 Java：Rust 侧没有
/// tz 数据库，把本地墙钟当成 UTC 会算错小时数。
///
/// `rawNameHex` 是解码**之前**的原始字节，用于跨编码检测版本稳定匹配条目。
fn encode_entries(entries: &[sevenzip_src::Entry]) -> Vec<u8> {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = Vec::with_capacity(entries.len() * 96);
    for (index, entry) in entries.iter().enumerate() {
        out.extend_from_slice(index.to_string().as_bytes());
        out.push(0);
        // 行/字段分隔符不能出现在路径里，否则 Java 侧解码会错位。
        for byte in entry.path.bytes() {
            out.push(if byte == b'\n' || byte == 0 { b'_' } else { byte });
        }
        out.push(0);
        out.extend_from_slice(entry.size.to_string().as_bytes());
        out.push(0);
        out.push(if entry.folder { b'1' } else { b'0' });
        out.push(0);
        out.push(if entry.encrypted { b'1' } else { b'0' });
        out.push(0);
        // `Modified` 原文（本地墙钟时间，无时区），由 Java 侧按设备时区换算。
        if let Some(modified) = entry.modified.as_deref() {
            for byte in modified.bytes() {
                out.push(if byte == b'\n' || byte == 0 { b'_' } else { byte });
            }
        }
        out.push(0);
        // hex 一定不含控制字符，不需要转义。
        for byte in &entry.raw_name {
            out.push(HEX[(byte >> 4) as usize]);
            out.push(HEX[(byte & 0x0F) as usize]);
        }
        out.push(b'\n');
    }
    out
}

// ---- 小工具 ----------------------------------------------------------------

fn from_hex(hex: &str) -> Option<Vec<u8>> {
    let bytes = hex.as_bytes();
    if bytes.is_empty() || bytes.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    let mut index = 0;
    while index < bytes.len() {
        let high = (bytes[index] as char).to_digit(16)?;
        let low = (bytes[index + 1] as char).to_digit(16)?;
        out.push((high * 16 + low) as u8);
        index += 2;
    }
    Some(out)
}

fn java_string(env: &mut JNIEnv, value: &JString) -> Option<String> {
    env.get_string(value)
        .ok()
        .map(|text| text.to_string_lossy().into_owned())
}

fn to_byte_array(env: &mut JNIEnv, data: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(data) {
        Ok(array) => array.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// 从引擎的中文文案反推错误码。**过渡方案**：`sevenzip-src` 的 `Error` 是一个
/// String，没有类别；等它结构化（ErrorKind）之后这里直接映射即可。
fn classify(message: &str) -> i32 {
    if message.contains("需要密码") || message.contains("Enter password") {
        NEED_PASSWORD
    } else if message.contains("Wrong password") || message.contains("密码") {
        WRONG_PASSWORD
    } else if message.contains("Unsupported method") || message.contains("不支持的方法") {
        UNSUPPORTED_METHOD
    } else if message.contains("找不到") || message.contains("No files to process") {
        NOT_FOUND
    } else if message.contains("不存在") || message.contains("无法") || message.contains("权限") {
        IO
    } else {
        DATA_ERROR
    }
}

/// 给 `getMessage()` 用的英文摘要。
///
/// 引擎原文（中文）走 `getEngineMessage()`：国际用户看这一条，开发者要细节时看
/// 那一条。不在 native 侧翻译整句，是因为措辞会随引擎版本变。
fn describe(code: i32) -> &'static str {
    match code {
        WRONG_PASSWORD => "wrong password",
        NEED_PASSWORD => "password required",
        UNSUPPORTED_METHOD => "unsupported compression method",
        NOT_FOUND => "entry not found",
        IO => "cannot read archive file",
        _ => "archive data error",
    }
}

fn throw(env: &mut JNIEnv, code: i32, message: &str, engine_message: &str) {
    let Ok(text) = env.new_string(message) else {
        return;
    };
    let Ok(detail) = env.new_string(engine_message) else {
        return;
    };
    let Ok(class) = env.find_class(EXCEPTION_CLASS) else {
        return;
    };
    let Ok(exception) = env.new_object(
        class,
        "(ILjava/lang/String;Ljava/lang/String;)V",
        &[
            JValue::Int(code),
            JValue::Object(&text),
            JValue::Object(&detail),
        ],
    ) else {
        return;
    };
    let _ = env.throw(JThrowable::from(exception));
}
