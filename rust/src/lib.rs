//! Ядро phone-mirror-tv.
//!
//! Задачи: подключиться к локальному adb-серверу (тот, что поднят от root на
//! этой же приставке), найти телефон, залить туда scrcpy-server, пробросить
//! порт, запустить сервер и вернуть в Kotlin два файловых дескриптора:
//! сокет видео и сокет управления.

use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::os::unix::io::IntoRawFd;
use std::sync::Mutex;
use std::thread;
use std::time::{Duration, Instant};

use jni::objects::{JByteArray, JClass};
use jni::sys::{jint, jintArray};
use jni::JNIEnv;

const ADB_HOST: &str = "127.0.0.1:5037";
const SERVER_VERSION: &str = "5.1";
const SERVER_PATH: &str = "/data/local/tmp/scrcpy-server.jar";

static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

fn fail<S: Into<String>>(msg: S) -> std::io::Error {
    let text: String = msg.into();
    if let Ok(mut g) = LAST_ERROR.lock() {
        *g = text.clone();
    }
    std::io::Error::new(std::io::ErrorKind::Other, text)
}

fn adb_addr() -> std::io::Result<SocketAddr> {
    ADB_HOST
        .to_socket_addrs()?
        .next()
        .ok_or_else(|| fail("cannot resolve adb host"))
}

fn connect() -> std::io::Result<TcpStream> {
    let s = TcpStream::connect_timeout(&adb_addr()?, Duration::from_secs(5)).map_err(|e| {
        fail(format!(
            "adb-сервер на 127.0.0.1:5037 недоступен ({e}). Он должен быть запущен от root."
        ))
    })?;
    s.set_nodelay(true)?;
    Ok(s)
}

fn request(s: &mut TcpStream, body: &str) -> std::io::Result<()> {
    if body.len() > 0xffff {
        return Err(fail("adb request too long"));
    }
    let mut buf = format!("{:04x}", body.len()).into_bytes();
    buf.extend_from_slice(body.as_bytes());
    s.write_all(&buf)?;
    s.flush()
}

fn read_status(s: &mut TcpStream) -> std::io::Result<()> {
    let mut status = [0u8; 4];
    s.read_exact(&mut status)?;
    if &status == b"OKAY" {
        return Ok(());
    }
    if &status == b"FAIL" {
        let mut len = [0u8; 4];
        let _ = s.read_exact(&mut len);
        let n = usize::from_str_radix(&String::from_utf8_lossy(&len), 16).unwrap_or(0);
        let mut msg = vec![0u8; n];
        let _ = s.read_exact(&mut msg);
        return Err(fail(format!(
            "adb FAIL: {}",
            String::from_utf8_lossy(&msg)
        )));
    }
    Err(fail(format!(
        "adb: unexpected status {:?}",
        String::from_utf8_lossy(&status)
    )))
}

fn transport(serial: &str) -> std::io::Result<TcpStream> {
    let mut s = connect()?;
    request(&mut s, &format!("host:transport:{serial}"))?;
    read_status(&mut s)?;
    Ok(s)
}

fn host_request(serial: &str, body: &str) -> std::io::Result<TcpStream> {
    let mut s = connect()?;
    request(&mut s, &format!("host-serial:{serial}:{body}"))?;
    read_status(&mut s)?;
    Ok(s)
}

/// Список серийников устройств в состоянии `device`.
fn list_devices() -> std::io::Result<Vec<String>> {
    let mut s = connect()?;
    request(&mut s, "host:devices")?;
    read_status(&mut s)?;
    let mut len = [0u8; 4];
    s.read_exact(&mut len)?;
    let n = usize::from_str_radix(&String::from_utf8_lossy(&len), 16).unwrap_or(0);
    let mut buf = vec![0u8; n];
    s.read_exact(&mut buf)?;
    let text = String::from_utf8_lossy(&buf).to_string();
    let mut out = Vec::new();
    for line in text.lines() {
        let mut parts = line.split_whitespace();
        if let Some(serial) = parts.next() {
            if let Some(state) = parts.next() {
                if state == "device" {
                    out.push(serial.to_string());
                }
            }
        }
    }
    if out.is_empty() {
        return Err(fail(
            "adb не видит устройств. Проверь кабель и «Отладка по USB»; при необходимости подтверди ключ на экране телефона.",
        ));
    }
    Ok(out)
}

/// sync-протокол adb: push файла на устройство.
fn push(serial: &str, data: &[u8], dest: &str) -> std::io::Result<()> {
    let mut s = transport(serial)?;
    request(&mut s, "sync:")?;
    read_status(&mut s)?;

    let mut head = Vec::with_capacity(8 + dest.len());
    head.extend_from_slice(b"SEND");
    head.extend_from_slice(&(dest.len() as u32).to_le_bytes());
    head.extend_from_slice(dest.as_bytes());
    s.write_all(&head)?;

    for chunk in data.chunks(64 * 1024) {
        let mut hdr = Vec::with_capacity(8);
        hdr.extend_from_slice(b"DATA");
        hdr.extend_from_slice(&(chunk.len() as u32).to_le_bytes());
        s.write_all(&hdr)?;
        s.write_all(chunk)?;
    }

    let mut done = Vec::with_capacity(8);
    done.extend_from_slice(b"DONE");
    done.extend_from_slice(&0u32.to_le_bytes());
    s.write_all(&done)?;
    s.flush()?;

    let mut status = [0u8; 4];
    s.read_exact(&mut status)?;
    if &status != b"OKAY" {
        let mut len = [0u8; 4];
        let _ = s.read_exact(&mut len);
        let n = usize::from_str_radix(&String::from_utf8_lossy(&len), 16).unwrap_or(0);
        let mut msg = vec![0u8; n];
        let _ = s.read_exact(&mut msg);
        return Err(fail(format!(
            "push не удался: {} {}",
            String::from_utf8_lossy(&status),
            String::from_utf8_lossy(&msg)
        )));
    }
    Ok(())
}

fn forward(serial: &str, port: u16, remote: &str) -> std::io::Result<()> {
    let spec = format!("forward:tcp:{port};{remote}");
    let mut s = host_request(serial, &spec)?;
    let mut buf = [0u8; 16];
    let _ = s.read(&mut buf);
    Ok(())
}

fn forward_remove(serial: &str, port: u16) {
    if let Ok(mut s) = host_request(serial, &format!("killforward:tcp:{port}")) {
        let mut buf = [0u8; 16];
        let _ = s.read(&mut buf);
    }
}

fn shell(serial: &str, cmd: &str) -> std::io::Result<TcpStream> {
    let mut s = transport(serial)?;
    request(&mut s, &format!("shell:{cmd}"))?;
    read_status(&mut s)?;
    Ok(s)
}

fn connect_port(port: u16, timeout: Duration) -> std::io::Result<TcpStream> {
    let start = Instant::now();
    loop {
        match TcpStream::connect(("127.0.0.1", port)) {
            Ok(s) => {
                s.set_nodelay(true)?;
                return Ok(s);
            }
            Err(e) => {
                if start.elapsed() > timeout {
                    return Err(fail(format!("adb forward не поднялся: {e}")));
                }
                thread::sleep(Duration::from_millis(100));
            }
        }
    }
}

/// Открывает видео-сокет: в режиме forward сервер сначала шлёт один пустой байт,
/// затем имя устройства (64 байта).
fn open_video(port: u16, timeout: Duration) -> std::io::Result<TcpStream> {
    let start = Instant::now();
    loop {
        if let Ok(mut s) = TcpStream::connect(("127.0.0.1", port)) {
            s.set_nodelay(true)?;
            s.set_read_timeout(Some(Duration::from_secs(3)))?;
            let mut dummy = [0u8; 1];
            if s.read_exact(&mut dummy).is_ok() {
                let mut name = [0u8; 64];
                if s.read_exact(&mut name).is_ok() {
                    s.set_read_timeout(None)?;
                    return Ok(s);
                }
            }
        }
        if start.elapsed() > timeout {
            return Err(fail(
                "scrcpy-server не отдал видеопоток за 15 с (смотри лог сервера в logcat)",
            ));
        }
        thread::sleep(Duration::from_millis(150));
    }
}

fn start_impl(jar: &[u8], port: u16, scid: i32) -> std::io::Result<(i32, i32)> {
    if jar.len() < 100_000 {
        return Err(fail("scrcpy-server.jar не загружен в assets (сборка без него)"));
    }
    let serial = list_devices()?
        .into_iter()
        .next()
        .ok_or_else(|| fail("нет устройства"))?;

    push(&serial, jar, SERVER_PATH)?;

    let remote = format!("localabstract:scrcpy_{scid:08x}");
    forward_remove(&serial, port);
    forward(&serial, port, &remote)?;

    let cmd = format!(
        "CLASSPATH={SERVER_PATH} app_process / com.genymobile.scrcpy.Server {SERVER_VERSION} \
         scid={scid:08x} log_level=info audio=false control=true tunnel_forward=true \
         max_size=1600 max_fps=60 video_bit_rate=24000000 video_codec=h264 stay_awake=true"
    );
    let mut shell_sock = shell(&serial, &cmd)?;
    thread::spawn(move || {
        let mut buf = [0u8; 4096];
        while let Ok(n) = shell_sock.read(&mut buf) {
            if n == 0 {
                break;
            }
        }
    });

    let video = open_video(port, Duration::from_secs(15))?;
    let control = connect_port(port, Duration::from_secs(5))?;
    Ok((video.into_raw_fd(), control.into_raw_fd()))
}

#[no_mangle]
pub extern "system" fn Java_dev_pmirror_Core_startNative<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    jar: JByteArray<'local>,
    port: jint,
    scid: jint,
) -> jintArray {
    let bytes = match env.convert_byte_array(&jar) {
        Ok(b) => b,
        Err(e) => {
            let _ = env.throw_new("java/io/IOException", format!("jar: {e}"));
            return std::ptr::null_mut();
        }
    };
    match start_impl(&bytes, port as u16, scid) {
        Ok((video_fd, control_fd)) => match env.new_int_array(2) {
            Ok(arr) => {
                if env.set_int_array_region(&arr, 0, &[video_fd, control_fd]).is_err() {
                    return std::ptr::null_mut();
                }
                arr.into_raw()
            }
            Err(_) => std::ptr::null_mut(),
        },
        Err(e) => {
            let _ = env.throw_new("java/io/IOException", e.to_string());
            std::ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_dev_pmirror_Core_lastErrorNative<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let text = LAST_ERROR
        .lock()
        .map(|g| g.clone())
        .unwrap_or_else(|_| String::new());
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
