use grep_regex::RegexMatcherBuilder;
use grep_searcher::{sinks::Bytes, BinaryDetection, SearcherBuilder};
use ignore::{overrides::OverrideBuilder, WalkBuilder, WalkState};
use jni::{
    objects::{JObject, JString},
    sys::jstring,
    JNIEnv,
};
use std::{
    collections::{BTreeMap, BinaryHeap},
    fmt::Write,
    path::Path,
    sync::{
        atomic::{AtomicBool, Ordering},
        Mutex,
    },
    thread,
    time::Duration,
};

type Output = Result<String, String>;

fn search(
    root: &Path,
    base: &str,
    pattern: &str,
    include: &str,
    prefix: &str,
    glob: bool,
    mut cancelled: impl FnMut() -> bool,
) -> Output {
    let start = if base == "." {
        root.to_owned()
    } else {
        root.join(base)
    };
    let mut walk = WalkBuilder::new(&start);
    walk.parents(false)
        .git_global(false)
        .follow_links(false)
        .filter_entry(move |e| {
            e.depth() == 0
                || e.file_name().to_str().is_some_and(|s| {
                    !matches!(s, ".git" | ".hg" | ".svn")
                        && !(glob && matches!(s, ".bzr" | ".jj" | ".sl"))
                        && !s.trim().is_empty()
                        && !s.starts_with(".incoming-")
                        && !s.contains('\\')
                        && !s.contains(char::is_control)
                })
        });
    let filter = if glob {
        pattern.strip_prefix("./").unwrap_or(pattern)
    } else {
        include
    };
    if !filter.is_empty() {
        let mut rules = OverrideBuilder::new(if start.is_dir() { &start } else { root });
        // Like rg --files, prune unrelated subtrees for a literal directory prefix.
        if glob && base == "." && !filter.starts_with('!') {
            if let Some((dirs, _)) = filter.rsplit_once('/') {
                let parts: Vec<_> = dirs.split('/').collect();
                if dirs.len() < 8000
                    && parts.iter().all(|s| {
                        !matches!(*s, "" | "." | "..")
                            && s.bytes()
                                .all(|b| b.is_ascii_alphanumeric() || b" ._-".contains(&b))
                    })
                {
                    rules.add("!**").map_err(|e| e.to_string())?;
                    rules
                        .add(&format!("{{{dirs}}}/", dirs = parts.join(",")))
                        .map_err(|e| e.to_string())?;
                }
            }
        }
        rules.add(filter).map_err(|e| e.to_string())?;
        walk.overrides(rules.build().map_err(|e| e.to_string())?);
    }
    if glob {
        walk.standard_filters(false);
        return files(root, walk, prefix, cancelled);
    }
    walk.add_custom_ignore_filename(".rgignore");
    let matcher = RegexMatcherBuilder::new()
        .line_terminator(Some(b'\n'))
        .build(pattern)
        .map_err(|e| e.to_string())?;
    let threads = thread::available_parallelism()
        .map_or(2, usize::from)
        .min(6);
    walk.threads(threads);
    let stopped = AtomicBool::new(false);
    // Only the calling thread can use its JNIEnv. Wake it on completion or cancellation.
    thread::scope(|scope| {
        let (done, wait) = std::sync::mpsc::channel();
        let stop = &stopped;
        let job = scope.spawn(move || {
            let result = grep(root, walk, &matcher, prefix, stop);
            let _ = done.send(());
            result
        });
        loop {
            if cancelled() {
                stopped.store(true, Ordering::Relaxed);
                return Err("Search cancelled".into());
            }
            if !matches!(
                wait.recv_timeout(Duration::from_millis(30)),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout)
            ) {
                break;
            }
        }
        job.join().unwrap_or_else(|_| Err(String::new()))
    })
}

fn files(
    root: &Path,
    walk: WalkBuilder,
    prefix: &str,
    mut cancelled: impl FnMut() -> bool,
) -> Output {
    // Keep just the oldest 100 paths, equivalent to the head of rg --sort=modified.
    let mut page = BinaryHeap::new();
    let mut seen = 0;
    let mut deep = false;
    for (i, item) in walk.build().enumerate() {
        if i % 32 == 0 && cancelled() {
            return Err("Search cancelled".into());
        }
        let entry = item.map_err(|_| String::new())?;
        if !entry.file_type().is_some_and(|t| t.is_file()) {
            continue;
        }
        let relative = entry.path().strip_prefix(root).map_err(|_| String::new())?;
        if relative.components().count() > 13 {
            deep = true;
            continue;
        }
        let modified = entry
            .metadata()
            .ok()
            .and_then(|m| m.modified().ok())
            .ok_or_else(String::new)?;
        seen += 1;
        page.push((modified, relative.to_string_lossy().replace('\\', "/")));
        if page.len() > 100 {
            page.pop();
        }
    }
    let mut body = page
        .into_sorted_vec()
        .into_iter()
        .map(|(_, path)| format!("{prefix}{path}"))
        .collect::<Vec<_>>()
        .join("\n");
    if seen > 100 {
        let _ = write!(
            body,
            "\n\n(Showing 100 of {seen} paths. Narrow pattern or path to see more.)"
        );
    }
    if deep {
        body.push_str("\n[Results limited by path depth.]");
    }
    Ok(if body.is_empty() {
        "No files found".into()
    } else {
        body
    })
}

#[derive(Default)]
struct Matches {
    files: BTreeMap<String, String>,
    count: usize,
    bytes: usize,
    limited: bool,
    failed: bool,
}

fn grep(
    root: &Path,
    walk: WalkBuilder,
    matcher: &grep_regex::RegexMatcher,
    prefix: &str,
    stop: &AtomicBool,
) -> Output {
    let results = Mutex::new(Matches::default());
    walk.build_parallel().run(|| {
        let mut searcher = SearcherBuilder::new()
            .binary_detection(BinaryDetection::quit(0))
            .line_number(true)
            .heap_limit(Some(8 << 20))
            .build();
        let matcher = matcher.clone();
        let shared = &results;
        Box::new(move |item| {
            if stop.load(Ordering::Relaxed) {
                return WalkState::Quit;
            }
            let Ok(entry) = item else {
                shared.lock().unwrap().failed = true;
                return WalkState::Quit;
            };
            if !entry.file_type().is_some_and(|t| t.is_file()) {
                return WalkState::Continue;
            }
            let path = entry.path();
            let Ok(relative) = path.strip_prefix(root) else {
                shared.lock().unwrap().failed = true;
                return WalkState::Quit;
            };
            if relative.components().count() > 13 {
                shared.lock().unwrap().limited = true;
                return WalkState::Continue;
            }
            let mut label = None;
            let result = searcher.search_path(
                &matcher,
                path,
                Bytes(|number, line| {
                    if stop.load(Ordering::Relaxed) {
                        return Ok(false);
                    }
                    let mut end = line.len().min(2000);
                    while end < line.len() && end > 0 && line[end] & 0xc0 == 0x80 {
                        end -= 1;
                    }
                    let text = String::from_utf8_lossy(&line[..end]);
                    let line = format!("Line {number}: {}\n", text.trim_end_matches(['\r', '\n']));
                    let key = label.get_or_insert_with(|| {
                        format!("{prefix}{}", relative.to_string_lossy().replace('\\', "/"))
                    });
                    let mut hits = shared.lock().unwrap();
                    if hits.count >= 250 || hits.bytes + line.len() > 128 * 1024 {
                        hits.limited = true;
                        stop.store(true, Ordering::Relaxed);
                        return Ok(false);
                    }
                    hits.count += 1;
                    hits.bytes += line.len();
                    if let Some(lines) = hits.files.get_mut(key) {
                        lines.push_str(&line);
                    } else {
                        hits.bytes += key.len() + 2;
                        hits.files.insert(key.clone(), line);
                    }
                    Ok(true)
                }),
            );
            if result.is_err() {
                shared.lock().unwrap().failed = true;
                return WalkState::Quit;
            }
            if stop.load(Ordering::Relaxed) {
                WalkState::Quit
            } else {
                WalkState::Continue
            }
        })
    });
    let hits = results.into_inner().unwrap();
    if hits.failed {
        return Err(String::new());
    }
    let count = hits.count;
    let mut body = String::new();
    for (name, lines) in hits.files {
        let _ = writeln!(body, "{name}\n{lines}");
    }
    let limited = hits.limited;
    if limited {
        body.push_str("[Results limited. Narrow the search path.]");
    }
    if count == 0 {
        return Ok(if limited {
            format!("Search incomplete.\n{body}")
        } else {
            "No matches found".into()
        });
    }
    let noun = if count == 1 { "match" } else { "matches" };
    Ok(format!("Found {count} {noun}\n\n{}", body.trim_end()))
}

// Null signals an I/O failure: retry via the original provider.
#[no_mangle]
pub extern "system" fn Java_app_pocketdsh_NativeSearch_search(
    mut env: JNIEnv,
    _this: JObject,
    root: JString,
    base: JString,
    pattern: JString,
    include: JString,
    prefix: JString,
    thread: JObject,
    glob: jni::sys::jboolean,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mut decode = |s: &JString| {
            env.get_string(s)
                .map(String::from)
                .map_err(|_| String::new())
        };
        search(
            Path::new(&decode(&root)?),
            &decode(&base)?,
            &decode(&pattern)?,
            &decode(&include)?,
            &decode(&prefix)?,
            glob != 0,
            || {
                env.call_method(&thread, "isInterrupted", "()Z", &[])
                    .and_then(|v| v.z())
                    .unwrap_or(true)
            },
        )
    }));
    match result {
        Ok(Ok(s)) => env
            .new_string(s)
            .map(|s| s.into_raw())
            .unwrap_or(std::ptr::null_mut()),
        Ok(Err(e)) if !e.is_empty() => {
            let _ = env.throw_new("java/lang/IllegalArgumentException", e);
            std::ptr::null_mut()
        }
        _ => std::ptr::null_mut(),
    }
}
