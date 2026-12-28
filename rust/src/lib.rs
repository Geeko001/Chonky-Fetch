use jni::{
    objects::{JClass, JString},
    JNIEnv,
};
use reqwest::{
    header::{
        ACCEPT_RANGES, CONTENT_DISPOSITION, CONTENT_LENGTH, CONTENT_RANGE, CONTENT_TYPE, ETAG,
        IF_MATCH, IF_UNMODIFIED_SINCE, LAST_MODIFIED, RANGE,
    },
    Client,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, VecDeque},
    fs::{self, File, OpenOptions},
    io::{Seek, SeekFrom, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU8, Ordering},
        Arc, Condvar, Mutex, OnceLock,
    },
    thread,
    time::{Duration, Instant},
};

#[derive(Clone, Serialize, Deserialize)]
struct Chunk {
    start: u64,
    end: u64,
    current: u64,
    checkpoints: [bool; 4],
}
/// Pass-local recent-window rate tracker. Never serialized: only the derived
/// `speed` and `stalled` fields are part of the JSON response schema.
#[derive(Clone, Debug)]
struct SpeedTracker {
    samples: VecDeque<(Instant, u64)>,
    smoothed: f64,
    last_progress: Option<Instant>,
}
impl Default for SpeedTracker {
    fn default() -> Self {
        Self {
            samples: VecDeque::new(),
            smoothed: 0.0,
            last_progress: None,
        }
    }
}
impl SpeedTracker {
    fn record(&mut self, bytes: u64, now: Instant) -> (f64, bool) {
        if self
            .last_progress
            .is_some_and(|last| now.duration_since(last) >= SPEED_STALL_AFTER)
        {
            self.reset();
        }
        self.samples.push_back((now, bytes));
        let cutoff = now.checked_sub(SPEED_WINDOW).unwrap_or(now);
        while self.samples.front().is_some_and(|(at, _)| *at < cutoff) {
            self.samples.pop_front();
        }
        let window_bytes: u64 = self.samples.iter().map(|(_, count)| *count).sum();
        let oldest = self.samples.front().map(|(at, _)| *at).unwrap_or(now);
        let elapsed = now.duration_since(oldest).as_secs_f64().max(0.25);
        let rate = window_bytes as f64 / elapsed;
        self.smoothed = if self.smoothed <= 0.0 {
            rate
        } else {
            0.6 * self.smoothed + 0.4 * rate
        };
        self.last_progress = Some(now);
        (self.smoothed, false)
    }
    fn sample(&mut self, now: Instant) -> (f64, bool) {
        let stalled = self
            .last_progress
            .is_none_or(|last| now.duration_since(last) >= SPEED_STALL_AFTER);
        if stalled {
            self.reset();
            return (0.0, true);
        }
        let cutoff = now.checked_sub(SPEED_WINDOW).unwrap_or(now);
        while self.samples.front().is_some_and(|(at, _)| *at < cutoff) {
            self.samples.pop_front();
        }
        (self.smoothed, false)
    }
    fn reset(&mut self) {
        self.samples.clear();
        self.smoothed = 0.0;
        self.last_progress = None;
    }
}
#[derive(Clone, Serialize, Deserialize)]
struct Transfer {
    id: String,
    url: String,
    name: String,
    total: u64,
    accepts_ranges: bool,
    downloaded: u64,
    speed: f64,
    status: String,
    error: String,
    chunks: Vec<Chunk>,
    resumable: bool,
    workers: usize,
    #[serde(default)]
    content_type: Option<String>,
    #[serde(default)]
    etag: Option<String>,
    #[serde(default)]
    last_modified: Option<String>,
    #[serde(default)]
    stream_eof: bool,
    /// Additive backwards-compatible field: true when no bytes arrived recently.
    #[serde(default)]
    stalled: bool,
    #[serde(skip)]
    speed_tracker: SpeedTracker,
}
#[derive(Default)]
struct RunControl {
    running: bool,
}
struct Live {
    data: Mutex<Transfer>,
    directory: PathBuf,
    stop_reason: AtomicU8,
    control: Mutex<RunControl>,
    run_done: Condvar,
    cancellation: Mutex<Option<tokio::sync::watch::Sender<bool>>>,
    file_lock: Mutex<()>,
    active: Mutex<Vec<bool>>,
    can_split: Mutex<Vec<bool>>,
}
const STOP_NONE: u8 = 0;
const STOP_PAUSE: u8 = 1;
const STOP_CANCEL: u8 = 2;
const STOP_SHUTDOWN: u8 = 3;
const STOP_FAILURE: u8 = 4;
const STOP_RANGE_REJECTED: u8 = 5;
// One owner for a run's stop reason. Precedence:
// CANCEL > PAUSE/SHUTDOWN > FAILURE > RANGE_REJECTED > NONE.
const MAX_TRANSIENT_ATTEMPTS: usize = 6;
// Production retry policy: 1s/2s/4s/8s/16s capped at 30s, jittered 75-100%.
#[cfg(not(test))]
const RETRY_BASE_DELAY: Duration = Duration::from_secs(1);
#[cfg(not(test))]
const RETRY_MAX_DELAY: Duration = Duration::from_secs(30);
// Shortened only under cfg(test) so retry exhaustion tests stay deterministic.
#[cfg(test)]
const RETRY_BASE_DELAY: Duration = Duration::from_millis(10);
#[cfg(test)]
const RETRY_MAX_DELAY: Duration = Duration::from_millis(40);
/// Per-read body idle timeout in production: a half-open mobile socket fails
/// in 20 seconds instead of hanging until the 24-hour client timeout.
const BODY_IDLE_TIMEOUT: Duration = Duration::from_secs(20);
const SPEED_WINDOW: Duration = Duration::from_secs(4);
const SPEED_STALL_AFTER: Duration = Duration::from_secs(2);

fn body_idle_timeout() -> Duration {
    #[cfg(test)]
    {
        Duration::from_millis(300)
    }
    #[cfg(not(test))]
    {
        BODY_IDLE_TIMEOUT
    }
}

fn stop_priority(reason: u8) -> u8 {
    match reason {
        STOP_CANCEL => 4,
        STOP_PAUSE | STOP_SHUTDOWN => 3,
        STOP_FAILURE => 2,
        STOP_RANGE_REJECTED => 1,
        _ => 0,
    }
}
/// Atomically records `reason` only when it outranks the current owner.
/// Returns the winning reason.
fn claim_stop_reason(job: &Live, reason: u8) -> u8 {
    let mut current = job.stop_reason.load(Ordering::SeqCst);
    loop {
        if stop_priority(reason) <= stop_priority(current) {
            return current;
        }
        match job.stop_reason.compare_exchange_weak(
            current,
            reason,
            Ordering::SeqCst,
            Ordering::SeqCst,
        ) {
            Ok(_) => return reason,
            Err(actual) => current = actual,
        }
    }
}
/// Clears a transient internal signal only if no higher-priority stop owns the run.
fn clear_stop_reason_if_owned(job: &Live, reason: u8) -> bool {
    job.stop_reason
        .compare_exchange(reason, STOP_NONE, Ordering::SeqCst, Ordering::SeqCst)
        .is_ok()
}
/// At run start, clear the previous stop reason so a new run can be claimed.
/// A CANCEL is never discarded. An explicit RESUME clears a prior PAUSE or
/// SHUTDOWN; on an initial START, a user stop arriving before the run was
/// claimed is preserved and wins instead.
fn reset_stop_reason_for_run(job: &Live, resume: bool) -> bool {
    let mut current = job.stop_reason.load(Ordering::SeqCst);
    loop {
        if current == STOP_CANCEL
            || (!resume && stop_priority(current) >= stop_priority(STOP_PAUSE))
        {
            return false;
        }
        match job.stop_reason.compare_exchange_weak(
            current,
            STOP_NONE,
            Ordering::SeqCst,
            Ordering::SeqCst,
        ) {
            Ok(_) => return true,
            Err(actual) => current = actual,
        }
    }
}
/// RAII split-eligibility guard: `can_split[index]` is false while this worker
/// holds an outstanding body read, and is restored on every exit (including
/// idle timeout, transport error and cancellation) so a free worker can steal
/// the remaining tail.
struct SplitGuard<'a> {
    can_split: &'a Mutex<Vec<bool>>,
    index: usize,
}
impl<'a> SplitGuard<'a> {
    fn acquire(can_split: &'a Mutex<Vec<bool>>, index: usize) -> Self {
        if let Ok(mut split) = can_split.lock() {
            if index < split.len() {
                split[index] = false;
            }
        }
        Self { can_split, index }
    }
}
impl Drop for SplitGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut split) = self.can_split.lock() {
            if self.index < split.len() {
                split[self.index] = true;
            }
        }
    }
}
fn record_speed(data: &mut Transfer, bytes: u64, now: Instant) {
    let (speed, stalled) = data.speed_tracker.record(bytes, now);
    data.speed = speed;
    data.stalled = stalled;
}
fn sample_speed(data: &mut Transfer, now: Instant) {
    let (speed, stalled) = data.speed_tracker.sample(now);
    data.speed = speed;
    data.stalled = stalled;
}
static ROOT: OnceLock<PathBuf> = OnceLock::new();
static INIT_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
static JOBS: OnceLock<Mutex<HashMap<String, Arc<Live>>>> = OnceLock::new();
static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
fn jobs() -> &'static Mutex<HashMap<String, Arc<Live>>> {
    JOBS.get_or_init(|| Mutex::new(HashMap::new()))
}
fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(4)
            .thread_name("xdm-net")
            .enable_all()
            .build()
            .expect("create xDM async runtime")
    })
}
fn root() -> PathBuf {
    ROOT.get()
        .cloned()
        .unwrap_or_else(|| std::env::temp_dir().join("dm-alpha"))
}
fn dir(id: &str) -> PathBuf {
    root().join(id)
}
fn save(job: &Live) -> Result<(), String> {
    if let Ok(d) = job.data.lock() {
        fs::create_dir_all(&job.directory).map_err(|e| format!("state directory: {e}"))?;
        let bytes = serde_json::to_vec(&*d).map_err(|e| format!("serialize state: {e}"))?;
        let tmp = job.directory.join("state.tmp");
        let state = job.directory.join("state.json");
        let mut file = File::create(&tmp).map_err(|e| format!("create state: {e}"))?;
        file.write_all(&bytes)
            .map_err(|e| format!("write state: {e}"))?;
        file.sync_all().map_err(|e| format!("sync state: {e}"))?;
        if let Err(error) = fs::rename(&tmp, &state) {
            // Android/Linux rename replaces atomically. Windows test hosts do
            // not replace an existing destination with std::fs::rename.
            if state.exists() {
                fs::remove_file(&state).map_err(|_| format!("replace state: {error}"))?;
                fs::rename(tmp, state).map_err(|e| format!("replace state: {e}"))?;
            } else {
                return Err(format!("replace state: {error}"));
            }
        }
        Ok(())
    } else {
        Err("transfer state lock poisoned".into())
    }
}
fn json<T: Serialize>(v: T) -> String {
    serde_json::to_string(&v).unwrap_or_else(|_| "{}".into())
}
fn jstr<'a>(env: &mut JNIEnv<'a>, s: JString<'a>) -> String {
    env.get_string(&s).map(|x| x.into()).unwrap_or_default()
}
fn out<'a>(env: &mut JNIEnv<'a>, s: String) -> jni::sys::jstring {
    env.new_string(s)
        .map(|x| x.into_raw())
        .unwrap_or(std::ptr::null_mut())
}
#[derive(Clone, Debug, Default, PartialEq, Eq)]
struct Validators {
    etag: Option<String>,
    last_modified: Option<String>,
}
impl Validators {
    fn from_headers(headers: &reqwest::header::HeaderMap) -> Self {
        Self {
            etag: headers
                .get(ETAG)
                .and_then(|v| v.to_str().ok())
                .map(str::to_owned),
            last_modified: headers
                .get(LAST_MODIFIED)
                .and_then(|v| v.to_str().ok())
                .map(str::to_owned),
        }
    }
    fn can_pin(&self) -> bool {
        self.etag
            .as_deref()
            .is_some_and(|value| !value.trim_start().starts_with("W/"))
            || self.last_modified.is_some()
    }
    fn matches(&self, other: &Self) -> bool {
        if self.etag.is_none() && self.last_modified.is_none() {
            return false;
        }
        self.etag == other.etag && self.last_modified == other.last_modified
    }
}
#[derive(Clone, Debug)]
struct ProbeInfo {
    total: u64,
    accepts_ranges: bool,
    validators: Validators,
    content_type: Option<String>,
    filename: Option<String>,
    final_url: String,
}
fn header_len(headers: &reqwest::header::HeaderMap) -> Option<u64> {
    headers
        .get(CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse::<u64>().ok())
}
fn parse_content_range(value: &str) -> Option<(u64, u64, u64)> {
    let value = value.trim();
    let (unit, range) = value.split_once(' ')?;
    if !unit.eq_ignore_ascii_case("bytes") {
        return None;
    }
    let (interval, total) = range.split_once('/')?;
    if total == "*" {
        return None;
    }
    let (start, end) = interval.split_once('-')?;
    let start = start.parse::<u64>().ok()?;
    let end = end.parse::<u64>().ok()?;
    let total = total.parse::<u64>().ok()?;
    (start <= end && end < total).then_some((start, end, total))
}
fn disposition_filename(headers: &reqwest::header::HeaderMap) -> Option<String> {
    let value = headers.get(CONTENT_DISPOSITION)?.to_str().ok()?;
    let mut fallback = None;
    for parameter in value.split(';').skip(1) {
        let Some((key, raw_value)) = parameter.trim().split_once('=') else {
            continue;
        };
        let raw_value = raw_value.trim().trim_matches('"');
        if key.trim().eq_ignore_ascii_case("filename*") {
            if let Some((_, encoded)) = raw_value.split_once('\'') {
                if let Some((_, encoded)) = encoded.split_once('\'') {
                    if let Some(decoded) = percent_decode_utf8(encoded) {
                        return Some(decoded);
                    }
                }
            }
        } else if key.trim().eq_ignore_ascii_case("filename") {
            fallback = Some(raw_value.replace("\\\"", "\""));
        }
    }
    fallback
}
fn percent_decode_utf8(value: &str) -> Option<String> {
    let input = value.as_bytes();
    let mut output = Vec::with_capacity(input.len());
    let mut index = 0;
    while index < input.len() {
        if input[index] == b'%' {
            let high = *input.get(index + 1)?;
            let low = *input.get(index + 2)?;
            let digit = |byte: u8| match byte {
                b'0'..=b'9' => Some(byte - b'0'),
                b'a'..=b'f' => Some(byte - b'a' + 10),
                b'A'..=b'F' => Some(byte - b'A' + 10),
                _ => None,
            };
            output.push((digit(high)? << 4) | digit(low)?);
            index += 3;
        } else {
            output.push(input[index]);
            index += 1;
        }
    }
    String::from_utf8(output).ok()
}
fn is_explicit_html_download(url: &reqwest::Url, headers: &reqwest::header::HeaderMap) -> bool {
    let attachment = headers
        .get(CONTENT_DISPOSITION)
        .and_then(|value| value.to_str().ok())
        .is_some_and(|value| {
            value
                .split(';')
                .next()
                .is_some_and(|kind| kind.trim().eq_ignore_ascii_case("attachment"))
        });
    let path = url.path().to_ascii_lowercase();
    attachment || path.ends_with(".html") || path.ends_with(".htm")
}
fn is_html_content_type(content_type: &str) -> bool {
    let media_type = content_type.split(';').next().unwrap_or_default().trim();
    media_type.eq_ignore_ascii_case("text/html")
        || media_type.eq_ignore_ascii_case("application/xhtml+xml")
}
fn reject_webpage(
    url: &reqwest::Url,
    headers: &reqwest::header::HeaderMap,
    content_type_hint: Option<&str>,
) -> Result<(), String> {
    let content_type = headers
        .get(CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .or(content_type_hint)
        .unwrap_or_default();
    if is_html_content_type(content_type) && !is_explicit_html_download(url, headers) {
        return Err("The URL returned an HTML webpage, not a direct downloadable resource. Use a direct file URL or a supported source resolver.".into());
    }
    Ok(())
}
fn reject_unsupported_manifest(
    headers: &reqwest::header::HeaderMap,
    content_type_hint: Option<&str>,
) -> Result<(), String> {
    let content_type = headers
        .get(CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .or(content_type_hint)
        .unwrap_or_default()
        .split(';')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase();
    let is_manifest = content_type.contains("mpegurl") || content_type == "application/dash+xml";
    let explicitly_downloaded = disposition_filename(headers).is_some();
    if is_manifest && !explicitly_downloaded {
        return Err("This URL is a streaming manifest (HLS/DASH), not a single media file. xDM does not currently resolve its media segments.".into());
    }
    Ok(())
}
fn body_looks_like_html(bytes: &[u8]) -> bool {
    let bytes = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    let prefix = String::from_utf8_lossy(bytes)
        .trim_start()
        .chars()
        .take(64)
        .collect::<String>()
        .to_ascii_lowercase();
    ["<!doctype html", "<html", "<head", "<body", "<frameset"]
        .iter()
        .any(|marker| prefix.starts_with(marker))
}
fn should_sniff_html(headers: &reqwest::header::HeaderMap) -> bool {
    let content_type = headers
        .get(CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
        .split(';')
        .next()
        .unwrap_or_default()
        .trim();
    content_type.is_empty()
        || content_type.eq_ignore_ascii_case("application/octet-stream")
        || content_type.eq_ignore_ascii_case("binary/octet-stream")
}
fn is_transient_status(status: reqwest::StatusCode) -> bool {
    matches!(status.as_u16(), 408 | 429 | 502 | 503 | 504)
}
fn error_for_status(status: reqwest::StatusCode) -> String {
    let message = match status.as_u16() {
        401 => "Authentication required (HTTP 401). Provide access through a supported authorized source.".into(),
        403 => "Access forbidden (HTTP 403). This resource does not permit the current request.".into(),
        404 | 410 => format!("Resource not found or expired (HTTP {}).", status.as_u16()),
        408 | 504 => "The server timed out while handling the request.".into(),
        429 => "The server rate-limited this request (HTTP 429). Try again later.".into(),
        500..=599 => format!("The download server is unavailable (HTTP {}).", status.as_u16()),
        412 => "__resource_changed__".into(),
        code => format!("The server rejected the request (HTTP {code})."),
    };
    if is_transient_status(status) {
        format!("retryable:{message}")
    } else {
        message
    }
}
fn is_transient_error(error: &str) -> bool {
    error.starts_with("timeout:")
        || error.starts_with("connect:")
        || error.starts_with("network:")
        || error.starts_with("dns:")
        || error.starts_with("retryable:")
}
fn backoff_delay(attempt: usize) -> Duration {
    let shift = attempt.saturating_sub(1).min(5) as u32;
    let base = RETRY_BASE_DELAY
        .saturating_mul(1u32 << shift)
        .min(RETRY_MAX_DELAY);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|elapsed| elapsed.subsec_nanos())
        .unwrap_or(0);
    // Jitter between 75% and 100% of the capped exponential delay.
    base.mul_f64((750 + (nanos % 251)) as f64 / 1000.0)
}
async fn sleep_backoff(
    mut cancellation: tokio::sync::watch::Receiver<bool>,
    attempt: usize,
) -> Result<(), String> {
    if *cancellation.borrow() {
        return Err("__stopped__".into());
    }
    tokio::select! {
        biased;
        _ = cancellation.changed() => Err("__stopped__".into()),
        _ = tokio::time::sleep(backoff_delay(attempt)) => Ok(()),
    }
}
fn redirect_is_downgrade(previous: &[reqwest::Url], next: &reqwest::Url) -> bool {
    previous.last().is_some_and(|url| url.scheme() == "https") && next.scheme() != "https"
}
fn build_client(timeout: Duration) -> Result<Client, String> {
    Client::builder()
        .connect_timeout(Duration::from_secs(20))
        .timeout(timeout)
        .https_only(true)
        .redirect(reqwest::redirect::Policy::custom(|attempt| {
            if redirect_is_downgrade(attempt.previous(), attempt.url()) {
                attempt.error("HTTPS-only downloads reject redirects to plain HTTP")
            } else {
                attempt.follow()
            }
        }))
        .user_agent("XpressDownloadManager/0.1")
        .build()
        .map_err(|e| e.to_string())
}
/// Test-only client for loopback HTTP fixtures. Never reachable in production.
#[cfg(test)]
fn build_http_test_client(timeout: Duration) -> Result<Client, String> {
    Client::builder()
        .connect_timeout(Duration::from_secs(2))
        .timeout(timeout)
        .user_agent("XpressDownloadManager/0.1")
        .build()
        .map_err(|e| e.to_string())
}
#[cfg(not(test))]
fn allow_plain_http(_url: &reqwest::Url) -> bool {
    false
}
#[cfg(test)]
fn allow_plain_http(url: &reqwest::Url) -> bool {
    matches!(url.host_str(), Some("127.0.0.1" | "localhost"))
}
fn client_for_url_with_timeout(_url: &str, timeout: Duration) -> Result<Client, String> {
    #[cfg(test)]
    if reqwest::Url::parse(_url)
        .ok()
        .is_some_and(|parsed| allow_plain_http(&parsed))
    {
        return build_http_test_client(timeout);
    }
    build_client(timeout)
}
fn client_for_url(url: &str) -> Result<Client, String> {
    client_for_url_with_timeout(url, Duration::from_secs(30))
}
/// Public probe/create entry points must reject plain HTTP before any network
/// request; internal loopback fixtures use a separate test-only client.
fn https_only(url: &str) -> Result<String, String> {
    let parsed = reqwest::Url::parse(url.trim())
        .map_err(|_| "Invalid URL. Enter a complete HTTPS address.".to_owned())?;
    if parsed.scheme() != "https" || parsed.host_str().is_none() {
        return Err("Only HTTPS links are supported. Use a direct https:// file URL.".into());
    }
    Ok(parsed.to_string())
}
fn ensure_https_response(response: &reqwest::Response) -> Result<(), String> {
    if response.url().scheme() != "https" && !allow_plain_http(response.url()) {
        return Err("Only HTTPS links are supported. Use a direct https:// file URL.".into());
    }
    Ok(())
}
async fn probe_with(client: &Client, url: &str) -> Result<ProbeInfo, String> {
    let parsed_url = reqwest::Url::parse(url.trim())
        .map_err(|_| "Invalid URL. Enter a complete HTTPS address.".to_owned())?;
    if parsed_url.host_str().is_none() {
        return Err("Invalid URL. Enter a complete HTTPS address.".into());
    }
    if parsed_url.scheme() == "http" && !allow_plain_http(&parsed_url) {
        return Err("Only HTTPS links are supported. Use a direct https:// file URL.".into());
    }
    if !matches!(parsed_url.scheme(), "http" | "https") {
        return Err("Unsupported URL protocol. ChonkyFetch supports HTTPS links only.".into());
    }
    let request_url = parsed_url.to_string();
    let head = client.head(&request_url).send().await;
    let (head_total, mut validators, mut content_type, mut filename, _head_ranges) = match head {
        Ok(response) if response.status().is_success() => (
            header_len(response.headers()).unwrap_or(0),
            Validators::from_headers(response.headers()),
            response
                .headers()
                .get(CONTENT_TYPE)
                .and_then(|value| value.to_str().ok())
                .map(str::to_owned),
            disposition_filename(response.headers()),
            response
                .headers()
                .get(ACCEPT_RANGES)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|v| v.split(',').any(|x| x.trim().eq_ignore_ascii_case("bytes"))),
        ),
        _ => (0, Validators::default(), None, None, false),
    };

    // A HEAD response or Accept-Ranges header is only a hint. Read a small
    // prefix while probing so an HTML watch page is not mistaken for a file.
    let mut response = client
        .get(&request_url)
        .header(RANGE, "bytes=0-1023")
        .send()
        .await
        .map_err(map_request_error)?;
    ensure_https_response(&response)?;
    let final_url = response.url().to_string();
    if response.status().as_u16() == 416 && head_total == 0 {
        return Ok(ProbeInfo {
            total: 0,
            accepts_ranges: false,
            validators,
            content_type,
            filename,
            final_url,
        });
    }
    if !response.status().is_success() {
        return Err(error_for_status(response.status()));
    }
    let response_validators = Validators::from_headers(response.headers());
    if let Some(value) = response
        .headers()
        .get(CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
    {
        content_type = Some(value.to_owned());
    }
    if let Some(value) = disposition_filename(response.headers()) {
        filename = Some(value);
    }
    reject_webpage(response.url(), response.headers(), content_type.as_deref())?;
    reject_unsupported_manifest(response.headers(), content_type.as_deref())?;
    if !is_explicit_html_download(response.url(), response.headers())
        && should_sniff_html(response.headers())
    {
        let (_probe_sender, mut probe_cancel) = tokio::sync::watch::channel(false);
        let prefix = next_body_chunk(&mut response, &mut probe_cancel, body_idle_timeout()).await?;
        if let Some(prefix) = prefix {
            if body_looks_like_html(&prefix) {
                return Err("The URL returned an HTML webpage, not a direct downloadable resource. Use a direct file URL or a supported source resolver.".into());
            }
        }
    }
    if response_validators.etag.is_some() || response_validators.last_modified.is_some() {
        validators = response_validators.clone();
    }
    if response.status().as_u16() == 206 {
        let range = response
            .headers()
            .get(CONTENT_RANGE)
            .and_then(|v| v.to_str().ok())
            .and_then(parse_content_range);
        if let Some((0, end, total)) = range.filter(|(start, _, _)| *start == 0) {
            let expected_end = 1023.min(total.saturating_sub(1));
            let expected_length = expected_end.saturating_add(1);
            if end != expected_end
                || header_len(response.headers()).is_some_and(|length| length != expected_length)
            {
                return Ok(ProbeInfo {
                    total: head_total,
                    accepts_ranges: false,
                    validators,
                    content_type,
                    filename,
                    final_url,
                });
            }
            return Ok(ProbeInfo {
                total,
                accepts_ranges: true,
                validators,
                content_type,
                filename,
                final_url,
            });
        }
        // A malformed partial response is not safe to use for chunking.
        return Ok(ProbeInfo {
            total: head_total,
            accepts_ranges: false,
            validators,
            content_type,
            filename,
            final_url,
        });
    }
    if response.status().as_u16() != 200 {
        return Err(format!(
            "HTTP {} / endpoint refused or expired",
            response.status().as_u16()
        ));
    }
    let total = header_len(response.headers()).unwrap_or(head_total);
    Ok(ProbeInfo {
        total,
        accepts_ranges: false,
        validators,
        content_type,
        filename,
        final_url,
    })
}
async fn probe(url: &str) -> Result<ProbeInfo, String> {
    probe_with(&client_for_url(url)?, url).await
}
fn validators_for(t: &Transfer) -> Validators {
    Validators {
        etag: t.etag.clone(),
        last_modified: t.last_modified.clone(),
    }
}
fn write_validators(t: &mut Transfer, validators: &Validators) {
    t.etag = validators.etag.clone();
    t.last_modified = validators.last_modified.clone();
}
fn make_chunks(total: u64, count: usize) -> Vec<Chunk> {
    if total == 0 {
        return vec![Chunk {
            start: 0,
            end: 0,
            current: 0,
            checkpoints: [false; 4],
        }];
    }
    let count = count.max(1).min(total.min(8) as usize);
    (0..count)
        .map(|i| {
            let start = (total as u128 * i as u128 / count as u128) as u64;
            let next = (total as u128 * (i + 1) as u128 / count as u128) as u64;
            Chunk {
                start,
                end: next - 1,
                current: start,
                checkpoints: [false; 4],
            }
        })
        .collect()
}
fn validate_saved_transfer(data: &mut Transfer, directory: &Path) -> Result<(), String> {
    if data.id.is_empty() || data.chunks.is_empty() {
        return Err("saved transfer has no id or chunks".into());
    }
    data.workers = data.workers.clamp(1, 8);
    if data.total > 0 {
        let mut ordered = data.chunks.iter().collect::<Vec<_>>();
        ordered.sort_by_key(|chunk| chunk.start);
        let mut next = 0u64;
        for chunk in &ordered {
            if chunk.start != next
                || chunk.start > chunk.end
                || chunk.end >= data.total
                || chunk.current < chunk.start
                || chunk.current > chunk.end + 1
            {
                return Err("saved chunk boundaries or offsets are invalid".into());
            }
            next = chunk.end + 1;
        }
        if next != data.total {
            return Err("saved chunks do not cover the complete resource".into());
        }
    } else if data.chunks.len() != 1 || data.chunks[0].start != 0 {
        return Err("saved unknown-size transfer has invalid chunks".into());
    }
    let payload = directory.join("payload.part");
    let file_len = fs::metadata(&payload).map(|m| m.len()).unwrap_or(0);
    if data
        .chunks
        .iter()
        .any(|chunk| chunk.current > chunk.start && chunk.current > file_len)
    {
        reset_saved_progress(
            data,
            directory,
            "Saved progress exceeded the partial file; transfer will restart",
        );
    }
    data.downloaded = data
        .chunks
        .iter()
        .map(|chunk| chunk.current.saturating_sub(chunk.start))
        .sum();
    if data.total == 0 {
        data.chunks[0].end = data.chunks[0].current.saturating_sub(1);
    }
    if data.total > 0 && data.downloaded > data.total {
        return Err("saved byte count exceeds the expected file size".into());
    }
    for chunk in &mut data.chunks {
        let span = chunk.end.saturating_sub(chunk.start).saturating_add(1);
        let done = chunk.current.saturating_sub(chunk.start);
        for q in 1..=4 {
            chunk.checkpoints[q - 1] = (done as u128) * 4 >= (span as u128) * q as u128;
        }
    }
    if data.status == "downloading" {
        data.status = "interrupted".into();
    }
    if data.status == "completed" {
        let invalid_known_size = data.total > 0 && file_len != data.total;
        let invalid_unknown_size =
            data.total == 0 && (!data.stream_eof || file_len != data.downloaded);
        if invalid_known_size || invalid_unknown_size {
            reset_saved_progress(
                data,
                directory,
                "Completed state did not match the saved file; transfer will restart",
            );
        }
    }
    if !matches!(
        data.status.as_str(),
        "queued" | "interrupted" | "paused" | "completed" | "failed" | "cancelled"
    ) {
        return Err("saved transfer has an unknown state".into());
    }
    Ok(())
}
fn reset_saved_progress(data: &mut Transfer, directory: &Path, message: &str) {
    let _ = File::create(directory.join("payload.part"));
    data.chunks = make_chunks(data.total, 1);
    data.downloaded = 0;
    data.speed = 0.0;
    data.stream_eof = false;
    data.status = "interrupted".into();
    data.error = message.into();
}
fn corrupt_state_placeholder(id: String, directory: &Path) -> Transfer {
    let _ = File::create(directory.join("payload.part"));
    Transfer {
        id,
        url: String::new(),
        name: "Recovered transfer (saved state is damaged)".into(),
        total: 0,
        accepts_ranges: false,
        downloaded: 0,
        speed: 0.0,
        status: "failed".into(),
        error: "Saved transfer state was unreadable; clear it and add the URL again".into(),
        chunks: make_chunks(0, 1),
        resumable: false,
        workers: 1,
        content_type: None,
        etag: None,
        last_modified: None,
        stream_eof: false,
        stalled: false,
        speed_tracker: SpeedTracker::default(),
    }
}
#[no_mangle]
// Tie JNI object lifetimes to the environment lifetime, matching jni 0.21's API.
pub extern "system" fn Java_com_dm_app_NativeEngine_init<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    path: JString<'a>,
) -> jni::sys::jstring {
    let _init_guard = match INIT_LOCK.get_or_init(|| Mutex::new(())).lock() {
        Ok(guard) => guard,
        Err(_) => return out(&mut e, "native initialization lock poisoned".into()),
    };
    if ROOT.get().is_some() {
        return out(&mut e, "ok".into());
    }
    let p = jstr(&mut e, path);
    let _ = ROOT.set(PathBuf::from(p));
    let _ = fs::create_dir_all(root());
    if let Ok(entries) = fs::read_dir(root()) {
        for x in entries.flatten() {
            let directory = x.path();
            if !directory.is_dir() {
                continue;
            }
            let entry_id = x.file_name().to_string_lossy().into_owned();
            let has_state =
                directory.join("state.json").exists() || directory.join("state.tmp").exists();
            if !has_state {
                continue;
            }
            let state = fs::read(directory.join("state.json"))
                .ok()
                .and_then(|bytes| serde_json::from_slice::<Transfer>(&bytes).ok())
                .or_else(|| {
                    fs::read(directory.join("state.tmp"))
                        .ok()
                        .and_then(|bytes| serde_json::from_slice::<Transfer>(&bytes).ok())
                });
            let mut transfer = match state {
                Some(mut state) => {
                    if state.id == entry_id
                        && validate_saved_transfer(&mut state, &directory).is_ok()
                    {
                        state
                    } else {
                        corrupt_state_placeholder(entry_id, &directory)
                    }
                }
                None => corrupt_state_placeholder(entry_id, &directory),
            };
            if transfer.status == "downloading" {
                transfer.status = "interrupted".into();
            }
            if https_only(&transfer.url).is_err() {
                transfer.status = "failed".into();
                transfer.error =
                    "Only HTTPS links are supported. Use a direct https:// file URL.".into();
                transfer.speed = 0.0;
                transfer.stalled = false;
            }
            let live = Arc::new(Live {
                data: Mutex::new(transfer.clone()),
                directory,
                stop_reason: AtomicU8::new(STOP_NONE),
                control: Mutex::new(RunControl::default()),
                run_done: Condvar::new(),
                cancellation: Mutex::new(None),
                file_lock: Mutex::new(()),
                active: Mutex::new(Vec::new()),
                can_split: Mutex::new(Vec::new()),
            });
            if let Ok(mut m) = jobs().lock() {
                m.insert(transfer.id, live.clone());
            }
            let _ = save(&live);
        }
    }
    out(&mut e, "ok".into())
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_probe<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    url: JString<'a>,
) -> jni::sys::jstring {
    let u = jstr(&mut e, url);
    out(
        &mut e,
        match https_only(&u).and_then(|_| runtime().block_on(probe(&u))) {
            Ok(info) => json(
                serde_json::json!({"ok":true,"size":info.total,"ranges":info.accepts_ranges,"content_type":info.content_type,"filename":info.filename,"final_url":info.final_url}),
            ),
            Err(x) => json(serde_json::json!({"ok":false,"error":x})),
        },
    )
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_create<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    url: JString<'a>,
    name: JString<'a>,
    workers: jni::sys::jint,
    resumable: jni::sys::jboolean,
) -> jni::sys::jstring {
    let u = jstr(&mut e, url);
    let n = jstr(&mut e, name);
    let result = https_only(&u)
        .and_then(|_| runtime().block_on(probe(&u)))
        .and_then(|info| {
            let id = uuid::Uuid::new_v4().to_string();
            let total = info.total;
            let count = if total == 0 || !info.accepts_ranges || !info.validators.can_pin() {
                1
            } else {
                ((total / 8_388_608).clamp(1, 8) as usize).min((workers.max(1) as usize) * 2)
            };
            let chunks = make_chunks(total, if info.accepts_ranges { count } else { 1 });
            let t = Transfer {
                id: id.clone(),
                url: u.clone(),
                name: if n.trim().is_empty() {
                    "download".into()
                } else {
                    n.clone()
                },
                total,
                accepts_ranges: info.accepts_ranges,
                downloaded: 0,
                speed: 0.0,
                status: "queued".into(),
                error: String::new(),
                chunks,
                resumable: resumable != 0,
                workers: workers.clamp(1, 8) as usize,
                content_type: info.content_type,
                etag: info.validators.etag,
                last_modified: info.validators.last_modified,
                stream_eof: false,
                stalled: false,
                speed_tracker: SpeedTracker::default(),
            };
            let directory = dir(&id);
            let live = Arc::new(Live {
                data: Mutex::new(t),
                directory: directory.clone(),
                stop_reason: AtomicU8::new(STOP_NONE),
                control: Mutex::new(RunControl::default()),
                run_done: Condvar::new(),
                cancellation: Mutex::new(None),
                file_lock: Mutex::new(()),
                active: Mutex::new(Vec::new()),
                can_split: Mutex::new(Vec::new()),
            });
            fs::create_dir_all(directory).map_err(|e| e.to_string())?;
            save(&live)?;
            if let Ok(mut m) = jobs().lock() {
                m.insert(id.clone(), live.clone());
            }
            Ok(id)
        });
    out(
        &mut e,
        match result {
            Ok(x) => json(serde_json::json!({"ok":true,"id":x})),
            Err(x) => json(serde_json::json!({"ok":false,"error":x})),
        },
    )
}
fn get(id: &str) -> Option<Arc<Live>> {
    jobs().lock().ok()?.get(id).cloned()
}
fn take_work(job: &Live, queue: &Mutex<VecDeque<usize>>) -> Option<usize> {
    if let Ok(mut q) = queue.lock() {
        if let Some(ix) = q.pop_front() {
            if let Ok(mut active) = job.active.lock() {
                if ix < active.len() {
                    active[ix] = true;
                }
            }
            return Some(ix);
        }
    }

    // An idle worker steals the second half of the largest active tail.
    const MIN_SPLIT_REMAINDER: u64 = 32 * 1024 * 1024;
    let mut d = job.data.lock().ok()?;
    if !d.accepts_ranges || d.total == 0 {
        return None;
    }
    let max_chunks = d.workers.saturating_mul(4).clamp(1, 32);
    if d.chunks.len() >= max_chunks {
        return None;
    }
    let mut active = job.active.lock().ok()?;
    let mut can_split = job.can_split.lock().ok()?;
    let candidate = active
        .iter()
        .enumerate()
        .filter(|(i, is_active)| **is_active && can_split.get(*i) == Some(&true))
        .filter_map(|(i, _)| {
            let c = d.chunks.get(i)?;
            let remaining = c.end.saturating_sub(c.current).saturating_add(1);
            (remaining >= MIN_SPLIT_REMAINDER).then_some((i, remaining))
        })
        .max_by_key(|(_, remaining)| *remaining)?;
    let (ix, remaining) = candidate;
    let old_end = d.chunks[ix].end;
    let midpoint = d.chunks[ix].current + (remaining / 2).saturating_sub(1);
    d.chunks[ix].end = midpoint;
    d.chunks[ix].checkpoints = [false; 4];
    let new_ix = d.chunks.len();
    d.chunks.push(Chunk {
        start: midpoint + 1,
        end: old_end,
        current: midpoint + 1,
        checkpoints: [false; 4],
    });
    active.push(true);
    can_split.push(false);
    Some(new_ix)
}

fn schedule_run(job: Arc<Live>, resume: bool) {
    let mut retry_after_stop = false;
    let run_needs_revalidation = {
        let Ok(mut control) = job.control.lock() else {
            return;
        };
        if control.running {
            if !resume || job.stop_reason.load(Ordering::SeqCst) == STOP_NONE {
                return;
            }
            while control.running {
                match job.run_done.wait(control) {
                    Ok(next) => control = next,
                    Err(_) => return,
                }
            }
            retry_after_stop = true;
            None
        } else {
            let reason = job.stop_reason.load(Ordering::SeqCst);
            if reason == STOP_CANCEL
                || (!resume && stop_priority(reason) >= stop_priority(STOP_PAUSE))
            {
                return;
            }
            let (accepted, needs_revalidation) = job
                .data
                .lock()
                .map(|data| {
                    let url_ok = reqwest::Url::parse(&data.url).is_ok_and(|parsed| {
                        parsed.scheme() == "https" || allow_plain_http(&parsed)
                    });
                    if !url_ok {
                        return (false, false);
                    }
                    if resume {
                        let accepted = matches!(
                            data.status.as_str(),
                            "queued" | "paused" | "interrupted" | "failed"
                        );
                        (accepted, accepted && data.status != "queued")
                    } else {
                        (data.status == "queued", false)
                    }
                })
                .unwrap_or((false, false));
            if !accepted || !reset_stop_reason_for_run(&job, resume) {
                return;
            }
            control.running = true;
            let (sender, receiver) = tokio::sync::watch::channel(false);
            if let Ok(mut active_sender) = job.cancellation.lock() {
                *active_sender = Some(sender);
            }
            Some((receiver, needs_revalidation))
        }
    };
    if retry_after_stop {
        schedule_run(job, true);
        return;
    }
    let Some((cancellation, needs_revalidation)) = run_needs_revalidation else {
        return;
    };
    // Mark the transfer active before starting the worker. The worker may spend
    // several seconds revalidating the resource; Android must not mistake that
    // window for an idle service and shut the native engine down.
    if let Err(error) = (|| -> Result<(), String> {
        {
            let mut data = job.data.lock().map_err(|e| e.to_string())?;
            data.status = "downloading".into();
            data.error.clear();
            data.speed = 0.0;
            data.stalled = false;
            data.speed_tracker.reset();
        }
        save(&job)
    })() {
        abort_started_run(&job, format!("Could not persist transfer start: {error}"));
        return;
    }
    let worker_job = job.clone();
    if let Err(error) = thread::Builder::new()
        .name("xdm-transfer".into())
        .spawn(move || run(worker_job, cancellation, needs_revalidation))
    {
        abort_started_run(&job, format!("Could not start transfer worker: {error}"));
    }
}

/// Every exit path from a claimed run must notify `run_done` and clear
/// `control.running`, otherwise JNI pause/cancel/shutdown can block forever.
fn abort_started_run(job: &Arc<Live>, error: String) {
    let reason = claim_stop_reason(job, STOP_FAILURE);
    if reason == STOP_FAILURE {
        if let Ok(mut data) = job.data.lock() {
            data.status = "failed".into();
            data.error = error;
        }
    }
    finish_run(job);
}

fn reset_payload(job: &Live) -> Result<(), String> {
    File::create(job.directory.join("payload.part"))
        .and_then(|file| file.sync_all())
        .map_err(|e| format!("reset partial file: {e}"))
}

/// Returns `Ok(true)` when remote revalidation succeeded, `Ok(false)` when a
/// transient probe failure exhausted the retry budget and left the job paused
/// (resumable), and `Err` for a permanent error or cancellation.
async fn reconcile_remote(
    job: &Live,
    mut cancellation: tokio::sync::watch::Receiver<bool>,
) -> Result<bool, String> {
    let (url, old_total, old_validators, has_progress, resumable, workers) = {
        let data = job.data.lock().map_err(|e| e.to_string())?;
        (
            data.url.clone(),
            data.total,
            validators_for(&data),
            data.downloaded > 0 || data.chunks.iter().any(|c| c.current > c.start),
            data.resumable,
            data.workers,
        )
    };
    let client = client_for_url(&url)?;
    let mut attempt = 0usize;
    let info = loop {
        if *cancellation.borrow() || job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
            return Err("__stopped__".into());
        }
        let result = tokio::select! {
            biased;
            _ = cancellation.changed() => return Err("__stopped__".into()),
            result = probe_with(&client, &url) => result,
        };
        match result {
            Ok(info) => break info,
            Err(error) => {
                if !is_transient_error(&error)
                    || job.stop_reason.load(Ordering::SeqCst) != STOP_NONE
                    || attempt + 1 >= MAX_TRANSIENT_ATTEMPTS
                {
                    if is_transient_error(&error)
                        && job.stop_reason.load(Ordering::SeqCst) == STOP_NONE
                    {
                        // Transient probe failures must not terminal-fail a
                        // resumable transfer: keep payload and validators, pause
                        // with a readable message so Resume can retry later.
                        if let Ok(mut data) = job.data.lock() {
                            if data.status == "downloading" {
                                data.status = "paused".into();
                            }
                            data.error = describe_network_error(&error);
                            data.speed = 0.0;
                            data.stalled = false;
                            data.speed_tracker.reset();
                        }
                        let _ = save(job);
                        return Ok(false);
                    }
                    return Err(error);
                }
                attempt += 1;
                sleep_backoff(cancellation.clone(), attempt).await?;
            }
        }
    };
    let same_resource = old_total == info.total && old_validators.matches(&info.validators);
    let preserve = resumable && has_progress && same_resource && info.accepts_ranges;
    let reset = has_progress && !preserve;
    if reset {
        reset_payload(job)?;
    }
    let mut data = job.data.lock().map_err(|e| e.to_string())?;
    data.stream_eof = false;
    data.content_type = info.content_type.clone();
    if reset || !has_progress {
        data.total = info.total;
        data.accepts_ranges = info.accepts_ranges;
        write_validators(&mut data, &info.validators);
        let count = if info.accepts_ranges && info.total > 0 && info.validators.can_pin() {
            ((info.total / 8_388_608).clamp(1, 8) as usize).min(workers * 2)
        } else {
            1
        };
        data.chunks = make_chunks(info.total, count);
        data.downloaded = 0;
        data.speed = 0.0;
        data.stream_eof = false;
    }
    if reset {
        data.error =
            "Remote resource changed or could not be validated; restarted from the beginning"
                .into();
    }
    Ok(true)
}

fn run(job: Arc<Live>, cancellation: tokio::sync::watch::Receiver<bool>, needs_revalidation: bool) {
    run_with_spawner(job, cancellation, needs_revalidation, |_, task| {
        thread::Builder::new().name("xdm-worker".into()).spawn(task)
    });
}

fn run_with_spawner<F>(
    job: Arc<Live>,
    cancellation: tokio::sync::watch::Receiver<bool>,
    needs_revalidation: bool,
    spawner: F,
) where
    F: Fn(usize, Box<dyn FnOnce() + Send>) -> std::io::Result<thread::JoinHandle<()>>,
{
    let url = job
        .data
        .lock()
        .map(|data| data.url.clone())
        .unwrap_or_default();
    // Total client lifetime stays bounded; per-read body idle timeout (20s)
    // is what stops a half-open mobile socket from hanging for hours.
    let client = match client_for_url_with_timeout(&url, Duration::from_secs(60 * 60 * 24)) {
        Ok(client) => Arc::new(client),
        Err(error) => {
            fail_job(&job, error);
            finish_run(&job);
            return;
        }
    };
    if needs_revalidation {
        match runtime().block_on(reconcile_remote(&job, cancellation.clone())) {
            Ok(true) => {}
            Ok(false) => {
                finish_run(&job);
                return;
            }
            Err(error) => {
                if error != "__stopped__" {
                    fail_job(&job, error);
                    let _ = save(&job);
                }
                finish_run(&job);
                return;
            }
        }
    }

    loop {
        if let Ok(mut data) = job.data.lock() {
            data.status = "downloading".into();
            data.error.clear();
        }
        if let Err(error) = save(&job) {
            fail_job(&job, error);
            break;
        }
        let range_rejected =
            match run_pass_with_spawner(&job, client.clone(), cancellation.clone(), &spawner) {
                Ok(value) => value,
                Err(error) => {
                    if job.stop_reason.load(Ordering::SeqCst) == STOP_NONE {
                        fail_job(&job, error);
                    }
                    false
                }
            };
        if range_rejected {
            // Never replace the live watch token: a CANCEL/PAUSE may already
            // have been signalled through it.
            if !clear_stop_reason_if_owned(&job, STOP_RANGE_REJECTED) {
                break;
            }
            if let Err(error) = fallback_to_stream(&job) {
                fail_job(&job, error);
                break;
            }
            continue;
        }
        finish_transfer(&job);
        let _ = save(&job);
        break;
    }
    finish_run(&job);
}

fn fail_job(job: &Live, error: String) {
    let reason = claim_stop_reason(job, STOP_FAILURE);
    if reason == STOP_FAILURE {
        if let Ok(mut data) = job.data.lock() {
            data.status = "failed".into();
            data.error = describe_network_error(&error);
            data.speed = 0.0;
            data.stalled = false;
            data.speed_tracker.reset();
        }
    }
    if let Ok(sender) = job.cancellation.lock() {
        if let Some(sender) = sender.as_ref() {
            let _ = sender.send(true);
        }
    }
}

fn fallback_to_stream(job: &Live) -> Result<(), String> {
    let mut data = job.data.lock().map_err(|e| e.to_string())?;
    data.accepts_ranges = false;
    data.chunks = make_chunks(data.total, 1);
    data.downloaded = 0;
    data.speed = 0.0;
    data.stalled = false;
    data.speed_tracker.reset();
    data.stream_eof = false;
    data.error.clear();
    drop(data);
    reset_payload(job)?;
    save(job)
}

fn finish_transfer(job: &Live) {
    if let Ok(mut data) = job.data.lock() {
        if data.status == "downloading" {
            let complete = if data.total == 0 {
                data.stream_eof
            } else {
                data.chunks.iter().all(|c| c.current > c.end) && data.downloaded == data.total
            };
            if complete {
                data.status = "completed".into();
            } else if job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
                data.status = match job.stop_reason.load(Ordering::SeqCst) {
                    STOP_PAUSE => "paused",
                    STOP_CANCEL => "cancelled",
                    STOP_SHUTDOWN => "interrupted",
                    _ => "failed",
                }
                .into();
                if matches!(
                    job.stop_reason.load(Ordering::SeqCst),
                    STOP_PAUSE | STOP_CANCEL | STOP_SHUTDOWN
                ) {
                    data.error.clear();
                }
            } else {
                data.status = "failed".into();
                data.error = "Transfer ended before all expected bytes were received".into();
            }
        }
    }
}

fn finish_run(job: &Arc<Live>) {
    // Hold `control` across the final stop-reason decision. A stop arriving
    // during teardown either wins before we read the reason, or waits on this
    // lock and is applied by its own `request_stop` once `running` is false.
    let Ok(mut control) = job.control.lock() else {
        return;
    };
    if !control.running {
        job.run_done.notify_all();
        return;
    }
    let reason = job.stop_reason.load(Ordering::SeqCst);
    if let Ok(_file_guard) = job.file_lock.lock() {
        let payload = job.directory.join("payload.part");
        if reason == STOP_CANCEL {
            let _ = fs::remove_file(&payload);
            if let Ok(mut data) = job.data.lock() {
                data.chunks = make_chunks(data.total, 1);
                data.downloaded = 0;
                data.stream_eof = false;
                data.speed = 0.0;
                data.stalled = false;
                data.speed_tracker.reset();
                data.status = "cancelled".into();
                data.error.clear();
            }
        } else if payload.exists() {
            let _ = File::open(&payload).and_then(|file| file.sync_data());
        }
        if let Ok(mut data) = job.data.lock() {
            data.speed = 0.0;
            data.stalled = false;
            data.speed_tracker.reset();
            if data.status == "downloading" {
                data.status = match reason {
                    STOP_PAUSE => "paused",
                    STOP_CANCEL => "cancelled",
                    STOP_SHUTDOWN => "interrupted",
                    STOP_FAILURE => "failed",
                    _ => "failed",
                }
                .into();
                if reason == STOP_NONE {
                    data.error = "Transfer stopped unexpectedly".into();
                }
            }
        }
        let _ = save(job);
    }
    if let Ok(mut sender) = job.cancellation.lock() {
        *sender = None;
    }
    control.running = false;
    job.run_done.notify_all();
}

fn request_stop(job: &Arc<Live>, reason: u8) {
    {
        let Ok(mut control) = job.control.lock() else {
            return;
        };
        if control.running {
            claim_stop_reason(job, reason);
            if let Ok(sender) = job.cancellation.lock() {
                if let Some(sender) = sender.as_ref() {
                    let _ = sender.send(true);
                }
            }
            while control.running {
                match job.run_done.wait(control) {
                    Ok(next) => control = next,
                    Err(_) => return,
                }
            }
            // Re-check the final reason after run_done: a higher-priority stop
            // may have arrived while waiting. Never downgrade its outcome.
            let final_reason = job.stop_reason.load(Ordering::SeqCst);
            drop(control);
            if stop_priority(final_reason) > stop_priority(reason) {
                return;
            }
            if claim_stop_reason(job, reason) == reason {
                apply_idle_stop(job, reason);
            }
            return;
        }
    }

    if claim_stop_reason(job, reason) != reason {
        return;
    }
    apply_idle_stop(job, reason);
}

fn apply_idle_stop(job: &Arc<Live>, reason: u8) {
    if let Ok(_file_guard) = job.file_lock.lock() {
        if reason == STOP_CANCEL {
            let _ = fs::remove_file(job.directory.join("payload.part"));
        } else {
            let payload = job.directory.join("payload.part");
            if payload.exists() {
                let _ = File::open(payload).and_then(|file| file.sync_data());
            }
        }
        if let Ok(mut data) = job.data.lock() {
            match reason {
                STOP_PAUSE if matches!(data.status.as_str(), "queued" | "downloading") => {
                    data.status = "paused".into();
                    data.speed = 0.0;
                    data.stalled = false;
                    data.speed_tracker.reset();
                }
                STOP_CANCEL => {
                    data.status = "cancelled".into();
                    data.error.clear();
                    data.chunks = make_chunks(data.total, 1);
                    data.downloaded = 0;
                    data.speed = 0.0;
                    data.stalled = false;
                    data.speed_tracker.reset();
                    data.stream_eof = false;
                }
                STOP_SHUTDOWN if data.status == "downloading" => {
                    data.status = "interrupted".into();
                    data.speed = 0.0;
                    data.stalled = false;
                    data.speed_tracker.reset();
                }
                _ => {}
            }
        }
        let _ = save(job);
    }
}

fn run_pass_with_spawner<F>(
    job: &Arc<Live>,
    client: Arc<Client>,
    cancellation: tokio::sync::watch::Receiver<bool>,
    spawner: F,
) -> Result<bool, String>
where
    F: Fn(usize, Box<dyn FnOnce() + Send>) -> std::io::Result<thread::JoinHandle<()>>,
{
    let (workers, count) = job
        .data
        .lock()
        .map(|d| {
            let parallel = d.accepts_ranges && d.total > 0 && validators_for(&d).can_pin();
            (if parallel { d.workers } else { 1 }, d.chunks.len())
        })
        .map_err(|e| e.to_string())?;
    *job.active.lock().map_err(|e| e.to_string())? = vec![false; count];
    *job.can_split.lock().map_err(|e| e.to_string())? = vec![false; count];
    let queue = Arc::new(Mutex::new((0..count).collect::<VecDeque<_>>()));
    let mut handles = Vec::new();
    let mut spawn_error = None;
    for index in 0..workers.min(count).clamp(1, 8) {
        let j = job.clone();
        let q = queue.clone();
        let c = client.clone();
        let cancel = cancellation.clone();
        let task: Box<dyn FnOnce() + Send> = Box::new(move || worker_loop(j, q, c, cancel));
        match spawner(index, task) {
            Ok(handle) => handles.push(handle),
            Err(error) => {
                spawn_error = Some(format!("Could not start transfer worker: {error}"));
                break;
            }
        }
    }
    if let Some(error) = spawn_error {
        // Signal any already-created workers to exit, join them, then record
        // failure through the single stop owner. Never panic or leave
        // `control.running` set, which would hang JNI pause/cancel/shutdown.
        if let Ok(sender) = job.cancellation.lock() {
            if let Some(sender) = sender.as_ref() {
                let _ = sender.send(true);
            }
        }
        let reason = claim_stop_reason(job, STOP_FAILURE);
        for handle in handles {
            let _ = handle.join();
        }
        if reason == STOP_FAILURE {
            if let Ok(mut data) = job.data.lock() {
                data.status = "failed".into();
                data.error = error.clone();
                data.speed = 0.0;
                data.stalled = false;
                data.speed_tracker.reset();
            }
            let _ = save(job);
        }
        return Err(error);
    }
    for handle in handles {
        if handle.join().is_err() {
            fail_job(job, "Transfer worker terminated unexpectedly".into());
        }
    }
    let range_rejected = job
        .data
        .lock()
        .map(|d| d.error == "__range_rejected__")
        .unwrap_or(false);
    if range_rejected && job.stop_reason.load(Ordering::SeqCst) == STOP_RANGE_REJECTED {
        return Ok(true);
    }
    let error = job
        .data
        .lock()
        .map(|d| d.error.clone())
        .unwrap_or_else(|_| "state lock poisoned".into());
    if !error.is_empty() && job.stop_reason.load(Ordering::SeqCst) == STOP_FAILURE {
        return Err(error);
    }
    Ok(false)
}

fn reset_stream_for_retry(job: &Arc<Live>, index: usize, total: &mut u64) -> Result<Chunk, String> {
    let _file_guard = job.file_lock.lock().map_err(|e| e.to_string())?;
    File::create(job.directory.join("payload.part"))
        .and_then(|file| file.sync_all())
        .map_err(|e| format!("reset partial file: {e}"))?;
    let mut data = job.data.lock().map_err(|e| e.to_string())?;
    data.chunks = make_chunks(data.total, 1);
    data.downloaded = 0;
    data.stream_eof = false;
    data.speed = 0.0;
    data.stalled = false;
    data.speed_tracker.reset();
    data.error.clear();
    *total = data.total;
    let chunk = data.chunks.get(index).cloned().ok_or("chunk disappeared")?;
    drop(data);
    drop(_file_guard);
    save(job)?;
    Ok(chunk)
}

fn worker_loop(
    job: Arc<Live>,
    queue: Arc<Mutex<VecDeque<usize>>>,
    client: Arc<Client>,
    cancellation: tokio::sync::watch::Receiver<bool>,
) {
    loop {
        if job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
            return;
        }
        let ix = loop {
            if job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
                return;
            }
            if let Some(ix) = take_work(&job, &queue) {
                break ix;
            }
            let queued = queue.lock().map(|q| !q.is_empty()).unwrap_or(false);
            let active = job
                .active
                .lock()
                .map(|v| v.iter().any(|x| *x))
                .unwrap_or(false);
            if !queued && !active {
                return;
            }
            thread::sleep(Duration::from_millis(20));
        };
        let (url, chunk, mut total, ranges, validators) = match job.data.lock() {
            Ok(data) if ix < data.chunks.len() => (
                data.url.clone(),
                data.chunks[ix].clone(),
                data.total,
                data.accepts_ranges,
                validators_for(&data),
            ),
            _ => return,
        };
        // Range stitching is safe only with pinned validators; otherwise the
        // single full-body stream is restarted from byte zero on transient retry.
        let range = ranges && total > 0 && validators.can_pin() && chunk.end >= chunk.start;
        let mut chunk = chunk;
        let mut attempt = 0usize;
        let result = loop {
            if *cancellation.borrow() || job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
                break Err("__stopped__".into());
            }
            let result = runtime().block_on(download_chunk(
                &job,
                &client,
                &url,
                ix,
                chunk.clone(),
                range,
                total,
                &validators,
                cancellation.clone(),
            ));
            attempt += 1;
            let retryable = result.as_ref().is_err_and(|error| {
                is_transient_error(error) && job.stop_reason.load(Ordering::SeqCst) == STOP_NONE
            });
            if !retryable || attempt >= MAX_TRANSIENT_ATTEMPTS {
                break result;
            }
            if range {
                // Reload from persisted state so a tail stolen by another
                // worker during the timeout/stall is respected.
                chunk = match job.data.lock() {
                    Ok(data) if ix < data.chunks.len() => data.chunks[ix].clone(),
                    _ => break Err("Transfer state became unavailable during retry".into()),
                };
            } else if chunk.current > chunk.start {
                // A fresh 200 response starts at byte 0; discard partial bytes
                // before retrying a non-range stream to avoid corrupting output.
                match reset_stream_for_retry(&job, ix, &mut total) {
                    Ok(reset_chunk) => chunk = reset_chunk,
                    Err(error) => break Err(error),
                }
            }
            if let Err(stopped) = runtime().block_on(sleep_backoff(cancellation.clone(), attempt)) {
                break Err(stopped);
            }
        };
        if let Err(error) = result {
            if error == "__stopped__" {
                return;
            }
            let winning = if error == "__range_rejected__" {
                claim_stop_reason(&job, STOP_RANGE_REJECTED)
            } else {
                claim_stop_reason(&job, STOP_FAILURE)
            };
            if error != "__range_rejected__" {
                // Range rejection stops other workers via `stop_reason` alone,
                // keeping the live watch token stable across fallback.
                if let Ok(sender) = job.cancellation.lock() {
                    if let Some(sender) = sender.as_ref() {
                        let _ = sender.send(true);
                    }
                }
            }
            if let Ok(mut data) = job.data.lock() {
                if error == "__range_rejected__" {
                    if winning == STOP_RANGE_REJECTED {
                        data.error = error;
                    }
                } else if winning == STOP_FAILURE {
                    data.status = "failed".into();
                    data.error = describe_network_error(&error);
                    data.speed = 0.0;
                    data.stalled = false;
                    data.speed_tracker.reset();
                }
            }
            let _ = save(&job);
            return;
        }
        if let Ok(mut active) = job.active.lock() {
            if ix < active.len() {
                active[ix] = false;
            }
        }
    }
}

fn apply_validator_headers(
    mut request: reqwest::RequestBuilder,
    validators: &Validators,
) -> reqwest::RequestBuilder {
    if let Some(etag) = validators
        .etag
        .as_deref()
        .filter(|v| !v.trim_start().starts_with("W/"))
    {
        request = request.header(IF_MATCH, etag);
    } else if let Some(last_modified) = validators.last_modified.as_deref() {
        request = request.header(IF_UNMODIFIED_SINCE, last_modified);
    }
    request
}

fn response_changed(response: &reqwest::Response, expected: &Validators) -> bool {
    let actual = Validators::from_headers(response.headers());
    (expected.etag.is_some() && actual.etag.is_some() && expected.etag != actual.etag)
        || (expected.last_modified.is_some()
            && actual.last_modified.is_some()
            && expected.last_modified != actual.last_modified)
}

fn describe_network_error(error: &str) -> String {
    let error = error.strip_prefix("retryable:").unwrap_or(error);
    if error == "timeout:body-idle" {
        format!(
            "The connection went quiet for {} seconds. Check the network and try again.",
            BODY_IDLE_TIMEOUT.as_secs().max(1)
        )
    } else if error.starts_with("timeout:") {
        "Connection timed out. Check the network and try again.".into()
    } else if error.starts_with("dns:") {
        "DNS lookup failed. Check the URL and network connection.".into()
    } else if error.starts_with("tls:") {
        "TLS/certificate negotiation failed for this HTTPS resource.".into()
    } else if error.starts_with("connect:") {
        "Could not connect to the download server.".into()
    } else if error.starts_with("network:") {
        "The network connection failed while transferring data.".into()
    } else if error == "__resource_changed__" {
        "The remote resource changed during transfer. Resume was stopped to avoid mixing versions."
            .into()
    } else {
        error.to_owned()
    }
}

#[allow(clippy::too_many_arguments)]
async fn download_chunk(
    job: &Arc<Live>,
    client: &Client,
    url: &str,
    index: usize,
    mut chunk: Chunk,
    range: bool,
    total: u64,
    validators: &Validators,
    mut cancellation: tokio::sync::watch::Receiver<bool>,
) -> Result<(), String> {
    let requested_start = chunk.current;
    let requested_end = chunk.end;
    let mut request = client.get(url);
    if range {
        request = request.header(RANGE, format!("bytes={requested_start}-{requested_end}"));
    }
    let send = apply_validator_headers(request, validators).send();
    let mut response = tokio::select! {
        biased;
        _ = cancellation.changed() => return Err("__stopped__".into()),
        result = send => result.map_err(map_request_error)?,
    };
    ensure_https_response(&response)?;
    // Tail split eligibility is tied to this worker's lifetime: any timeout,
    // transport error or cancellation restores `can_split[index]` on drop.
    let _split_guard = range.then(|| SplitGuard::acquire(&job.can_split, index));
    if response.status().as_u16() == 412 || response_changed(&response, validators) {
        return Err("__resource_changed__".into());
    }
    if range && response.status().as_u16() == 200 {
        return Err("__range_rejected__".into());
    }
    if !response.status().is_success() {
        return Err(error_for_status(response.status()));
    }
    reject_webpage(response.url(), response.headers(), None)?;
    reject_unsupported_manifest(response.headers(), None)?;
    let mut initial_body_chunk = None;
    if !is_explicit_html_download(response.url(), response.headers())
        && should_sniff_html(response.headers())
    {
        initial_body_chunk =
            next_body_chunk(&mut response, &mut cancellation, body_idle_timeout()).await?;
        if initial_body_chunk
            .as_deref()
            .is_some_and(body_looks_like_html)
        {
            return Err("The URL returned an HTML webpage, not a direct downloadable resource. Use a direct file URL or a supported source resolver.".into());
        }
    }
    if range {
        if response.status().as_u16() != 206 {
            return Err("__range_rejected__".into());
        }
        let content_range = response
            .headers()
            .get(CONTENT_RANGE)
            .and_then(|v| v.to_str().ok())
            .and_then(parse_content_range);
        if content_range != Some((requested_start, requested_end, total)) {
            return Err(format!(
                "Invalid Content-Range for bytes {requested_start}-{requested_end}"
            ));
        }
        let expected_length = requested_end - requested_start + 1;
        if header_len(response.headers()).is_some_and(|length| length != expected_length) {
            return Err("Partial response length does not match Content-Range".into());
        }
    } else {
        if response.status().as_u16() != 200 {
            return Err(format!(
                "Unexpected HTTP {} for full transfer",
                response.status().as_u16()
            ));
        }
        if total > 0 && header_len(response.headers()).is_some_and(|length| length != total) {
            return Err("Remote resource size changed during transfer".into());
        }
    }
    let mut total = total;
    if !range && total == 0 {
        if let Some(length) = header_len(response.headers()).filter(|length| *length > 0) {
            total = length;
            let mut data = job.data.lock().map_err(|e| e.to_string())?;
            data.total = length;
            if let Some(current) = data.chunks.get_mut(index) {
                current.end = length - 1;
            }
            data.stream_eof = false;
        }
    }

    let path = job.directory.join("payload.part");
    let mut file = OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(false)
        .open(path)
        .map_err(|e| format!("open partial file: {e}"))?;
    let mut since_checkpoint = 0u64;
    let checkpoint_interval = if total > 0 {
        (chunk.end.saturating_sub(chunk.start).saturating_add(1) / 4).clamp(1, 1024 * 1024)
    } else {
        1024 * 1024
    };

    loop {
        if job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
            break;
        }
        let (start_byte, end_byte, checkpoints) = {
            let data = job.data.lock().map_err(|e| e.to_string())?;
            let current = data.chunks.get(index).ok_or("chunk disappeared")?;
            (current.start, current.end, current.checkpoints)
        };
        chunk.start = start_byte;
        chunk.end = end_byte;
        chunk.checkpoints = checkpoints;
        if range && chunk.current > chunk.end {
            break;
        }

        let remaining = if range || total > 0 {
            let end = if range { chunk.end } else { total - 1 };
            if chunk.current > end {
                0
            } else {
                end - chunk.current + 1
            }
        } else {
            u64::MAX
        };
        if total > 0 && !range && remaining == 0 {
            // Probe one byte past the advertised end: extra payload is a bad
            // response, not a completed download.
            let extra =
                next_body_chunk(&mut response, &mut cancellation, body_idle_timeout()).await?;
            if extra.is_some() {
                return Err("Response exceeded the advertised file size".into());
            }
            break;
        }
        let bytes = match initial_body_chunk.take() {
            Some(bytes) => Some(bytes),
            None => next_body_chunk(&mut response, &mut cancellation, body_idle_timeout()).await?,
        };
        if *cancellation.borrow() || job.stop_reason.load(Ordering::SeqCst) != STOP_NONE {
            return Err("__stopped__".into());
        }
        let Some(bytes) = bytes else {
            if total > 0 && chunk.current <= if range { chunk.end } else { total - 1 } {
                return Err("Response ended before all expected bytes were received".into());
            }
            if !range {
                if let Ok(mut data) = job.data.lock() {
                    data.stream_eof = true;
                }
            }
            break;
        };
        let count = bytes.len();
        if remaining != u64::MAX && count as u64 > remaining {
            return Err("Response exceeded the requested byte interval".into());
        }
        let file_guard = job.file_lock.lock().map_err(|e| e.to_string())?;
        file.seek(SeekFrom::Start(chunk.current))
            .map_err(|e| e.to_string())?;
        file.write_all(&bytes)
            .map_err(|e| format!("write partial file: {e}"))?;
        chunk.current = chunk
            .current
            .checked_add(count as u64)
            .ok_or("byte position overflow")?;
        if total == 0 {
            chunk.end = chunk.current.saturating_sub(1);
        }
        since_checkpoint = since_checkpoint.saturating_add(count as u64);
        let span = chunk.end.saturating_sub(chunk.start).saturating_add(1);
        let done = chunk.current.saturating_sub(chunk.start);
        if total > 0 {
            for q in 1..=4 {
                if (done as u128) * 4 >= (span as u128) * q as u128 {
                    chunk.checkpoints[q - 1] = true;
                }
            }
        }
        {
            let mut data = job.data.lock().map_err(|e| e.to_string())?;
            data.chunks[index] = chunk.clone();
            data.downloaded = data
                .chunks
                .iter()
                .map(|c| c.current.saturating_sub(c.start))
                .sum();
            // Pass-local rate over a recent window; never lifetime bytes.
            record_speed(&mut data, count as u64, Instant::now());
        }
        if since_checkpoint >= checkpoint_interval {
            file.sync_data()
                .map_err(|e| format!("sync partial file: {e}"))?;
            save(job)?;
            since_checkpoint = 0;
        }
        drop(file_guard);
    }
    {
        let _file_guard = job.file_lock.lock().map_err(|e| e.to_string())?;
        file.sync_data()
            .map_err(|e| format!("sync partial file: {e}"))?;
    }
    let final_end = job
        .data
        .lock()
        .map_err(|e| e.to_string())?
        .chunks
        .get(index)
        .map(|c| c.end)
        .unwrap_or(chunk.end);
    if range && job.stop_reason.load(Ordering::SeqCst) == STOP_NONE && chunk.current <= final_end {
        return Err("Response ended before the requested byte range completed".into());
    }
    Ok(())
}

async fn next_body_chunk(
    response: &mut reqwest::Response,
    cancellation: &mut tokio::sync::watch::Receiver<bool>,
    idle_timeout: Duration,
) -> Result<Option<Vec<u8>>, String> {
    if *cancellation.borrow() {
        return Err("__stopped__".into());
    }
    tokio::select! {
        biased;
        _ = cancellation.changed() => Err("__stopped__".into()),
        result = tokio::time::timeout(idle_timeout, response.chunk()) => match result {
            Ok(Ok(chunk)) => Ok(chunk.map(|bytes| bytes.to_vec())),
            Ok(Err(error)) => Err(map_request_error(error)),
            Err(_) => Err("timeout:body-idle".into()),
        },
    }
}

fn map_request_error(error: reqwest::Error) -> String {
    if error.is_timeout() {
        return "timeout:".into();
    }
    let detail = error.to_string().to_ascii_lowercase();
    if detail.contains("dns")
        || detail.contains("resolve")
        || detail.contains("no such host")
        || detail.contains("name or service not known")
    {
        "dns:".into()
    } else if detail.contains("tls") || detail.contains("ssl") || detail.contains("certificate") {
        "tls:".into()
    } else if error.is_connect() {
        "connect:".into()
    } else {
        "network:".into()
    }
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_start<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    id: JString<'a>,
) -> jni::sys::jstring {
    let s = jstr(&mut e, id);
    if let Some(j) = get(&s) {
        let x = j.clone();
        schedule_run(x, false);
        out(&mut e, "ok".into())
    } else {
        out(&mut e, "missing".into())
    }
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_pause<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    id: JString<'a>,
) -> jni::sys::jstring {
    let s = jstr(&mut e, id);
    if let Some(j) = get(&s) {
        request_stop(&j, STOP_PAUSE);
    }
    out(&mut e, "ok".into())
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_resume<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    id: JString<'a>,
) -> jni::sys::jstring {
    let s = jstr(&mut e, id);
    if let Some(j) = get(&s) {
        let x = j.clone();
        schedule_run(x, true);
        out(&mut e, "ok".into())
    } else {
        out(&mut e, "missing".into())
    }
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_cancel<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    id: JString<'a>,
) -> jni::sys::jstring {
    let s = jstr(&mut e, id);
    if let Some(j) = get(&s) {
        request_stop(&j, STOP_CANCEL);
    }
    out(&mut e, "ok".into())
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_list<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
) -> jni::sys::jstring {
    let a = jobs()
        .lock()
        .map(|m| {
            m.values()
                .filter_map(|j| {
                    let mut d = j.data.lock().ok()?.clone();
                    if d.status == "downloading" {
                        sample_speed(&mut d, Instant::now());
                    } else {
                        d.speed = 0.0;
                        d.stalled = false;
                    }
                    Some(d)
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    out(&mut e, json(a))
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_shutdown<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
) -> jni::sys::jstring {
    let active = jobs()
        .lock()
        .map(|map| map.values().cloned().collect::<Vec<_>>())
        .unwrap_or_default();
    for job in active {
        request_stop(&job, STOP_SHUTDOWN);
    }
    out(&mut e, "ok".into())
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_clearFinished<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
) -> jni::sys::jstring {
    if let Ok(mut m) = jobs().lock() {
        let ids = m
            .iter()
            .filter_map(|(id, j)| {
                let running = j.control.lock().ok()?.running;
                if running {
                    return None;
                }
                j.data
                    .lock()
                    .ok()
                    .filter(|d| {
                        d.status == "completed" || d.status == "failed" || d.status == "cancelled"
                    })
                    .map(|_| id.clone())
            })
            .collect::<Vec<_>>();
        for id in ids {
            if let Some(job) = m.remove(&id) {
                let _ = fs::remove_dir_all(&job.directory);
            }
        }
    }
    out(&mut e, "ok".into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::{TcpListener, TcpStream};

    fn serve(response: &'static [u8]) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let _ = read_request(&mut stream);
                let _ = stream.write_all(response);
                let _ = stream.flush();
            }
        });
        format!("http://{address}/file")
    }

    fn serve_probe_responses(head: &'static [u8], get: &'static [u8], path: &str) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        thread::spawn(move || {
            for response in [head, get] {
                if let Ok((mut stream, _)) = listener.accept() {
                    let _ = read_request(&mut stream);
                    let _ = stream.write_all(response);
                    let _ = stream.flush();
                }
            }
        });
        format!("http://{address}{path}")
    }

    fn read_request(stream: &mut TcpStream) -> String {
        let mut bytes = Vec::new();
        let mut byte = [0u8; 1];
        while !bytes.ends_with(b"\r\n\r\n") && bytes.len() < 16 * 1024 {
            if stream.read(&mut byte).unwrap_or(0) == 0 {
                break;
            }
            bytes.push(byte[0]);
        }
        String::from_utf8_lossy(&bytes).into_owned()
    }

    fn test_live(directory: PathBuf, url: String, total: u64, ranges: bool) -> Arc<Live> {
        fs::create_dir_all(&directory).unwrap();
        Arc::new(Live {
            data: Mutex::new(Transfer {
                id: "test".into(),
                url,
                name: "test.bin".into(),
                total,
                accepts_ranges: ranges,
                downloaded: 0,
                speed: 0.0,
                status: "queued".into(),
                error: String::new(),
                chunks: make_chunks(total, 1),
                resumable: true,
                workers: 1,
                content_type: Some("application/octet-stream".into()),
                etag: Some("\"v1\"".into()),
                last_modified: None,
                stream_eof: false,
                stalled: false,
                speed_tracker: SpeedTracker::default(),
            }),
            directory,
            stop_reason: AtomicU8::new(STOP_NONE),
            control: Mutex::new(RunControl::default()),
            run_done: Condvar::new(),
            cancellation: Mutex::new(None),
            file_lock: Mutex::new(()),
            active: Mutex::new(Vec::new()),
            can_split: Mutex::new(Vec::new()),
        })
    }

    fn run_chunk(
        job: &Arc<Live>,
        client: &Client,
        url: &str,
        chunk: Chunk,
        range: bool,
        total: u64,
        validators: &Validators,
    ) -> Result<(), String> {
        let (_sender, receiver) = tokio::sync::watch::channel(false);
        runtime().block_on(download_chunk(
            job, client, url, 0, chunk, range, total, validators, receiver,
        ))
    }

    fn wait_until(mut condition: impl FnMut() -> bool) {
        let deadline = Instant::now() + Duration::from_secs(3);
        while Instant::now() < deadline {
            if condition() {
                return;
            }
            thread::sleep(Duration::from_millis(5));
        }
        assert!(condition(), "condition did not become true before timeout");
    }

    fn make_slow_server(
        listener: TcpListener,
        release: std::sync::mpsc::Receiver<()>,
        resumed: bool,
    ) -> thread::JoinHandle<()> {
        thread::spawn(move || {
            let (mut initial, _) = listener.accept().unwrap();
            let first_request = read_request(&mut initial);
            assert!(first_request
                .to_ascii_lowercase()
                .contains("range: bytes=0-11"));
            initial
                .write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-11/12\r\nContent-Length: 12\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nabc")
                .unwrap();
            initial.flush().unwrap();
            let _ = release.recv_timeout(Duration::from_secs(4));
            let _ = initial.write_all(b"defghijkl");
            drop(initial);
            if !resumed {
                return;
            }

            let (mut head, _) = listener.accept().unwrap();
            assert!(read_request(&mut head).starts_with("HEAD "));
            head.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 12\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n").unwrap();
            let (mut probe, _) = listener.accept().unwrap();
            let request = read_request(&mut probe);
            assert!(request.to_ascii_lowercase().contains("range: bytes=0-1023"));
            probe.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-11/12\r\nContent-Length: 12\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nabcdefghijkl").unwrap();
            let (mut resumed_request, _) = listener.accept().unwrap();
            let request = read_request(&mut resumed_request);
            assert!(request.to_ascii_lowercase().contains("range: bytes=3-11"));
            resumed_request.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 3-11/12\r\nContent-Length: 9\r\nETag: \"v1\"\r\nConnection: close\r\n\r\ndefghijkl").unwrap();
        })
    }

    #[test]
    fn content_range_parser_rejects_malformed_and_unsatisfied_ranges() {
        assert_eq!(parse_content_range("bytes 3-7/12"), Some((3, 7, 12)));
        assert_eq!(parse_content_range("bytes 0-0/1"), Some((0, 0, 1)));
        assert_eq!(parse_content_range("bytes 7-3/12"), None);
        assert_eq!(parse_content_range("bytes 0-12/12"), None);
        assert_eq!(parse_content_range("bytes */12"), None);
        assert_eq!(parse_content_range("items 0-1/2"), None);
    }

    #[test]
    fn transport_errors_keep_timeout_and_network_failure_distinct() {
        assert_eq!(
            describe_network_error("timeout:operation timed out"),
            "Connection timed out. Check the network and try again."
        );
        assert_eq!(
            describe_network_error("network:connection reset"),
            "The network connection failed while transferring data."
        );
        assert!(describe_network_error("dns:").starts_with("DNS lookup failed"));
        assert!(describe_network_error("tls:").starts_with("TLS/certificate"));
    }

    #[test]
    fn http_errors_are_actionable_without_echoing_request_urls() {
        assert!(
            error_for_status(reqwest::StatusCode::UNAUTHORIZED).contains("Authentication required")
        );
        assert!(error_for_status(reqwest::StatusCode::FORBIDDEN).contains("Access forbidden"));
        assert!(error_for_status(reqwest::StatusCode::NOT_FOUND).contains("not found or expired"));
        assert!(error_for_status(reqwest::StatusCode::SERVICE_UNAVAILABLE)
            .contains("server is unavailable"));
    }

    #[test]
    fn probe_distinguishes_invalid_urls_and_unsupported_protocols() {
        let client = build_http_test_client(Duration::from_secs(2)).unwrap();
        let invalid = runtime()
            .block_on(probe_with(&client, "not a URL"))
            .unwrap_err();
        let unsupported = runtime()
            .block_on(probe_with(&client, "ftp://example.test/file"))
            .unwrap_err();
        assert!(invalid.contains("Invalid URL"));
        assert!(unsupported.contains("Unsupported URL protocol"));
    }

    #[test]
    fn chunk_layout_is_contiguous_and_covers_total_exactly() {
        for total in [1, 2, 7, 101, u32::MAX as u64 + 5] {
            let chunks = make_chunks(total, 8);
            assert_eq!(chunks.first().unwrap().start, 0);
            assert_eq!(chunks.last().unwrap().end, total - 1);
            for pair in chunks.windows(2) {
                assert_eq!(pair[0].end + 1, pair[1].start);
            }
            assert!(chunks.len() <= 8);
        }
    }

    #[test]
    fn dynamic_tail_split_keeps_byte_intervals_disjoint_and_complete() {
        let total = 128 * 1024 * 1024;
        let job = test_live(
            std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4())),
            "http://localhost/file".into(),
            total,
            true,
        );
        {
            let mut data = job.data.lock().unwrap();
            data.workers = 4;
        }
        *job.active.lock().unwrap() = vec![true];
        *job.can_split.lock().unwrap() = vec![true];
        let work = Mutex::new(VecDeque::new());

        assert_eq!(take_work(&job, &work), Some(1));
        let data = job.data.lock().unwrap();
        let mut chunks = data.chunks.iter().collect::<Vec<_>>();
        chunks.sort_by_key(|chunk| chunk.start);
        assert_eq!(chunks.len(), 2);
        assert_eq!(chunks[0].start, 0);
        assert_eq!(chunks[0].end + 1, chunks[1].start);
        assert_eq!(chunks[1].end, total - 1);
        assert_eq!(
            chunks
                .iter()
                .map(|chunk| chunk.end - chunk.start + 1)
                .sum::<u64>(),
            total
        );
        assert_eq!(job.active.lock().unwrap().len(), 2);
        assert_eq!(job.can_split.lock().unwrap().len(), 2);
        drop(data);
        let _ = fs::remove_dir_all(job.directory.as_path());
    }

    #[test]
    fn probe_falls_back_when_head_is_unsupported_and_validates_range() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        thread::spawn(move || {
            for (status, headers, body) in [
                ("405 Method Not Allowed", "", ""),
                ("206 Partial Content", "Content-Range: bytes 0-3/4\r\nContent-Length: 4\r\nAccept-Ranges: bytes\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment; filename*=UTF-8''sample%20file.bin\r\nETag: \"v1\"\r\n", "test"),
            ] {
                let (mut stream, _) = listener.accept().unwrap();
                let request = read_request(&mut stream);
                if request.starts_with("GET ") { assert!(request.to_ascii_lowercase().contains("range: bytes=0-1023")); }
                write!(stream, "HTTP/1.1 {status}\r\n{headers}Connection: close\r\n\r\n{body}").unwrap();
            }
        });
        let url = format!("http://{address}/file");
        let info = runtime()
            .block_on(probe_with(
                &build_http_test_client(Duration::from_secs(2)).unwrap(),
                &url,
            ))
            .unwrap();
        assert_eq!(info.total, 4);
        assert!(info.accepts_ranges);
        assert_eq!(info.validators.etag.as_deref(), Some("\"v1\""));
        assert_eq!(
            info.content_type.as_deref(),
            Some("application/octet-stream")
        );
        assert_eq!(info.filename.as_deref(), Some("sample file.bin"));
        assert_eq!(info.final_url, url);
    }

    #[test]
    fn probe_follows_redirects_for_head_and_range_requests() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        thread::spawn(move || {
            for _ in 0..4 {
                let (mut stream, _) = listener.accept().unwrap();
                let request = read_request(&mut stream);
                let target =
                    request.starts_with("HEAD /target") || request.starts_with("GET /target");
                if !target {
                    stream.write_all(b"HTTP/1.1 302 Found\r\nLocation: /target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
                } else if request.starts_with("HEAD ") {
                    stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n").unwrap();
                } else {
                    stream.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-3/4\r\nContent-Length: 4\r\nETag: \"v1\"\r\nConnection: close\r\n\r\ntest").unwrap();
                }
            }
        });
        let url = format!("http://{address}/redirect");
        let info = runtime().block_on(probe(&url)).unwrap();
        assert_eq!(info.total, 4);
        assert!(info.accepts_ranges);
    }

    #[test]
    fn probe_rejects_html_200_as_a_webpage() {
        let url = serve_probe_responses(
            b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
            b"HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: 38\r\nConnection: close\r\n\r\n<!doctype html><html><body>watch</body>",
            "/watch?v=example",
        );
        let error = runtime().block_on(probe(&url)).unwrap_err();
        assert!(error.contains("HTML webpage"));
    }

    #[test]
    fn probe_rejects_unknown_length_html_by_inspecting_a_small_prefix() {
        let url = serve_probe_responses(
            b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
            b"HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n<html><body>page without metadata</body>",
            "/watch",
        );
        let error = runtime().block_on(probe(&url)).unwrap_err();
        assert!(error.contains("HTML webpage"));
    }

    #[test]
    fn probe_accepts_direct_binary_200_when_range_is_ignored() {
        let url = serve_probe_responses(
            b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
            b"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: 4\r\nContent-Disposition: attachment; filename=payload.bin\r\nConnection: close\r\n\r\ntest",
            "/download?id=4",
        );
        let info = runtime().block_on(probe(&url)).unwrap();
        assert_eq!(info.total, 4);
        assert!(!info.accepts_ranges);
        assert_eq!(info.filename.as_deref(), Some("payload.bin"));
    }

    #[test]
    fn probe_accepts_unknown_length_binary_stream() {
        let url = serve_probe_responses(
            b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
            b"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n4\r\n\0abc\r\n0\r\n\r\n",
            "/opaque",
        );
        let info = runtime().block_on(probe(&url)).unwrap();
        assert_eq!(info.total, 0);
        assert!(!info.accepts_ranges);
    }

    #[test]
    fn probe_preserves_an_explicit_html_file_download() {
        let url = serve_probe_responses(
            b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
            b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 4\r\nConnection: close\r\n\r\ntest",
            "/document.html",
        );
        let info = runtime().block_on(probe(&url)).unwrap();
        assert_eq!(info.total, 4);
    }

    #[test]
    fn probe_preserves_text_plain_file_even_if_text_starts_with_html() {
        let body = b"<html>this is text content, not a webpage response</html>";
        let response = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            body.len(),
            String::from_utf8_lossy(body)
        );
        let response: &'static [u8] = Box::leak(response.into_bytes().into_boxed_slice());
        let url = serve_probe_responses(
            b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
            response,
            "/notes.txt",
        );
        let info = runtime().block_on(probe(&url)).unwrap();
        assert_eq!(info.content_type.as_deref(), Some("text/plain"));
    }

    #[test]
    fn text_plain_download_is_written_even_when_payload_looks_like_html() {
        let body = b"<html>still plain text</html>";
        let url = serve(b"HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 29\r\nConnection: close\r\n\r\n<html>still plain text</html>");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url.clone(), 0, false);
        job.data.lock().unwrap().status = "downloading".into();
        run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(0, 1).remove(0),
            false,
            0,
            &Validators::default(),
        )
        .unwrap();
        finish_transfer(&job);
        assert_eq!(job.data.lock().unwrap().status, "completed");
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), body);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn probe_rejects_unsupported_hls_and_dash_manifests() {
        for content_type in ["application/vnd.apple.mpegurl", "application/dash+xml"] {
            let response = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: {content_type}\r\nContent-Length: 8\r\nConnection: close\r\n\r\n#EXTM3U"
            );
            let response: &'static [u8] = Box::leak(response.into_bytes().into_boxed_slice());
            let url = serve_probe_responses(
                b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n",
                response,
                "/stream",
            );
            let error = runtime().block_on(probe(&url)).unwrap_err();
            assert!(error.contains("streaming manifest"));
        }
    }

    #[test]
    fn transfer_rejects_html_even_if_resource_probe_was_bypassed() {
        let url = serve(b"HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n24\r\n<html>not the requested media</html>\r\n0\r\n\r\n");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url.clone(), 0, false);
        let error = run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(0, 1).remove(0),
            false,
            0,
            &Validators::default(),
        )
        .unwrap_err();
        assert!(error.contains("HTML webpage"));
        assert!(!directory.join("payload.part").exists());
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn invalid_partial_response_is_rejected_without_writing_payload() {
        let url = serve(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 1-3/4\r\nContent-Length: 3\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nbcd");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url, 4, true);
        let url = job.data.lock().unwrap().url.clone();
        let result = run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(4, 1).remove(0),
            true,
            4,
            &Validators {
                etag: Some("\"v1\"".into()),
                last_modified: None,
            },
        );
        assert!(result.unwrap_err().contains("Invalid Content-Range"));
        assert!(!directory.join("payload.part").exists());
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn valid_partial_response_writes_only_the_requested_bytes() {
        let url = serve(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-3/4\r\nContent-Length: 4\r\nETag: \"v1\"\r\nConnection: close\r\n\r\ntest");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url, 4, true);
        let url = job.data.lock().unwrap().url.clone();
        run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(4, 1).remove(0),
            true,
            4,
            &Validators {
                etag: Some("\"v1\"".into()),
                last_modified: None,
            },
        )
        .unwrap();
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), b"test");
        assert_eq!(job.data.lock().unwrap().downloaded, 4);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn parallel_ranges_assemble_the_exact_resource_bytes() {
        let source = (0..=255).cycle().take(16 * 1024).collect::<Vec<u8>>();
        let expected = source.clone();
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let mut requests = Vec::new();
            for _ in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let request = read_request(&mut stream);
                let range = request
                    .lines()
                    .find_map(|line| {
                        line.to_ascii_lowercase()
                            .strip_prefix("range: bytes=")
                            .map(str::to_owned)
                    })
                    .unwrap();
                let (start, end) = range.split_once('-').unwrap();
                requests.push((
                    stream,
                    start.trim().parse::<usize>().unwrap(),
                    end.trim().parse::<usize>().unwrap(),
                ));
            }
            for (mut stream, start, end) in requests {
                let body = &expected[start..=end];
                write!(
                    stream,
                    "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes {start}-{end}/{}\r\nContent-Length: {}\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n",
                    expected.len(),
                    body.len()
                )
                .unwrap();
                stream.write_all(body).unwrap();
            }
        });

        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(
            directory.clone(),
            format!("http://{address}/file"),
            source.len() as u64,
            true,
        );
        {
            let mut data = job.data.lock().unwrap();
            data.workers = 2;
            data.chunks = make_chunks(data.total, 2);
        }
        schedule_run(job.clone(), false);
        wait_until(|| {
            !job.control.lock().unwrap().running && job.data.lock().unwrap().status == "completed"
        });
        server.join().unwrap();
        assert_eq!(job.data.lock().unwrap().downloaded, source.len() as u64);
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), source);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn rejected_range_falls_back_to_a_sequential_download() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            for (expected_range, response) in [
                (true, b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\nETag: \"v1\"\r\nConnection: close\r\n\r\ntest".as_slice()),
                (false, b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\nETag: \"v1\"\r\nConnection: close\r\n\r\ntest".as_slice()),
            ] {
                let (mut stream, _) = listener.accept().unwrap();
                let request = read_request(&mut stream);
                assert_eq!(request.to_ascii_lowercase().contains("range: bytes="), expected_range);
                stream.write_all(response).unwrap();
            }
        });
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), format!("http://{address}/file"), 4, true);
        {
            let mut data = job.data.lock().unwrap();
            data.etag = Some("\"v1\"".into());
            data.accepts_ranges = true;
        }
        schedule_run(job.clone(), false);
        wait_until(|| {
            !job.control.lock().unwrap().running && job.data.lock().unwrap().status == "completed"
        });
        server.join().unwrap();
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), b"test");
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn interrupted_pinned_range_retries_from_the_saved_offset() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            let (mut first, _) = listener.accept().unwrap();
            let first_request = read_request(&mut first);
            assert!(first_request
                .to_ascii_lowercase()
                .contains("range: bytes=0-7"));
            first.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-7/8\r\nContent-Length: 8\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nabcd").unwrap();
            drop(first);

            let (mut retry, _) = listener.accept().unwrap();
            let retry_request = read_request(&mut retry);
            assert!(retry_request
                .to_ascii_lowercase()
                .contains("range: bytes=4-7"));
            assert!(retry_request
                .to_ascii_lowercase()
                .contains("if-match: \"v1\""));
            retry.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 4-7/8\r\nContent-Length: 4\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nefgh").unwrap();
        });
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), format!("http://{address}/file"), 8, true);
        schedule_run(job.clone(), false);
        wait_until(|| {
            !job.control.lock().unwrap().running && job.data.lock().unwrap().status == "completed"
        });
        server.join().unwrap();
        assert_eq!(
            fs::read(directory.join("payload.part")).unwrap(),
            b"abcdefgh"
        );
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn changed_remote_validator_discards_old_partial_progress() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            for _ in 0..2 {
                let (mut stream, _) = listener.accept().unwrap();
                let request = read_request(&mut stream);
                if request.starts_with("HEAD ") {
                    stream.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 4\r\nETag: \"v2\"\r\nConnection: close\r\n\r\n").unwrap();
                } else {
                    stream.write_all(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-3/4\r\nContent-Length: 4\r\nETag: \"v2\"\r\nConnection: close\r\n\r\ntest").unwrap();
                }
            }
        });
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), format!("http://{address}/file"), 4, true);
        fs::write(directory.join("payload.part"), b"old!").unwrap();
        {
            let mut data = job.data.lock().unwrap();
            data.status = "paused".into();
            data.etag = Some("\"v1\"".into());
            data.chunks[0].current = 4;
            data.downloaded = 4;
        }
        let (_sender, receiver) = tokio::sync::watch::channel(false);
        runtime()
            .block_on(reconcile_remote(&job, receiver))
            .unwrap();
        server.join().unwrap();
        let data = job.data.lock().unwrap();
        assert_eq!(data.downloaded, 0);
        assert_eq!(
            data.error,
            "Remote resource changed or could not be validated; restarted from the beginning"
        );
        assert_eq!(data.etag.as_deref(), Some("\"v2\""));
        assert_eq!(
            fs::metadata(directory.join("payload.part")).unwrap().len(),
            0
        );
        drop(data);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn oversized_partial_response_is_rejected_before_writing() {
        let url = serve(b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-3/4\r\nContent-Length: 5\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nextra");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url, 4, true);
        let url = job.data.lock().unwrap().url.clone();
        let result = run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(4, 1).remove(0),
            true,
            4,
            &Validators::default(),
        );
        assert!(result.unwrap_err().contains("Partial response length"));
        assert!(!directory.join("payload.part").exists());
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn truncated_response_does_not_advance_to_completion() {
        let url = serve(
            b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nabc",
        );
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url, 5, false);
        let url = job.data.lock().unwrap().url.clone();
        let result = run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(5, 1).remove(0),
            false,
            5,
            &Validators::default(),
        );
        assert!(result.is_err());
        assert_eq!(job.data.lock().unwrap().downloaded, 3);
        assert_ne!(job.data.lock().unwrap().status, "completed");
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn recovery_rejects_checkpoint_past_partial_file_and_restarts() {
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&directory).unwrap();
        fs::write(directory.join("payload.part"), b"abc").unwrap();
        let mut transfer = Transfer {
            id: "test".into(),
            url: "http://localhost/file".into(),
            name: "test.bin".into(),
            total: 8,
            accepts_ranges: true,
            downloaded: 6,
            speed: 1.0,
            status: "downloading".into(),
            error: String::new(),
            chunks: vec![Chunk {
                start: 0,
                end: 7,
                current: 6,
                checkpoints: [true; 4],
            }],
            resumable: true,
            workers: 99,
            content_type: Some("application/octet-stream".into()),
            etag: Some("\"v1\"".into()),
            last_modified: None,
            stream_eof: false,
            stalled: false,
            speed_tracker: SpeedTracker::default(),
        };
        validate_saved_transfer(&mut transfer, &directory).unwrap();
        assert_eq!(transfer.status, "interrupted");
        assert_eq!(transfer.downloaded, 0);
        assert_eq!(transfer.workers, 8);
        assert_eq!(transfer.chunks[0].current, 0);
        assert_eq!(
            fs::metadata(directory.join("payload.part")).unwrap().len(),
            0
        );
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn checkpoint_file_round_trips_and_validates_saved_progress() {
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), "http://localhost/file".into(), 8, true);
        fs::write(directory.join("payload.part"), b"abcd").unwrap();
        {
            let mut data = job.data.lock().unwrap();
            data.status = "paused".into();
            data.chunks[0].current = 4;
            data.downloaded = 4;
        }
        save(&job).unwrap();

        let bytes = fs::read(directory.join("state.json")).unwrap();
        let mut recovered: Transfer = serde_json::from_slice(&bytes).unwrap();
        validate_saved_transfer(&mut recovered, &directory).unwrap();

        assert_eq!(recovered.status, "paused");
        assert_eq!(recovered.downloaded, 4);
        assert_eq!(recovered.chunks[0].current, 4);
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), b"abcd");
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn legacy_state_without_content_type_still_deserializes() {
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), "http://localhost/file".into(), 0, false);
        let mut value = serde_json::to_value(job.data.lock().unwrap().clone()).unwrap();
        value.as_object_mut().unwrap().remove("content_type");
        let recovered: Transfer = serde_json::from_value(value).unwrap();
        assert_eq!(recovered.content_type, None);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn recovery_preserves_completed_unknown_length_stream() {
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&directory).unwrap();
        fs::write(directory.join("payload.part"), b"unknown-length payload").unwrap();
        let mut transfer = Transfer {
            id: "unknown-complete".into(),
            url: "http://localhost/file".into(),
            name: "test.bin".into(),
            total: 0,
            accepts_ranges: false,
            downloaded: 22,
            speed: 0.0,
            status: "completed".into(),
            error: String::new(),
            chunks: vec![Chunk {
                start: 0,
                end: 0,
                current: 22,
                checkpoints: [false; 4],
            }],
            resumable: true,
            workers: 1,
            content_type: Some("application/octet-stream".into()),
            etag: None,
            last_modified: None,
            stream_eof: true,
            stalled: false,
            speed_tracker: SpeedTracker::default(),
        };

        validate_saved_transfer(&mut transfer, &directory).unwrap();

        assert_eq!(transfer.status, "completed");
        assert_eq!(transfer.downloaded, 22);
        assert_eq!(transfer.chunks[0].end, 21);
        assert_eq!(
            fs::read(directory.join("payload.part")).unwrap(),
            b"unknown-length payload"
        );
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn unknown_length_stream_completes_only_after_eof() {
        let url = serve(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n5\r\nhello\r\n0\r\n\r\n");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url, 0, false);
        let url = job.data.lock().unwrap().url.clone();
        run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(0, 1).remove(0),
            false,
            0,
            &Validators::default(),
        )
        .unwrap();
        let data = job.data.lock().unwrap();
        assert!(data.stream_eof);
        assert_eq!(data.downloaded, 5);
        assert_eq!(data.chunks[0].end, 4);
        assert_eq!(data.chunks[0].current, 5);
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), b"hello");
        drop(data);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn empty_successful_response_completes_as_an_empty_file() {
        let url = serve(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url.clone(), 0, false);
        job.data.lock().unwrap().status = "downloading".into();
        run_chunk(
            &job,
            &build_http_test_client(Duration::from_secs(2)).unwrap(),
            &url,
            make_chunks(0, 1).remove(0),
            false,
            0,
            &Validators::default(),
        )
        .unwrap();
        finish_transfer(&job);
        let data = job.data.lock().unwrap();
        assert_eq!(data.status, "completed");
        assert!(data.stream_eof);
        assert_eq!(
            fs::metadata(directory.join("payload.part")).unwrap().len(),
            0
        );
        drop(data);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn pause_during_slow_transfer_waits_for_workers_and_prevents_later_writes() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let server = make_slow_server(listener, release_rx, false);
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(
            directory.clone(),
            format!("http://{address}/file"),
            12,
            true,
        );
        schedule_run(job.clone(), false);
        wait_until(|| job.data.lock().unwrap().downloaded >= 3);

        request_stop(&job, STOP_PAUSE);
        assert_eq!(job.data.lock().unwrap().status, "paused");
        assert!(!job.control.lock().unwrap().running);
        let paused_bytes = fs::read(directory.join("payload.part")).unwrap();
        assert_eq!(paused_bytes, b"abc");
        release_tx.send(()).unwrap();
        server.join().unwrap();
        thread::sleep(Duration::from_millis(60));
        assert_eq!(
            fs::read(directory.join("payload.part")).unwrap(),
            paused_bytes
        );
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn cancel_during_slow_transfer_stops_workers_and_removes_partial_file() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let server = make_slow_server(listener, release_rx, false);
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(
            directory.clone(),
            format!("http://{address}/file"),
            12,
            true,
        );
        schedule_run(job.clone(), false);
        wait_until(|| job.data.lock().unwrap().downloaded >= 3);

        request_stop(&job, STOP_CANCEL);
        assert_eq!(job.data.lock().unwrap().status, "cancelled");
        assert!(!job.control.lock().unwrap().running);
        assert!(!directory.join("payload.part").exists());
        release_tx.send(()).unwrap();
        server.join().unwrap();
        thread::sleep(Duration::from_millis(60));
        assert!(!directory.join("payload.part").exists());
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn resumed_transfer_restarts_at_saved_offset_without_duplicate_bytes() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let (release_tx, release_rx) = std::sync::mpsc::channel();
        let server = make_slow_server(listener, release_rx, true);
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(
            directory.clone(),
            format!("http://{address}/file"),
            12,
            true,
        );
        schedule_run(job.clone(), false);
        wait_until(|| job.data.lock().unwrap().downloaded >= 3);
        request_stop(&job, STOP_PAUSE);
        assert_eq!(fs::read(directory.join("payload.part")).unwrap(), b"abc");

        schedule_run(job.clone(), true);
        release_tx.send(()).unwrap();
        wait_until(|| {
            !job.control.lock().unwrap().running && job.data.lock().unwrap().status == "completed"
        });
        server.join().unwrap();
        assert_eq!(
            fs::read(directory.join("payload.part")).unwrap(),
            b"abcdefghijkl"
        );
        assert_eq!(job.data.lock().unwrap().downloaded, 12);
        let _ = fs::remove_dir_all(directory);
    }

    // ---- M12: regression tests for stall, stop ownership, spawn failure and JNI surface ----

    fn serve_stalled_body() -> (String, thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let server = thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let _ = read_request(&mut stream);
                let _ = stream.write_all(
                    b"HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-11/12\r\n\
                      Content-Length: 12\r\nETag: \"v1\"\r\nConnection: close\r\n\r\nabc",
                );
                let _ = stream.flush();
                thread::sleep(Duration::from_secs(2));
            }
        });
        (format!("http://{address}/file"), server)
    }

    #[test]
    fn stalled_body_read_hits_idle_timeout_and_restores_split_eligibility() {
        let (url, server) = serve_stalled_body();
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(directory.clone(), url.clone(), 12, true);
        job.can_split.lock().unwrap().push(true);
        let client = build_http_test_client(Duration::from_secs(10)).unwrap();
        let validators = Validators {
            etag: Some("\"v1\"".into()),
            last_modified: None,
        };
        let started = Instant::now();
        let result = run_chunk(
            &job,
            &client,
            &url,
            make_chunks(12, 1)[0].clone(),
            true,
            12,
            &validators,
        );
        assert!(
            result.is_err(),
            "stalled body read must fail on idle timeout"
        );
        assert!(
            started.elapsed() < Duration::from_secs(2),
            "body idle timeout must fire well before the 24h client timeout"
        );
        assert!(
            job.can_split.lock().unwrap()[0],
            "SplitGuard must restore split eligibility after timeout"
        );
        server.join().unwrap();
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn stop_reason_single_owner_keeps_highest_priority_and_respects_resume() {
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(
            directory.clone(),
            "https://example.invalid/file".into(),
            0,
            false,
        );
        assert_eq!(claim_stop_reason(&job, STOP_FAILURE), STOP_FAILURE);
        assert_eq!(claim_stop_reason(&job, STOP_RANGE_REJECTED), STOP_FAILURE);
        assert_eq!(claim_stop_reason(&job, STOP_PAUSE), STOP_PAUSE);
        assert_eq!(claim_stop_reason(&job, STOP_CANCEL), STOP_CANCEL);
        assert_eq!(claim_stop_reason(&job, STOP_SHUTDOWN), STOP_CANCEL);
        assert!(
            !reset_stop_reason_for_run(&job, true),
            "CANCEL is never discarded"
        );
        job.stop_reason.store(STOP_PAUSE, Ordering::SeqCst);
        assert!(
            reset_stop_reason_for_run(&job, true),
            "explicit RESUME clears PAUSE"
        );
        assert_eq!(job.stop_reason.load(Ordering::SeqCst), STOP_NONE);
        job.stop_reason.store(STOP_PAUSE, Ordering::SeqCst);
        assert!(
            !reset_stop_reason_for_run(&job, false),
            "START preserves a pre-claimed PAUSE"
        );
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn spawn_failure_fails_job_and_releases_run_control() {
        let _ = ROOT.set(std::env::temp_dir().join(format!("xdm-root-{}", uuid::Uuid::new_v4())));
        let directory = std::env::temp_dir().join(format!("xdm-test-{}", uuid::Uuid::new_v4()));
        let job = test_live(
            directory.clone(),
            "http://127.0.0.1:1/file".into(),
            12,
            true,
        );
        {
            let mut control = job.control.lock().unwrap();
            control.running = true;
        }
        let (_sender, receiver) = tokio::sync::watch::channel(false);
        run_with_spawner(job.clone(), receiver, false, |_, _| {
            Err(std::io::Error::other("thread spawn failed"))
        });
        assert_eq!(job.data.lock().unwrap().status, "failed");
        assert!(job.data.lock().unwrap().error.contains("spawn failed"));
        assert!(!job.control.lock().unwrap().running);
        assert_eq!(job.stop_reason.load(Ordering::SeqCst), STOP_FAILURE);
        let _ = fs::remove_dir_all(directory);
    }

    #[test]
    fn all_kotlin_jni_exports_remain_present() {
        let source = include_str!("lib.rs");
        for symbol in [
            "Java_com_dm_app_NativeEngine_init",
            "Java_com_dm_app_NativeEngine_probe",
            "Java_com_dm_app_NativeEngine_create",
            "Java_com_dm_app_NativeEngine_start",
            "Java_com_dm_app_NativeEngine_pause",
            "Java_com_dm_app_NativeEngine_resume",
            "Java_com_dm_app_NativeEngine_cancel",
            "Java_com_dm_app_NativeEngine_list",
            "Java_com_dm_app_NativeEngine_shutdown",
            "Java_com_dm_app_NativeEngine_clearFinished",
        ] {
            assert!(source.contains(symbol), "missing JNI export {symbol}");
        }
    }
}
