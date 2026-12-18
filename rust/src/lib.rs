use jni::{
    objects::{JClass, JString},
    JNIEnv,
};
use reqwest::{
    blocking::Client,
    header::{ACCEPT_RANGES, CONTENT_LENGTH, CONTENT_RANGE, RANGE},
};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashMap, VecDeque},
    fs::{self, File, OpenOptions},
    io::{Read, Seek, SeekFrom, Write},
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex, OnceLock,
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
}
struct Live {
    data: Mutex<Transfer>,
    stopped: AtomicBool,
    running: AtomicBool,
    active: Mutex<Vec<bool>>,
    can_split: Mutex<Vec<bool>>,
}
static ROOT: OnceLock<PathBuf> = OnceLock::new();
static JOBS: OnceLock<Mutex<HashMap<String, Arc<Live>>>> = OnceLock::new();
fn jobs() -> &'static Mutex<HashMap<String, Arc<Live>>> {
    JOBS.get_or_init(|| Mutex::new(HashMap::new()))
}
fn root() -> PathBuf {
    ROOT.get()
        .cloned()
        .unwrap_or_else(|| std::env::temp_dir().join("dm-alpha"))
}
fn dir(id: &str) -> PathBuf {
    root().join(id)
}
fn save(job: &Live) {
    if let Ok(d) = job.data.lock() {
        let p = dir(&d.id);
        let _ = fs::create_dir_all(&p);
        if let Ok(b) = serde_json::to_vec(&*d) {
            let tmp = p.join("state.tmp");
            if fs::write(&tmp, b).is_ok() {
                let _ = fs::rename(tmp, p.join("state.json"));
            }
        }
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
fn probe(url: &str) -> Result<(u64, bool), String> {
    let c = Client::builder()
        .timeout(Duration::from_secs(30))
        .user_agent("XpressDownloadManager/0.1")
        .build()
        .map_err(|e| e.to_string())?;
    let mut r = c.head(url).send().map_err(|e| e.to_string())?;
    if r.status().as_u16() == 405 || r.status().as_u16() == 501 {
        r = c
            .get(url)
            .header(RANGE, "bytes=0-0")
            .send()
            .map_err(|e| e.to_string())?;
        if !r.status().is_success() {
            return Err(format!(
                "HTTP {} / endpoint refused or expired",
                r.status().as_u16()
            ));
        }
        let is_range = r.status().as_u16() == 206;
        let total = r
            .headers()
            .get(CONTENT_RANGE)
            .and_then(|v| v.to_str().ok())
            .and_then(|v| v.rsplit_once('/'))
            .and_then(|(_, n)| n.parse::<u64>().ok())
            .or_else(|| {
                if is_range {
                    None
                } else {
                    r.headers()
                        .get(CONTENT_LENGTH)
                        .and_then(|v| v.to_str().ok())
                        .and_then(|v| v.parse::<u64>().ok())
                }
            })
            .unwrap_or(0);
        return Ok((total, is_range));
    }
    if !r.status().is_success() {
        return Err(format!(
            "HTTP {} / endpoint refused or expired",
            r.status().as_u16()
        ));
    }
    let len = r
        .headers()
        .get(CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let ranges = r
        .headers()
        .get(ACCEPT_RANGES)
        .and_then(|v| v.to_str().ok())
        .map(|v| v.eq_ignore_ascii_case("bytes"))
        .unwrap_or(false);
    Ok((len, ranges))
}
#[no_mangle]
pub extern "system" fn Java_com_dm_app_NativeEngine_init<'a>(
    mut e: JNIEnv<'a>,
    _: JClass<'a>,
    path: JString<'a>,
) -> jni::sys::jstring {
    if ROOT.get().is_some() {
        return out(&mut e, "ok".into());
    }
    let p = jstr(&mut e, path);
    let _ = ROOT.set(PathBuf::from(p));
    let _ = fs::create_dir_all(root());
    if let Ok(entries) = fs::read_dir(root()) {
        for x in entries.flatten() {
            if let Ok(b) = fs::read(x.path().join("state.json")) {
                if let Ok(mut t) = serde_json::from_slice::<Transfer>(&b) {
                    if t.status == "downloading" {
                        t.status = "interrupted".into();
                    }
                    let live = Arc::new(Live {
                        data: Mutex::new(t.clone()),
                        stopped: AtomicBool::new(true),
                        running: AtomicBool::new(false),
                        active: Mutex::new(Vec::new()),
                        can_split: Mutex::new(Vec::new()),
                    });
                    if let Ok(mut m) = jobs().lock() {
                        m.insert(t.id, live.clone());
                    }
                    save(&live);
                }
            }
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
        match probe(&u) {
            Ok((size, ranges)) => json(serde_json::json!({"ok":true,"size":size,"ranges":ranges})),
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
    let result = probe(&u).map(|(size, ranges)| {
        let id = uuid::Uuid::new_v4().to_string();
        let total = size;
        let count = if size == 0 || !ranges {
            1
        } else {
            ((size / 8_388_608).max(1).min(8) as usize).min((workers.max(1) as usize) * 2)
        };
        let mut chunks = Vec::new();
        if total > 0 && ranges {
            for i in 0..count {
                let a = (total as u128 * i as u128 / count as u128) as u64;
                let b =
                    ((total as u128 * (i + 1) as u128 / count as u128) as u64).saturating_sub(1);
                chunks.push(Chunk {
                    start: a,
                    end: b,
                    current: a,
                    checkpoints: [false; 4],
                });
            }
        } else {
            chunks.push(Chunk {
                start: 0,
                end: total.saturating_sub(1),
                current: 0,
                checkpoints: [false; 4],
            });
        }
        let t = Transfer {
            id: id.clone(),
            url: u.clone(),
            name: if n.trim().is_empty() {
                "download".into()
            } else {
                n.clone()
            },
            total,
            accepts_ranges: ranges,
            downloaded: 0,
            speed: 0.0,
            status: "queued".into(),
            error: String::new(),
            chunks,
            resumable: resumable != 0,
            workers: workers.clamp(1, 8) as usize,
        };
        let live = Arc::new(Live {
            data: Mutex::new(t),
            stopped: AtomicBool::new(true),
            running: AtomicBool::new(false),
            active: Mutex::new(Vec::new()),
            can_split: Mutex::new(Vec::new()),
        });
        if let Ok(mut m) = jobs().lock() {
            m.insert(id.clone(), live.clone());
        }
        let _ = fs::create_dir_all(dir(&id));
        save(&live);
        id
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
    let midpoint = d.chunks[ix].current + remaining / 2 - 1;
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

fn run(job: Arc<Live>) {
    if job
        .running
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }
    if let Ok(mut d) = job.data.lock() {
        d.status = "downloading".into();
        d.error.clear();
        if !d.resumable || !d.accepts_ranges || d.total == 0 {
            for c in &mut d.chunks {
                c.current = c.start;
                c.checkpoints = [false; 4];
            }
            d.downloaded = 0;
            let _ = File::create(dir(&d.id).join("payload.part"));
        }
    }
    job.stopped.store(false, Ordering::SeqCst);
    save(&job);
    let (workers, count) = job
        .data
        .lock()
        .map(|d| {
            (
                if d.accepts_ranges && d.total > 0 {
                    d.workers
                } else {
                    1
                },
                d.chunks.len(),
            )
        })
        .unwrap_or((1, 1));
    let _ = job.active.lock().map(|mut x| *x = vec![false; count]);
    let _ = job.can_split.lock().map(|mut x| *x = vec![false; count]);
    let queue = Arc::new(Mutex::new((0..count).collect::<VecDeque<_>>()));
    let start = Instant::now();
    let mut handles = Vec::new();
    for _ in 0..workers.min(count).max(1) {
        let j = job.clone();
        let q = queue.clone();
        handles.push(thread::spawn(move || loop {
            if j.stopped.load(Ordering::SeqCst) {
                break;
            }
            let ix = loop {
                if j.stopped.load(Ordering::SeqCst) {
                    return;
                }
                if let Some(ix) = take_work(&j, &q) {
                    break ix;
                }
                let queued = q.lock().map(|x| !x.is_empty()).unwrap_or(false);
                let active = j
                    .active
                    .lock()
                    .map(|x| x.iter().any(|v| *v))
                    .unwrap_or(false);
                if !queued && !active {
                    return;
                }
                thread::sleep(Duration::from_millis(40));
            };
            let (url, chunk, total, ranges) = match j.data.lock() {
                Ok(d) => {
                    if ix >= d.chunks.len() {
                        break;
                    }
                    (
                        d.url.clone(),
                        d.chunks[ix].clone(),
                        d.total,
                        d.accepts_ranges,
                    )
                }
                Err(_) => break,
            };
            if ranges && total > 0 && chunk.current > chunk.end {
                if let Ok(mut a) = j.active.lock() {
                    if ix < a.len() {
                        a[ix] = false;
                    }
                }
                continue;
            }
            let is_range = ranges && total > 0 && chunk.end >= chunk.start;
            let result = download_chunk(&j, &url, ix, chunk, is_range, total > 0);
            if let Ok(mut a) = j.active.lock() {
                if ix < a.len() {
                    a[ix] = false;
                }
            }
            if let Err(err) = result {
                if let Ok(mut d) = j.data.lock() {
                    d.status = "failed".into();
                    d.error = err;
                }
                j.stopped.store(true, Ordering::SeqCst);
                save(&j);
                break;
            }
        }));
    }
    for h in handles {
        let _ = h.join();
    }
    let fallback_to_stream = job
        .data
        .lock()
        .map(|d| d.error == "__range_rejected__")
        .unwrap_or(false);
    if fallback_to_stream {
        if let Ok(mut d) = job.data.lock() {
            let total = d.total;
            d.accepts_ranges = false;
            d.chunks = vec![Chunk {
                start: 0,
                end: total.saturating_sub(1),
                current: 0,
                checkpoints: [false; 4],
            }];
            d.downloaded = 0;
            d.error.clear();
            d.status = "queued".into();
            let _ = File::create(dir(&d.id).join("payload.part"));
        }
        job.stopped.store(true, Ordering::SeqCst);
        job.running.store(false, Ordering::SeqCst);
        run(job);
        return;
    }
    if let Ok(mut d) = job.data.lock() {
        if d.status == "downloading" {
            d.status = if d.total == 0 || d.downloaded >= d.total {
                "completed"
            } else {
                "paused"
            }
            .into();
        }
        if start.elapsed().as_secs_f64() > 0.0 && d.downloaded > 0 {
            d.speed = 0.75 * d.speed + 0.25 * (d.downloaded as f64 / start.elapsed().as_secs_f64());
        }
    }
    save(&job);
    job.running.store(false, Ordering::SeqCst);
}
fn download_chunk(
    job: &Arc<Live>,
    url: &str,
    index: usize,
    mut ch: Chunk,
    range: bool,
    known_total: bool,
) -> Result<(), String> {
    let client = Client::builder()
        .timeout(Duration::from_secs(60))
        .build()
        .map_err(|e| e.to_string())?;
    let mut req = client.get(url);
    if range {
        req = req.header(RANGE, format!("bytes={}-{}", ch.current, ch.end));
    }
    let mut response = req.send().map_err(|e| e.to_string())?;
    if range && matches!(response.status().as_u16(), 200 | 400 | 405 | 416 | 501) {
        return Err("__range_rejected__".into());
    }
    if !response.status().is_success() {
        return Err(format!(
            "HTTP {} / endpoint refused or expired",
            response.status().as_u16()
        ));
    }
    if range && response.status().as_u16() != 206 {
        return Err("__range_rejected__".into());
    }
    let path = dir(&job.data.lock().map_err(|_| "state lock".to_string())?.id).join("payload.part");
    let mut f = OpenOptions::new()
        .create(true)
        .write(true)
        .open(path)
        .map_err(|e| e.to_string())?;
    let mut buf = [0u8; 65536];
    let mut since = 0u64;
    let mut sample_bytes = 0u64;
    let mut sample_at = Instant::now();
    if range {
        if let Ok(mut split) = job.can_split.lock() {
            if index < split.len() {
                split[index] = true;
            }
        }
    }
    loop {
        if job.stopped.load(Ordering::SeqCst) {
            break;
        }
        let (start_byte, end_byte, checkpoints) = {
            let d = job.data.lock().map_err(|e| e.to_string())?;
            let c = d.chunks.get(index).ok_or("chunk disappeared")?;
            (c.start, c.end, c.checkpoints)
        };
        ch.start = start_byte;
        ch.end = end_byte;
        ch.checkpoints = checkpoints;
        if range && ch.current > ch.end {
            break;
        }
        if range {
            if let Ok(mut split) = job.can_split.lock() {
                if index < split.len() {
                    split[index] = false;
                }
            }
        }
        let read_len = if range {
            (ch.end.saturating_sub(ch.current).saturating_add(1) as usize).min(buf.len())
        } else {
            buf.len()
        };
        let n = response
            .read(&mut buf[..read_len])
            .map_err(|e| e.to_string())?;
        if n == 0 {
            if range {
                if let Ok(mut split) = job.can_split.lock() {
                    if index < split.len() {
                        split[index] = true;
                    }
                }
            }
            break;
        }
        f.seek(SeekFrom::Start(ch.current))
            .map_err(|e| e.to_string())?;
        f.write_all(&buf[..n]).map_err(|e| e.to_string())?;
        ch.current += n as u64;
        since += n as u64;
        sample_bytes += n as u64;
        let done = ch.current - ch.start;
        let span = ch.end.saturating_sub(ch.start).saturating_add(1);
        if known_total {
            for q in 1..=4 {
                if (done as u128) * 4 >= (span as u128) * q as u128 {
                    ch.checkpoints[q - 1] = true;
                }
            }
        }
        if let Ok(mut d) = job.data.lock() {
            d.chunks[index] = ch.clone();
            d.downloaded = d
                .chunks
                .iter()
                .map(|c| c.current.saturating_sub(c.start))
                .sum();
            let elapsed = sample_at.elapsed().as_secs_f64();
            if elapsed > 0.0 {
                let instant = sample_bytes as f64 / elapsed;
                d.speed = if d.speed == 0.0 {
                    instant
                } else {
                    0.75 * d.speed + 0.25 * instant
                };
            }
        }
        if range {
            if let Ok(mut split) = job.can_split.lock() {
                if index < split.len() {
                    split[index] = true;
                }
            }
        }
        if known_total && since >= (span / 4).max(1) {
            save(job);
            since = 0;
            sample_bytes = 0;
            sample_at = Instant::now();
        }
    }
    let final_end = job
        .data
        .lock()
        .ok()
        .and_then(|d| d.chunks.get(index).map(|c| c.end))
        .unwrap_or(ch.end);
    if range && !job.stopped.load(Ordering::SeqCst) && ch.current <= final_end {
        return Err("Response ended before the requested byte range completed".into());
    }
    Ok(())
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
        thread::spawn(move || run(x));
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
        j.stopped.store(true, Ordering::SeqCst);
        if let Ok(mut d) = j.data.lock() {
            d.status = "paused".into();
        }
        save(&j);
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
        thread::spawn(move || run(x));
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
        j.stopped.store(true, Ordering::SeqCst);
        if let Ok(mut d) = j.data.lock() {
            d.status = "cancelled".into();
        }
        save(&j);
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
                .filter_map(|j| j.data.lock().ok().map(|d| d.clone()))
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
    if let Ok(m) = jobs().lock() {
        for j in m.values() {
            j.stopped.store(true, Ordering::SeqCst);
            if let Ok(mut d) = j.data.lock() {
                if d.status == "downloading" {
                    d.status = "interrupted".into();
                }
            }
            save(j);
        }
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
            m.remove(&id);
            let _ = fs::remove_dir_all(dir(&id));
        }
    }
    out(&mut e, "ok".into())
}
