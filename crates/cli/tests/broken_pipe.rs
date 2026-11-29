//! `rmng` writing into a pipe or a socket whose other end has left.

/// A print into a pipe whose reader has left, as `rmng session tail -f | head -2` does, ends
/// rmng quietly with exit 141, the code a shell reports for a tool that SIGPIPE ended, rather
/// than by a panic and exit 101.
#[cfg(unix)]
#[test]
fn a_closed_pipe_ends_rmng_quietly() {
    use std::os::fd::{FromRawFd, OwnedFd};
    let mut fds = [0; 2];
    // SAFETY: `fds` has room for the two descriptors pipe(2) writes.
    assert_eq!(unsafe { libc::pipe(fds.as_mut_ptr()) }, 0);
    // SAFETY: both descriptors were just opened and nothing else holds them.
    let writer = unsafe {
        libc::close(fds[0]);
        OwnedFd::from_raw_fd(fds[1])
    };
    let out = std::process::Command::new(env!("CARGO_BIN_EXE_rmng"))
        .arg("guide")
        .stdout(writer)
        .stderr(std::process::Stdio::piped())
        .output()
        .unwrap();
    let stderr = String::from_utf8_lossy(&out.stderr);
    assert!(!stderr.contains("panicked"), "{stderr}");
    assert_eq!(out.status.code(), Some(141), "{:?} {stderr}", out.status);
}

/// A server that answers before it has read the request body and closes the connection, as
/// the control server does past its body limit (413), leaves rmng writing into a reset socket.
/// rmng reports the failure on stderr and exits 1, and is not killed by SIGPIPE.
#[cfg(unix)]
#[test]
fn a_server_that_resets_mid_upload_gives_an_error() {
    use std::io::{Read, Write};
    let dir = std::env::temp_dir().join(format!("rmng-reset-test-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let input = dir.join("stdin");
    // Large enough that rmng is still writing when the reset arrives. With SIGPIPE at its
    // default action, 60 MB ended rmng by the signal where 24 MB did not.
    std::fs::write(&input, vec![b'x'; 60 * 1024 * 1024]).unwrap();
    for _ in 0..2 {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let mut head = Vec::new();
            let mut buf = vec![0u8; 64 * 1024];
            while !head.windows(4).any(|w| w == b"\r\n\r\n") {
                match s.read(&mut buf) {
                    Ok(0) | Err(_) => break,
                    Ok(n) => head.extend_from_slice(&buf[..n]),
                }
            }
            let body = "Failed to buffer the request body: length limit exceeded";
            let _ = write!(
                s,
                "HTTP/1.1 413 Payload Too Large\r\ncontent-type: text/plain\r\ncontent-length: {}\r\nconnection: close\r\n\r\n{body}",
                body.len()
            );
            // Closing with the body unread resets the connection.
        });
        let out = std::process::Command::new(env!("CARGO_BIN_EXE_rmng"))
            .args(["--server", &format!("http://127.0.0.1:{port}")])
            .args(["clone", "exec", "c1", "--", "cat"])
            .stdin(std::fs::File::open(&input).unwrap())
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::piped())
            .output()
            .unwrap();
        server.join().unwrap();
        let stderr = String::from_utf8_lossy(&out.stderr);
        assert_eq!(out.status.code(), Some(1), "{:?} {stderr}", out.status);
        assert!(stderr.contains("error"), "{stderr}");
    }
    std::fs::remove_dir_all(&dir).ok();
}
