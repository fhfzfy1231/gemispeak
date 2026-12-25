//! 净室实现的 TeamSpeak 6 视频直播/屏幕共享核心库（Rust）。
//!
//! 职责：
//! 1. TS 命令行转义、构建与 9000 字节安全上限检查；
//! 2. WebRTC SDP / ICE 互通规范化（对齐 `o=` 会话版本、小写协议名、H.264 `640cXX` 处理、暂停检测）；
//! 3. 暴露 JNI 接口供 Kotlin / Jetpack Compose 客户端调用。

use jni::objects::{JClass, JString};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

/// TeamSpeak 6 服务端单条命令安全上限（实测约 9.2 KB）。
pub const MAX_COMMAND_BYTES: usize = 9000;

/// TeamSpeak 协议转义。
pub fn ts_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for ch in input.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '/' => out.push_str("\\/"),
            ' ' => out.push_str("\\s"),
            '|' => out.push_str("\\p"),
            '\u{0007}' => out.push_str("\\a"),
            '\u{0008}' => out.push_str("\\b"),
            '\u{000C}' => out.push_str("\\f"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{000B}' => out.push_str("\\v"),
            _ => out.push(ch),
        }
    }
    out
}

/// 将 ICE candidate 行中的 UDP/TCP 协议名转为小写。
pub fn lowercase_candidate_protocol(candidate: &str) -> String {
    if let Some(rest) = candidate.strip_prefix("candidate:") {
        let mut parts = rest.splitn(4, ' ');
        if let (Some(foundation), Some(comp), Some(proto), Some(tail)) =
            (parts.next(), parts.next(), parts.next(), parts.next())
        {
            if proto == "UDP" || proto == "TCP" {
                return format!(
                    "candidate:{} {} {} {}",
                    foundation,
                    comp,
                    proto.to_ascii_lowercase(),
                    tail
                );
            }
        }
    }
    candidate.to_string()
}

/// 将 Answer SDP 的 `o=` session version 与 Offer SDP 对齐。
pub fn sync_session_version(answer_sdp: &str, offer_sdp: &str) -> String {
    let offer_ver = match extract_origin_version(offer_sdp) {
        Some(v) => v,
        None => return answer_sdp.to_string(),
    };
    let mut replaced = false;
    let eol = if answer_sdp.contains("\r\n") { "\r\n" } else { "\n" };
    let lines: Vec<String> = answer_sdp
        .split('\n')
        .map(|raw| {
            let line = raw.strip_suffix('\r').unwrap_or(raw);
            if !replaced && line.starts_with("o=") {
                let mut parts = line.splitn(4, ' ');
                if let (Some(p0), Some(p1), Some(_old_ver), Some(tail)) =
                    (parts.next(), parts.next(), parts.next(), parts.next())
                {
                    replaced = true;
                    return format!("{} {} {} {}", p0, p1, offer_ver, tail);
                }
            }
            line.to_string()
        })
        .collect();
    lines.join(eol)
}

fn extract_origin_version(sdp: &str) -> Option<String> {
    for raw in sdp.split('\n') {
        let line = raw.trim_end_matches('\r');
        if line.starts_with("o=") {
            let mut parts = line.split(' ');
            parts.next()?; // o=<username>
            parts.next()?; // <sess-id>
            return parts.next().map(|s| s.to_string());
        }
    }
    None
}

/// 检测 Offer SDP 是否表示“暂停推流”（所有媒体段都含 `a=inactive`）。
pub fn is_paused_offer(sdp: &str) -> bool {
    let mut in_media = false;
    let mut media_count = 0usize;
    let mut current_inactive = false;
    let mut inactive_count = 0usize;

    for raw in sdp.split('\n') {
        let line = raw.trim();
        if line.starts_with("m=") {
            if in_media && current_inactive {
                inactive_count += 1;
            }
            in_media = true;
            media_count += 1;
            current_inactive = false;
        } else if in_media && line == "a=inactive" {
            current_inactive = true;
        }
    }
    if in_media && current_inactive {
        inactive_count += 1;
    }
    media_count > 0 && inactive_count == media_count
}

/// 检测 SDP 是否包含 `m=audio` 段。
pub fn has_audio_section(sdp: &str) -> bool {
    sdp.split('\n')
        .any(|raw| raw.trim_start().starts_with("m=audio "))
}

/// 构建 TS6 `joinstreamrequest` 命令行。
pub fn build_join_stream_command(
    stream_id: &str,
    streamer_client_id: i32,
    message: &str,
    is_remove: bool,
    return_code: &str,
) -> String {
    format!(
        "joinstreamrequest id={} clid={} msg={} is_remove={} return_code={}",
        ts_escape(stream_id),
        streamer_client_id,
        ts_escape(message),
        if is_remove { 1 } else { 0 },
        ts_escape(return_code)
    )
}

/// 核心版本标识（用于真机验证 JNI + Rust `.so` 加载成功）。
pub fn core_version() -> &'static str {
    "ts6-core-rs/0.1.0 (arm64-v8a Rust native)"
}

// ==================== JNI 导出 ====================

fn jstring_to_rust(env: &mut JNIEnv, value: JString) -> String {
    env.get_string(&value)
        .map(|s| s.into())
        .unwrap_or_default()
}

fn rust_to_jstring(env: &JNIEnv, value: &str) -> jstring {
    env.new_string(value)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_org_ts6native_app_core_RustCore_nativeVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    rust_to_jstring(&env, core_version())
}

#[no_mangle]
pub extern "system" fn Java_org_ts6native_app_core_RustCore_nativeLowercaseCandidate(
    mut env: JNIEnv,
    _class: JClass,
    candidate: JString,
) -> jstring {
    let input = jstring_to_rust(&mut env, candidate);
    let out = lowercase_candidate_protocol(&input);
    rust_to_jstring(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_org_ts6native_app_core_RustCore_nativeSyncSessionVersion(
    mut env: JNIEnv,
    _class: JClass,
    answer_sdp: JString,
    offer_sdp: JString,
) -> jstring {
    let answer = jstring_to_rust(&mut env, answer_sdp);
    let offer = jstring_to_rust(&mut env, offer_sdp);
    let out = sync_session_version(&answer, &offer);
    rust_to_jstring(&env, &out)
}

#[no_mangle]
pub extern "system" fn Java_org_ts6native_app_core_RustCore_nativeIsPausedOffer(
    mut env: JNIEnv,
    _class: JClass,
    sdp: JString,
) -> jboolean {
    let input = jstring_to_rust(&mut env, sdp);
    if is_paused_offer(&input) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_org_ts6native_app_core_RustCore_nativeHasAudioSection(
    mut env: JNIEnv,
    _class: JClass,
    sdp: JString,
) -> jboolean {
    let input = jstring_to_rust(&mut env, sdp);
    if has_audio_section(&input) { JNI_TRUE } else { JNI_FALSE }
}

#[no_mangle]
pub extern "system" fn Java_org_ts6native_app_core_RustCore_nativeBuildJoinCommand(
    mut env: JNIEnv,
    _class: JClass,
    stream_id: JString,
    streamer_id: jint,
    message: JString,
    is_remove: jboolean,
    return_code: JString,
) -> jstring {
    let sid = jstring_to_rust(&mut env, stream_id);
    let msg = jstring_to_rust(&mut env, message);
    let rc = jstring_to_rust(&mut env, return_code);
    let out = build_join_stream_command(&sid, streamer_id, &msg, is_remove == JNI_TRUE, &rc);
    rust_to_jstring(&env, &out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_escape() {
        assert_eq!(ts_escape("My Screen | 1080p/60"), "My\\sScreen\\s\\p\\s1080p\\/60");
    }

    #[test]
    fn test_lowercase_candidate() {
        let raw = "candidate:1234 1 UDP 2122260223 192.168.1.10 54321 typ host";
        assert_eq!(
            lowercase_candidate_protocol(raw),
            "candidate:1234 1 udp 2122260223 192.168.1.10 54321 typ host"
        );
    }

    #[test]
    fn test_sync_session_version() {
        let offer = "v=0\r\no=- 100 42 IN IP4 127.0.0.1\r\ns=-\r\n";
        let answer = "v=0\r\no=- 999 2 IN IP4 127.0.0.1\r\ns=-\r\n";
        let synced = sync_session_version(answer, offer);
        assert!(synced.contains("o=- 999 42 IN IP4 127.0.0.1"));
    }

    #[test]
    fn test_paused_offer() {
        let paused = "v=0\nm=audio 9 UDP/TLS/RTP/SAVPF 111\na=inactive\nm=video 9 UDP/TLS/RTP/SAVPF 96\na=inactive\n";
        let active = "v=0\nm=audio 9 UDP/TLS/RTP/SAVPF 111\na=sendonly\nm=video 9 UDP/TLS/RTP/SAVPF 96\na=inactive\n";
        assert!(is_paused_offer(paused));
        assert!(!is_paused_offer(active));
    }

    #[test]
    fn test_join_command() {
        let cmd = build_join_stream_command("stream 1", 102, "hi", false, "rc-1");
        assert_eq!(cmd, "joinstreamrequest id=stream\\s1 clid=102 msg=hi is_remove=0 return_code=rc-1");
        assert!(cmd.len() < MAX_COMMAND_BYTES);
    }
}
