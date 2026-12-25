use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::path::Path;

fn get_str(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s)
        .map(|js| js.into())
        .map_err(|e| e.to_string())
}

fn new_jstring(env: &JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

/// JNI: com.app.terminal.runtime.PackManagerBridge.nativeVerifyAndExtractPack(
///     archivePath, sigPath, pubKeyHex, targetDir, require16Kb
/// ): String (JSON result or error)
#[no_mangle]
pub extern "system" fn Java_io_yonuxos_runtime_PackManagerBridge_nativeVerifyAndExtractPack(
    mut env: JNIEnv,
    _class: JClass,
    archive_path: JString,
    sig_path: JString,
    pubkey_hex: JString,
    target_dir: JString,
    require_16kb: jboolean,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let archive = get_str(&mut env, &archive_path)?;
        let sig = get_str(&mut env, &sig_path)?;
        let pubkey = get_str(&mut env, &pubkey_hex)?;
        let target = get_str(&mut env, &target_dir)?;
        let report = packmgr::extract_verified_pack(
            Path::new(&archive),
            Path::new(&sig),
            &pubkey,
            Path::new(&target),
            require_16kb == JNI_TRUE,
        )
        .map_err(|e| e.to_string())?;
        Ok(serde_json::json!({
            "ok": true,
            "report": report,
        })
        .to_string())
    })();

    let json = match result {
        Ok(ok) => ok,
        Err(err) => serde_json::json!({ "ok": false, "error": err }).to_string(),
    };
    new_jstring(&env, &json)
}

/// JNI: com.app.terminal.runtime.PackManagerBridge.nativeInspectElf(path): String (JSON)
#[no_mangle]
pub extern "system" fn Java_io_yonuxos_runtime_PackManagerBridge_nativeInspectElf(
    mut env: JNIEnv,
    _class: JClass,
    elf_path: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let path = get_str(&mut env, &elf_path)?;
        let report = packmgr::inspect_elf_file(Path::new(&path)).map_err(|e| e.to_string())?;
        Ok(serde_json::json!({
            "ok": true,
            "report": report,
        })
        .to_string())
    })();
    let json = match result {
        Ok(ok) => ok,
        Err(err) => serde_json::json!({ "ok": false, "error": err }).to_string(),
    };
    new_jstring(&env, &json)
}

/// JNI: com.app.terminal.runtime.PackManagerBridge.nativeIsElf16KbAligned(path): Boolean
#[no_mangle]
pub extern "system" fn Java_io_yonuxos_runtime_PackManagerBridge_nativeIsElf16KbAligned(
    mut env: JNIEnv,
    _class: JClass,
    elf_path: JString,
) -> jboolean {
    let Ok(path) = get_str(&mut env, &elf_path) else {
        return JNI_FALSE;
    };
    match packmgr::inspect_elf_file(Path::new(&path)) {
        Ok(r) if r.is_16kb_aligned => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

/// JNI: com.app.terminal.shell2000.AdbTlsBridge.nativeCreateAdbOpenShellPacket(localId, cmd): ByteArray
#[no_mangle]
pub extern "system" fn Java_io_yonuxos_shell2000_AdbTlsBridge_nativeCreateAdbOpenShellPacket(
    mut env: JNIEnv,
    _class: JClass,
    local_id: jint,
    cmd: JString,
) -> jbyteArray {
    let Ok(cmd_str) = get_str(&mut env, &cmd) else {
        return std::ptr::null_mut();
    };
    let pkt = adb_tls::AdbPacket::open_shell(local_id as u32, &cmd_str);
    let Ok(encoded) = pkt.encode() else {
        return std::ptr::null_mut();
    };
    env.byte_array_from_slice(&encoded)
        .map(JByteArray::into_raw)
        .unwrap_or(std::ptr::null_mut())
}

/// JNI: com.app.terminal.shell2000.AdbTlsBridge.nativeSpake2Init(pairingCode): String (hex msg)
#[no_mangle]
pub extern "system" fn Java_io_yonuxos_shell2000_AdbTlsBridge_nativeSpake2Init(
    mut env: JNIEnv,
    _class: JClass,
    pairing_code: JString,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let code = get_str(&mut env, &pairing_code)?;
        let session = adb_tls::Spake2Session::start_client(&code).map_err(|e| e.to_string())?;
        Ok(serde_json::json!({
            "ok": true,
            "outbound_msg_hex": hex::encode(session.outbound_msg),
        })
        .to_string())
    })();
    let json = match result {
        Ok(ok) => ok,
        Err(err) => serde_json::json!({ "ok": false, "error": err }).to_string(),
    };
    new_jstring(&env, &json)
}
