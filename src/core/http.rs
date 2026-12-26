//! Shared HTTP client: keep-alive `ureq::Agent`s over the system's TLS (native-tls: schannel on
//! Windows, Secure Transport on macOS; "schannel" below stands for either), one connection pool per
//! origin that is thrown away after [`IDLE_REUSE_MAX`] without traffic, a multipart builder, and
//! connection pre-warming.
//!
//! Non-2xx responses are returned as `Ok(HttpResponse)` with the status set — callers classify.
//! Only transport failures are `Err(HttpError)`.
use std::io::Read;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

#[cfg(not(target_os = "macos"))]
pub const USER_AGENT: &str = concat!("OpenTalk/", env!("CARGO_PKG_VERSION"), " (Windows)");
#[cfg(target_os = "macos")]
pub const USER_AGENT: &str = concat!("OpenTalk/", env!("CARGO_PKG_VERSION"), " (macOS)");

/// The system's TLS library, for messages.
#[cfg(not(target_os = "macos"))]
const TLS_BACKEND: &str = "schannel";
#[cfg(target_os = "macos")]
const TLS_BACKEND: &str = "Secure Transport";

/// The schannel-backed agent; set once, on the first successful TLS init. Failures are never
/// cached here (see [`TlsRetry`]).
static AGENT: OnceLock<ureq::Agent> = OnceLock::new();
static TLS_RETRY: Mutex<TlsRetry> = Mutex::new(TlsRetry { last_failure: None, logged: false });
/// Minimum gap between schannel init attempts after a failure.
const TLS_RETRY_INTERVAL: Duration = Duration::from_secs(30);
/// The schannel connector, shared by every per-origin agent.
static TLS: OnceLock<Arc<native_tls::TlsConnector>> = OnceLock::new();

/// A pooled keep-alive connection that has been idle longer than this is not reused. ureq only
/// notices a connection the server closed properly; one dropped silently on the way (a router's
/// NAT timeout, a Wi-Fi change, sleep and resume, a VPN reconnect) looks alive, so a POST written
/// to it goes nowhere and waits out its whole timeout, and a POST is never retried. That showed up
/// as AI rewrites that "timed out" without ever reaching the provider. A fresh connection costs one
/// TLS handshake (~100-300 ms); a dead one costs the full timeout.
pub const IDLE_REUSE_MAX: Duration = Duration::from_secs(30);

/// One agent (and so one connection pool) per origin, with when it last carried traffic.
static ORIGINS: Mutex<Option<HashMap<String, (ureq::Agent, Instant)>>> = Mutex::new(None);

/// Fallback used by [`agent`] when schannel is unavailable: plain HTTP works, HTTPS fails
/// with a transport error from ureq (no TLS backend configured) instead of panicking.
static PLAIN_AGENT: OnceLock<ureq::Agent> = OnceLock::new();

fn builder() -> ureq::AgentBuilder {
    ureq::AgentBuilder::new()
        .user_agent(USER_AGENT)
        .timeout_connect(Duration::from_secs(10))
        .max_idle_connections_per_host(4)
}

/// Failure bookkeeping for schannel init: when it last failed and whether that was logged.
struct TlsRetry {
    last_failure: Option<Instant>,
    logged: bool,
}

/// Shared keep-alive agent over schannel, or `HttpError::Network` if schannel TLS cannot be
/// created. Only success is cached: a failure (e.g. schannel not ready early after logon) is
/// retried on a later call, at most once per 30 s, and only the first failure is logged (the
/// message carries no values).
pub fn try_agent() -> Result<&'static ureq::Agent, HttpError> {
    try_agent_in(&AGENT, &TLS_RETRY, Instant::now(), &|| native_tls::TlsConnector::new().map_err(|e| e.to_string()), &|m| {
        crate::log_err!("{TLS_BACKEND} TLS unavailable: {m}")
    })
}

/// [`try_agent`] with the slot, retry state, clock, connector factory and logger injected.
fn try_agent_in<'a>(
    slot: &'a OnceLock<ureq::Agent>,
    state: &Mutex<TlsRetry>,
    now: Instant,
    factory: &dyn Fn() -> Result<native_tls::TlsConnector, String>,
    log: &dyn Fn(&str),
) -> Result<&'a ureq::Agent, HttpError> {
    if let Some(a) = slot.get() {
        return Ok(a);
    }
    let mut st = state.lock().unwrap_or_else(|p| p.into_inner());
    // Another thread may have initialised it while this one waited for the lock.
    if let Some(a) = slot.get() {
        return Ok(a);
    }
    if st.last_failure.is_some_and(|t| now.saturating_duration_since(t) < TLS_RETRY_INTERVAL) {
        return Err(tls_unavailable());
    }
    match factory() {
        Ok(tls) => {
            st.last_failure = None;
            let tls = TLS.get_or_init(|| Arc::new(tls)).clone();
            Ok(slot.get_or_init(|| builder().tls_connector(tls).build()))
        }
        Err(e) => {
            st.last_failure = Some(now);
            if !std::mem::replace(&mut st.logged, true) {
                log(&e);
            }
            Err(tls_unavailable())
        }
    }
}

fn tls_unavailable() -> HttpError { HttpError::Network(format!("TLS ({TLS_BACKEND}) unavailable")) }

/// Shared agent for callers that cannot handle a failure. If schannel is unavailable this
/// returns a TLS-less agent whose HTTPS requests fail with a transport error (never panics).
pub fn agent() -> &'static ureq::Agent {
    match try_agent() {
        Ok(a) => a,
        Err(_) => PLAIN_AGENT.get_or_init(|| builder().build()),
    }
}

/// `scheme://host[:port]` of `url` (lowercase), the key of its connection pool.
pub fn origin_of(url: &str) -> String {
    let o = match url.find("://") {
        Some(i) => match url[i + 3..].find(['/', '?', '#']) {
            Some(j) => &url[..i + 3 + j],
            None => url,
        },
        None => url,
    };
    o.to_ascii_lowercase()
}

/// Agent for one request: plain `http://` URLs (local/self-hosted endpoints) never need TLS,
/// so only `https://` requests fail when schannel is unavailable. Each origin has its own pool,
/// replaced when it sat idle longer than [`IDLE_REUSE_MAX`] (see there).
fn agent_for(url: &str) -> Result<ureq::Agent, HttpError> {
    let plain = url.get(..7).is_some_and(|p| p.eq_ignore_ascii_case("http://"));
    if plain {
        agent();
    } else {
        try_agent()?;
    }
    let origin = origin_of(url);
    let fresh = || match TLS.get() {
        Some(tls) => builder().tls_connector(tls.clone()).build(),
        None => builder().build(),
    };
    let now = Instant::now();
    let mut map = ORIGINS.lock().unwrap_or_else(|p| p.into_inner());
    let map = map.get_or_insert_with(HashMap::new);
    let entry = map.entry(origin).or_insert_with(|| (fresh(), now));
    if pool_is_stale(entry.1, now) {
        crate::log_debug!("http: connections idle {:.0} s, opening a fresh one", now.saturating_duration_since(entry.1).as_secs_f64());
        entry.0 = fresh();
    }
    entry.1 = now;
    Ok(entry.0.clone())
}

fn pool_is_stale(last_used: Instant, now: Instant) -> bool {
    now.saturating_duration_since(last_used) > IDLE_REUSE_MAX
}

/// The origin's pool carried traffic just now (a long upload or a slow answer ends long after it
/// began; idleness counts from the end).
fn touch(url: &str) {
    let mut map = ORIGINS.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(e) = map.as_mut().and_then(|m| m.get_mut(&origin_of(url))) {
        e.1 = Instant::now();
    }
}

/// Run one request on `url`'s agent and mark its pool used when it ends.
fn with_agent(url: &str, f: impl FnOnce(ureq::Agent) -> Result<HttpResponse, HttpError>) -> Result<HttpResponse, HttpError> {
    let r = f(agent_for(url)?);
    touch(url);
    r
}

#[derive(Debug, Clone)]
pub struct HttpResponse {
    pub status: u16,
    pub headers: Vec<(String, String)>,
    pub body: String,
}

impl HttpResponse {
    pub fn ok(&self) -> bool { (200..300).contains(&self.status) }
    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.iter().find(|(k, _)| k.eq_ignore_ascii_case(name)).map(|(_, v)| v.as_str())
    }
    pub fn json(&self) -> Result<serde_json::Value, serde_json::Error> { serde_json::from_str(&self.body) }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HttpError {
    Timeout,
    /// DNS/connect/TLS/IO failure (message is safe to log; contains no secrets).
    Network(String),
}

impl std::fmt::Display for HttpError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            HttpError::Timeout => write!(f, "request timed out"),
            HttpError::Network(m) => write!(f, "network error: {m}"),
        }
    }
}

/// Classify a transport/IO error message. Windows reports socket deadlines as WSAETIMEDOUT
/// ("... did not properly respond ... (os error 10060)"), which never says "timed out".
fn transport_error(msg: String) -> HttpError {
    let low = msg.to_ascii_lowercase();
    if low.contains("timed out") || low.contains("timeout") || low.contains("os error 10060") || low.contains("did not properly respond") {
        HttpError::Timeout
    } else {
        HttpError::Network(msg)
    }
}

fn convert(res: Result<ureq::Response, ureq::Error>) -> Result<HttpResponse, HttpError> {
    let resp = match res {
        Ok(r) => r,
        Err(ureq::Error::Status(_, r)) => r,
        Err(ureq::Error::Transport(t)) => return Err(transport_error(t.to_string())),
    };
    let status = resp.status();
    let headers = resp
        .headers_names()
        .into_iter()
        .filter_map(|n| resp.header(&n).map(|v| (n.clone(), v.to_string())))
        .collect();
    let mut body = String::new();
    resp.into_reader()
        .take(32 * 1024 * 1024)
        .read_to_string(&mut body)
        .map_err(|e| match e.kind() {
            std::io::ErrorKind::TimedOut | std::io::ErrorKind::WouldBlock => HttpError::Timeout,
            _ => transport_error(e.to_string()),
        })?;
    Ok(HttpResponse { status, headers, body })
}

/// POST raw bytes.
pub fn post(url: &str, headers: &[(&str, &str)], content_type: &str, body: &[u8], timeout: Duration) -> Result<HttpResponse, HttpError> {
    with_agent(url, |agent| {
        let mut req = agent.post(url).timeout(timeout).set("Content-Type", content_type);
        for (k, v) in headers {
            req = req.set(k, v);
        }
        convert(req.send_bytes(body))
    })
}

/// POST a JSON value.
pub fn post_json(url: &str, headers: &[(&str, &str)], body: &serde_json::Value, timeout: Duration) -> Result<HttpResponse, HttpError> {
    post(url, headers, "application/json", body.to_string().as_bytes(), timeout)
}

pub fn get(url: &str, headers: &[(&str, &str)], timeout: Duration) -> Result<HttpResponse, HttpError> {
    with_agent(url, |agent| {
        let mut req = agent.get(url).timeout(timeout);
        for (k, v) in headers {
            req = req.set(k, v);
        }
        convert(req.call())
    })
}

pub fn delete(url: &str, headers: &[(&str, &str)], timeout: Duration) -> Result<HttpResponse, HttpError> {
    with_agent(url, |agent| {
        let mut req = agent.delete(url).timeout(timeout);
        for (k, v) in headers {
            req = req.set(k, v);
        }
        convert(req.call())
    })
}

/// A large download in progress: the status, the announced length and the body as a stream.
pub struct Download {
    pub status: u16,
    pub len: Option<u64>,
    pub body: Box<dyn std::io::Read + Send + Sync>,
}

static DOWNLOAD_AGENT: OnceLock<ureq::Agent> = OnceLock::new();

/// Open `url` for a streamed download (model files): redirects followed, no overall deadline, but
/// a read that stalls for 60 s fails, so a dead connection cannot hang the download for ever.
/// Non-2xx statuses are returned, not turned into errors.
pub fn open_download(url: &str) -> Result<Download, HttpError> {
    let agent = match DOWNLOAD_AGENT.get() {
        Some(a) => a,
        None => {
            let tls = native_tls::TlsConnector::new().map_err(|_| tls_unavailable())?;
            DOWNLOAD_AGENT.get_or_init(|| builder().timeout_read(Duration::from_secs(60)).tls_connector(Arc::new(tls)).redirects(8).build())
        }
    };
    let resp = match agent.get(url).call() {
        Ok(r) => r,
        Err(ureq::Error::Status(_, r)) => r,
        Err(ureq::Error::Transport(t)) => return Err(HttpError::Network(t.to_string())),
    };
    let status = resp.status();
    let len = resp.header("Content-Length").and_then(|v| v.trim().parse().ok());
    Ok(Download { status, len, body: Box::new(resp.into_reader()) })
}

/// Open (and pool) a TLS connection to `url`'s origin in the background, so the real
/// request right after recording reuses a warm keep-alive socket. Errors are ignored.
pub fn prewarm(url: &str) {
    let origin = origin_of(url);
    std::thread::Builder::new()
        .name("prewarm".into())
        .spawn(move || {
            // the origin's own pool, which the real request will use
            let Ok(agent) = agent_for(&origin) else { return };
            let t = crate::core::timing::now_ms();
            let r = agent.head(&format!("{origin}/")).timeout(Duration::from_secs(5)).call();
            crate::log_debug!("prewarm {origin} -> {} in {:.0} ms", match &r { Ok(x) => x.status(), Err(ureq::Error::Status(c, _)) => *c, Err(_) => 0 }, crate::core::timing::now_ms() - t);
            // Drain so the connection returns to the pool.
            if let Ok(resp) | Err(ureq::Error::Status(_, resp)) = r {
                let _ = std::io::copy(&mut resp.into_reader().take(64 * 1024), &mut std::io::sink());
            }
            touch(&origin);
        })
        .ok();
}

/// multipart/form-data builder (ureq 2 has none).
pub struct Multipart {
    boundary: String,
    buf: Vec<u8>,
}

impl Default for Multipart {
    fn default() -> Self { Self::new() }
}

impl Multipart {
    pub fn new() -> Self {
        let n = crate::core::timing::unix_ms() as u64 ^ (std::process::id() as u64) << 20;
        Self { boundary: format!("----OpenTalkBoundary{n:016x}"), buf: Vec::with_capacity(64 * 1024) }
    }
    pub fn text(&mut self, name: &str, value: &str) -> &mut Self {
        self.buf.extend_from_slice(format!("--{}\r\nContent-Disposition: form-data; name=\"{}\"\r\n\r\n", self.boundary, name).as_bytes());
        self.buf.extend_from_slice(value.as_bytes());
        self.buf.extend_from_slice(b"\r\n");
        self
    }
    pub fn file(&mut self, name: &str, filename: &str, content_type: &str, data: &[u8]) -> &mut Self {
        self.buf.extend_from_slice(
            format!(
                "--{}\r\nContent-Disposition: form-data; name=\"{}\"; filename=\"{}\"\r\nContent-Type: {}\r\n\r\n",
                self.boundary, name, filename, content_type
            )
            .as_bytes(),
        );
        self.buf.extend_from_slice(data);
        self.buf.extend_from_slice(b"\r\n");
        self
    }
    /// Returns (content-type header value, body).
    pub fn finish(mut self) -> (String, Vec<u8>) {
        self.buf.extend_from_slice(format!("--{}--\r\n", self.boundary).as_bytes());
        (format!("multipart/form-data; boundary={}", self.boundary), self.buf)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn multipart_shape() {
        let mut m = Multipart::new();
        m.text("model", "whisper-1").file("file", "audio.wav", "audio/wav", b"RIFF");
        let (ct, body) = m.finish();
        let b = String::from_utf8_lossy(&body);
        let boundary = ct.split("boundary=").nth(1).unwrap_or_default();
        assert!(b.starts_with(&format!("--{boundary}\r\n")));
        assert!(b.contains("name=\"model\"\r\n\r\nwhisper-1\r\n"));
        assert!(b.contains("filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\nRIFF\r\n"));
        assert!(b.ends_with(&format!("--{boundary}--\r\n")));
    }

    #[test]
    fn agent_failure_maps_to_network_error() {
        let slot = OnceLock::new();
        let state = Mutex::new(TlsRetry { last_failure: None, logged: false });
        let fail = || Err::<native_tls::TlsConnector, String>("boom".into());
        let err = try_agent_in(&slot, &state, Instant::now(), &fail, &|_| {}).err();
        assert_eq!(err, Some(HttpError::Network(format!("TLS ({TLS_BACKEND}) unavailable"))));
        assert!(slot.get().is_none(), "failure must not be cached in the agent slot");
    }

    #[test]
    fn tls_init_failure_is_retried_rate_limited_and_logged_once() {
        use std::cell::Cell;
        let slot = OnceLock::new();
        let state = Mutex::new(TlsRetry { last_failure: None, logged: false });
        let (calls, logs, healthy) = (Cell::new(0), Cell::new(0), Cell::new(false));
        let factory = || {
            calls.set(calls.get() + 1);
            if healthy.get() { native_tls::TlsConnector::new().map_err(|e| e.to_string()) } else { Err("early logon".to_string()) }
        };
        let log = |_: &str| logs.set(logs.get() + 1);
        let t0 = Instant::now();
        assert!(try_agent_in(&slot, &state, t0, &factory, &log).is_err());
        assert_eq!((calls.get(), logs.get()), (1, 1));
        // Inside the window: no new attempt, even if schannel has recovered.
        healthy.set(true);
        assert!(try_agent_in(&slot, &state, t0 + Duration::from_secs(29), &factory, &log).is_err());
        assert_eq!(calls.get(), 1);
        // After the window: retried and cached.
        assert!(try_agent_in(&slot, &state, t0 + Duration::from_secs(31), &factory, &log).is_ok());
        assert_eq!(calls.get(), 2);
        assert!(try_agent_in(&slot, &state, t0 + Duration::from_secs(32), &factory, &log).is_ok());
        assert_eq!((calls.get(), logs.get()), (2, 1), "success is cached; error logged once");
    }

    #[test]
    fn repeated_failures_log_only_the_first() {
        use std::cell::Cell;
        let slot = OnceLock::new();
        let state = Mutex::new(TlsRetry { last_failure: None, logged: false });
        let (calls, logs) = (Cell::new(0), Cell::new(0));
        let factory = || {
            calls.set(calls.get() + 1);
            Err::<native_tls::TlsConnector, String>("x".into())
        };
        let log = |_: &str| logs.set(logs.get() + 1);
        let t0 = Instant::now();
        for i in 0..3u64 {
            assert!(try_agent_in(&slot, &state, t0 + Duration::from_secs(31 * i), &factory, &log).is_err());
        }
        assert_eq!((calls.get(), logs.get()), (3, 1));
    }

    #[test]
    fn origins_key_the_pools() {
        assert_eq!(origin_of("https://OpenRouter.ai/api/v1/chat/completions"), "https://openrouter.ai");
        assert_eq!(origin_of("http://127.0.0.1:8080/v1?x=1"), "http://127.0.0.1:8080");
        assert_eq!(origin_of("https://api.groq.com"), "https://api.groq.com");
        let t0 = Instant::now();
        assert!(!pool_is_stale(t0, t0 + IDLE_REUSE_MAX));
        assert!(pool_is_stale(t0, t0 + IDLE_REUSE_MAX + Duration::from_millis(1)));
        assert!(!pool_is_stale(t0 + Duration::from_secs(5), t0), "a clock that went backwards is not idle");
    }

    /// A pool that sat idle past `IDLE_REUSE_MAX` is not reused: the next request opens a new
    /// connection (a silently dropped one would swallow it), while back-to-back requests share one.
    #[test]
    fn idle_connections_are_not_reused() {
        use std::io::{BufRead, BufReader, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let accepted = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let n = accepted.clone();
        std::thread::spawn(move || {
            for conn in listener.incoming() {
                let Ok(conn) = conn else { return };
                n.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                std::thread::spawn(move || {
                    let mut w = conn.try_clone().unwrap();
                    let mut r = BufReader::new(conn);
                    loop {
                        // headers, then the (empty) body of a GET
                        let mut line = String::new();
                        loop {
                            line.clear();
                            if r.read_line(&mut line).unwrap_or(0) == 0 {
                                return;
                            }
                            if line == "\r\n" {
                                break;
                            }
                        }
                        if w.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok").is_err() {
                            return;
                        }
                    }
                });
            }
        });
        let url = format!("http://127.0.0.1:{port}/x");
        let count = || accepted.load(std::sync::atomic::Ordering::SeqCst);
        assert_eq!(get(&url, &[], Duration::from_secs(5)).unwrap().body, "ok");
        assert_eq!(get(&url, &[], Duration::from_secs(5)).unwrap().body, "ok");
        assert_eq!(count(), 1, "a recent connection is reused");
        // pretend the pool has been idle past the limit
        {
            let mut map = ORIGINS.lock().unwrap();
            let e = map.as_mut().unwrap().get_mut(&origin_of(&url)).unwrap();
            e.1 = Instant::now().checked_sub(IDLE_REUSE_MAX + Duration::from_secs(1)).unwrap();
        }
        assert_eq!(get(&url, &[], Duration::from_secs(5)).unwrap().body, "ok");
        assert_eq!(count(), 2, "an idle pool is replaced by a fresh connection");
        assert_eq!(get(&url, &[], Duration::from_secs(5)).unwrap().body, "ok");
        assert_eq!(count(), 2, "and the fresh one is reused again");
    }

    #[test]
    fn timeout_messages_are_classified() {
        let wsa = "Network Error: A connection attempt failed because the connected party did not properly respond after a period of time (os error 10060)";
        assert_eq!(transport_error(wsa.into()), HttpError::Timeout);
        assert_eq!(transport_error("io: timed out reading response".into()), HttpError::Timeout);
        assert!(matches!(transport_error("Connect error: connection refused (os error 10061)".into()), HttpError::Network(_)));
    }

    /// Secure Transport stops at TLS 1.2, so a provider that insists on 1.3 would work on Windows
    /// and not here. Any HTTP status counts: only the handshake is in question.
    #[cfg(target_os = "macos")]
    #[test]
    #[ignore = "desktop: talks to every provider's server"]
    fn desktop_every_provider_accepts_our_tls() {
        const HOSTS: [&str; 15] = [
            "api.openai.com",
            "api.groq.com",
            "api.deepgram.com",
            "streaming.assemblyai.com",
            "generativelanguage.googleapis.com",
            "api.mistral.ai",
            "api.x.ai",
            "openrouter.ai",
            "api.anthropic.com",
            "inference.tinfoil.sh",
            "api.us.corti.app",
            "aiplatform.googleapis.com",
            "oauth2.googleapis.com",
            "huggingface.co",
            "files.pythonhosted.org",
        ];
        let agent = try_agent().expect("TLS");
        let refused: Vec<String> = HOSTS
            .iter()
            .filter_map(|h| match agent.get(&format!("https://{h}/")).timeout(Duration::from_secs(20)).call() {
                Err(ureq::Error::Transport(t)) => Some(format!("{h}: {t}")),
                _ => None,
            })
            .collect();
        assert!(refused.is_empty(), "{refused:#?}");
    }
}
