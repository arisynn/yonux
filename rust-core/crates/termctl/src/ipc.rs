use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Write};
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::time::Duration;

#[derive(Debug, Serialize)]
pub struct ControlRequest {
    pub action: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cmd: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub gpu: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub dpi: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub extra: Option<String>,
}

#[derive(Debug, Deserialize)]
pub struct ControlResponse {
    pub ok: bool,
    pub message: String,
    #[serde(default)]
    pub exit_code: i32,
}

pub fn default_prefix() -> PathBuf {
    std::env::var_os("PREFIX")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/data/data/io.yonuxos/files/usr"))
}

pub fn control_socket_path(prefix: &Path) -> PathBuf {
    std::env::var_os("TMPDIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| prefix.join("tmp"))
        .join("control.sock")
}

fn candidate_socket_paths(prefix: &Path) -> Vec<PathBuf> {
    let mut out = Vec::new();
    let primary = control_socket_path(prefix);
    out.push(primary.clone());

    let prefix_sock = prefix.join("tmp").join("control.sock");
    if prefix_sock != primary {
        out.push(prefix_sock);
    }

    let canonical = PathBuf::from("/data/data/io.yonuxos/files/usr/tmp/control.sock");
    if !out.contains(&canonical) {
        out.push(canonical);
    }
    out
}

pub fn send_control_command_to(sock_path: &Path, req: &ControlRequest) -> Result<ControlResponse, String> {
    let mut stream = UnixStream::connect(sock_path)
        .map_err(|e| format!("failed to connect to {}: {e}", sock_path.display()))?;
    let _ = stream.set_read_timeout(Some(Duration::from_secs(30)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));

    let payload = serde_json::to_string(req).map_err(|e| e.to_string())?;
    stream
        .write_all(payload.as_bytes())
        .and_then(|_| stream.write_all(b"\n"))
        .and_then(|_| stream.flush())
        .map_err(|e| format!("socket write error: {e}"))?;

    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    reader
        .read_line(&mut line)
        .map_err(|e| format!("socket read error: {e}"))?;
    if line.trim().is_empty() {
        return Err("empty response from control.sock".to_string());
    }
    serde_json::from_str::<ControlResponse>(&line)
        .map_err(|e| format!("invalid JSON response ({line}): {e}"))
}

pub fn send_control_command(req: &ControlRequest) -> Result<ControlResponse, String> {
    let prefix = default_prefix();
    let candidates = candidate_socket_paths(&prefix);
    let mut last_err = String::new();
    for path in &candidates {
        match send_control_command_to(path, req) {
            Ok(resp) => return Ok(resp),
            Err(err) => {
                // Only fall back to alternate paths if the primary path did not exist.
                if path.exists() {
                    return Err(err);
                }
                last_err = err;
            }
        }
    }
    Err(last_err)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::os::unix::net::UnixListener;

    #[test]
    fn control_socket_roundtrip_over_listening_unix_socket() {
        let dir = std::env::temp_dir().join(format!("yonux_ipc_test_{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let sock_path = dir.join("control.sock");
        let _ = std::fs::remove_file(&sock_path);

        let listener = UnixListener::bind(&sock_path).expect("bind listening AF_UNIX socket");
        let handle = std::thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("accept client");
            let mut reader = BufReader::new(stream.try_clone().unwrap());
            let mut line = String::new();
            reader.read_line(&mut line).unwrap();
            assert!(line.contains("\"START_X11\""));
            stream
                .write_all(b"{\"ok\":true,\"message\":\"Yonux X11 :0 active\",\"exit_code\":0}\n")
                .unwrap();
        });

        let req = ControlRequest {
            action: "START_X11".to_string(),
            cmd: Some("openbox".to_string()),
            gpu: Some("turnip".to_string()),
            dpi: Some(240),
            extra: None,
        };
        let resp = send_control_command_to(&sock_path, &req).expect("roundtrip ok");
        assert!(resp.ok);
        assert_eq!(resp.exit_code, 0);
        assert!(resp.message.contains("X11 :0"));

        handle.join().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
