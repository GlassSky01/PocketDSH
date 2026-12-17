//! A SAF grant may have no usable OS path. Android enumerates the directory
//! and opens a stream for each accepted file. This module never opens a path.
use super::{format_line, regex, MAX_BYTES, OVERFLOW};
use grep_regex::RegexMatcher;
use grep_searcher::{sinks::Bytes, BinaryDetection, SearcherBuilder};
use ignore::{
    gitignore::{Gitignore, GitignoreBuilder},
    overrides::{Override, OverrideBuilder},
};
use jni::{
    objects::{JByteArray, JObject, JString, JValue},
    sys::{jboolean, jbyteArray, jint, jlong},
    JNIEnv,
};
use std::{
    collections::HashMap,
    io::{self, Read},
    path::Path,
    ptr,
    sync::{
        atomic::{AtomicI64, AtomicUsize, Ordering},
        Arc, Mutex, OnceLock,
    },
};

type Rules = HashMap<String, [Option<Gitignore>; 4]>;

struct Plan {
    regex: Option<RegexMatcher>,
    selection: Override,
    rules: Mutex<Rules>,
    bytes: AtomicUsize,
}

impl Plan {
    fn new(pattern: &str, include: &str, glob: bool) -> Result<Self, String> {
        let mut builder = OverrideBuilder::new("");
        let selection = if glob {
            pattern.strip_prefix("./").unwrap_or(pattern)
        } else {
            include
        };
        if !selection.is_empty() {
            builder.add(selection).map_err(|e| e.to_string())?;
        }
        Ok(Self {
            regex: if glob { None } else { Some(regex(pattern)?) },
            selection: builder.build().map_err(|e| e.to_string())?,
            rules: Mutex::new(HashMap::new()),
            bytes: AtomicUsize::new(0),
        })
    }

    fn ignore(&self, directory: &str, priority: usize, body: &str) -> Result<(), String> {
        if priority >= 4 {
            return Err("Invalid ignore file priority".into());
        }
        let mut b = GitignoreBuilder::new("");
        for line in body.lines() {
            b.add_line(None, line).map_err(|e| e.to_string())?;
        }
        self.rules
            .lock()
            .unwrap()
            .entry(directory.to_string())
            .or_default()[priority] = Some(b.build().map_err(|e| e.to_string())?);
        Ok(())
    }

    fn select(&self, dir: &str, relative: &str, names: &str) -> Vec<u8> {
        let rules = self.rules.lock().unwrap();
        let mut checks = vec![];
        // .rgignore > .ignore > .gitignore > info/exclude. The nearest
        // directory wins within a tier. All paths are relative to the grant.
        for priority in 0..4 {
            for ancestor in Path::new(dir).ancestors() {
                let k = ancestor.to_str().unwrap_or_default();
                if let Some(filter) = rules.get(k).and_then(|r| r[priority].as_ref()) {
                    checks.push((ancestor, filter));
                }
            }
        }
        names
            .lines()
            .map(|entry| {
                let is_dir = entry.ends_with('/');
                let name = entry.trim_end_matches('/');
                let filter_path = Path::new(relative).join(name);
                let result = self.selection.matched(filter_path, is_dir);
                if !result.is_none() {
                    return u8::from(result.is_whitelist());
                }
                if self.regex.is_none() {
                    return 1;
                }
                let path = Path::new(dir).join(name);
                for (parent, filter) in &checks {
                    let found = filter.matched(path.strip_prefix(parent).unwrap_or(&path), is_dir);
                    if !found.is_none() {
                        return u8::from(found.is_whitelist());
                    }
                }
                u8::from(!name.starts_with('.'))
            })
            .collect()
    }

    fn scan(&self, source: impl Read) -> Result<String, String> {
        let matcher = self.regex.as_ref().ok_or("Not a grep plan")?;
        let mut result = String::new();
        let mut count = 0;
        let mut overflow = false;
        SearcherBuilder::new()
            .binary_detection(BinaryDetection::quit(0))
            .line_number(true)
            .heap_limit(Some(8 << 20))
            .build()
            .search_reader(
                matcher,
                source,
                Bytes(|no, line| {
                    let formatted = format_line(no, line);
                    let size = formatted.len().max(line.len());
                    if self
                        .bytes
                        .fetch_add(size, Ordering::Relaxed)
                        .saturating_add(size)
                        > MAX_BYTES
                    {
                        overflow = true;
                        return Ok(false);
                    }
                    result.push_str(&formatted);
                    count += 1;
                    Ok(true)
                }),
            )
            .map_err(|e| format!("SEARCH_FAILED: {e}"))?;
        if overflow {
            return Err(OVERFLOW.into());
        }
        Ok(format!("{count}\n{result}"))
    }
}

// An opaque ID, never a pointer. A timed-out provider can retain an Arc
// while the owner closes the plan and drops all outstanding JNI access.
static NEXT: AtomicI64 = AtomicI64::new(1);
static PLANS: OnceLock<Mutex<HashMap<i64, Arc<Plan>>>> = OnceLock::new();

fn plans() -> &'static Mutex<HashMap<i64, Arc<Plan>>> {
    PLANS.get_or_init(Default::default)
}

fn plan(id: i64) -> Result<Arc<Plan>, String> {
    plans()
        .lock()
        .unwrap()
        .get(&id)
        .cloned()
        .ok_or_else(|| "Search cancelled".into())
}

fn text(env: &mut JNIEnv, value: &JString) -> Result<String, String> {
    env.get_string(value)
        .map(Into::into)
        .map_err(|e| e.to_string())
}

fn jni_call<T: Copy>(
    env: &mut JNIEnv,
    default: T,
    run: impl FnOnce(&mut JNIEnv) -> Result<T, String>,
) -> T {
    let error = match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| run(env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(message)) => message,
        Err(_) => "SEARCH_FAILED: native search stopped".to_owned(),
    };
    // Keep the provider's original IOException or SecurityException intact.
    if !env.exception_check().unwrap_or(true) {
        let _ = env.throw_new("java/lang/IllegalArgumentException", error);
    }
    default
}

#[no_mangle]
pub extern "system" fn Java_app_pocketdsh_NativeSearch_compile(
    mut env: JNIEnv,
    _: JObject,
    pattern: JString,
    include: JString,
    glob: jboolean,
) -> jlong {
    jni_call(&mut env, 0, |env| {
        let search = Plan::new(&text(env, &pattern)?, &text(env, &include)?, glob != 0)?;
        let id = NEXT.fetch_add(1, Ordering::Relaxed);
        plans().lock().unwrap().insert(id, Arc::new(search));
        Ok(id)
    })
}

#[no_mangle]
pub extern "system" fn Java_app_pocketdsh_NativeSearch_release(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
) {
    jni_call(&mut env, (), |_| {
        plans().lock().unwrap().remove(&id);
        Ok(())
    })
}

#[no_mangle]
pub extern "system" fn Java_app_pocketdsh_NativeSearch_rules(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    dir: JString,
    priority: jint,
    body: JString,
) {
    jni_call(&mut env, (), |env| {
        plan(id)?.ignore(&text(env, &dir)?, priority as usize, &text(env, &body)?)
    })
}

#[no_mangle]
pub extern "system" fn Java_app_pocketdsh_NativeSearch_select(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    dir: JString,
    relative: JString,
    names: JString,
) -> jbyteArray {
    jni_call(&mut env, ptr::null_mut(), |env| {
        let flags = plan(id)?.select(
            &text(env, &dir)?,
            &text(env, &relative)?,
            &text(env, &names)?,
        );
        env.byte_array_from_slice(&flags)
            .map(|a| a.into_raw())
            .map_err(|e| e.to_string())
    })
}

struct ProviderReader<'a, 'local, 'input, 'thread> {
    env: &'a mut JNIEnv<'local>,
    input: &'a JObject<'input>,
    thread: &'a JObject<'thread>,
    buffer: JByteArray<'local>,
}

impl Read for ProviderReader<'_, '_, '_, '_> {
    fn read(&mut self, output: &mut [u8]) -> io::Result<usize> {
        if output.is_empty() {
            return Ok(0);
        }
        let requested = output.len().min(65536);
        let stopped = self
            .env
            .call_method(self.thread, "isInterrupted", "()Z", &[])
            .and_then(|x| x.z())
            .map_err(io::Error::other)?;
        if stopped {
            return Err(io::Error::other("Search cancelled"));
        }
        let n = self
            .env
            .call_method(
                self.input,
                "read",
                "([BII)I",
                &[
                    JValue::Object(&self.buffer),
                    JValue::Int(0),
                    JValue::Int(requested as i32),
                ],
            )
            .and_then(|value| value.i())
            .map_err(io::Error::other)?;
        if n == -1 {
            return Ok(0);
        }
        if n <= 0 || n as usize > requested {
            return Err(io::Error::other("Invalid provider read length"));
        }
        // SAFETY: jbyte and u8 are one byte with the same alignment, all bit
        // patterns are valid, and this borrow stays within output's bounds.
        let target =
            unsafe { std::slice::from_raw_parts_mut(output.as_mut_ptr().cast(), n as usize) };
        self.env
            .get_byte_array_region(&self.buffer, 0, target)
            .map_err(io::Error::other)?;
        Ok(n as usize)
    }
}

#[no_mangle]
pub extern "system" fn Java_app_pocketdsh_NativeSearch_scan(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    input: JObject,
    thread: JObject,
) -> jbyteArray {
    jni_call(&mut env, ptr::null_mut(), |env| {
        let buffer = env.new_byte_array(65536).map_err(|e| e.to_string())?;
        let result = plan(id)?.scan(ProviderReader {
            env,
            input: &input,
            thread: &thread,
            buffer,
        })?;
        env.byte_array_from_slice(result.as_bytes())
            .map(|a| a.into_raw())
            .map_err(|e| e.to_string())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ignores_and_explicit_filters() {
        let p = Plan::new("query", "", false).unwrap();
        p.ignore("", 2, "ignored/**/*.md\n*.bak\n").unwrap();
        p.ignore("ignored", 1, "!keep.md\nx.tmp\n").unwrap();
        p.ignore("", 0, "!ignored/x.tmp\n").unwrap();
        assert_eq!(
            p.select(
                "ignored",
                "",
                "a.md\nx.tmp\nkeep.md\n.hidden\nfile.txt\nx.bak\nwork/"
            ),
            [0, 1, 1, 0, 1, 0, 1]
        );
        let filter = Plan::new("query", "*.{md,ts}", false).unwrap();
        filter.ignore("", 2, "*.md").unwrap();
        assert_eq!(
            filter.select("", "", ".hide.md\na.md\nb.ts\nc.py\nsrc/"),
            [1, 1, 1, 0, 1]
        );
        let glob = Plan::new("**/*.md", "", true).unwrap();
        assert_eq!(
            glob.select("", "", ".hide.md\na.md\nb.ts\nsrc/"),
            [1, 1, 0, 1]
        );
    }

    #[test]
    fn provider_streams_preserve_unicode_and_limits() {
        let p = Plan::new(r"(?i)测试|abc\d", "", false).unwrap();
        let sample = format!("one\nABC2  \r\n{}\n", "测试".repeat(600));
        let output = p.scan(sample.as_bytes()).unwrap();
        assert!(output.starts_with("2\nLine 2: ABC2  \nLine 3: 测试"));
        assert!(output.ends_with(" (line truncated)\n"));
        assert!(!output.contains('�'));
        assert_eq!(p.scan(&b"\0abc1"[..]).unwrap(), "0\n");
        p.bytes.store(MAX_BYTES, Ordering::Relaxed);
        assert_eq!(p.scan(&b"abc1"[..]).unwrap_err(), OVERFLOW);
        assert!(Plan::new("(?=x)", "", false).is_err());
    }
}
