use grep_regex::RegexMatcherBuilder;
use grep_searcher::{sinks::Bytes, BinaryDetection, SearcherBuilder};
use ignore::{overrides::OverrideBuilder, WalkBuilder};
use jni::{
    objects::{JObject, JString},
    sys::jstring,
    JNIEnv,
};
use std::{fmt::Write, path::Path};

fn grep(
    root: &Path,
    base: &str,
    pattern: &str,
    include: &str,
    prefix: &str,
    mut cancelled: impl FnMut() -> bool,
) -> Result<String, String> {
    let start = if base == "." {
        root.to_owned()
    } else {
        root.join(base)
    };
    let matcher = RegexMatcherBuilder::new()
        .line_terminator(Some(b'\n'))
        .build(pattern)
        .map_err(|e| e.to_string())?;
    let mut walk = WalkBuilder::new(&start);
    // Never consult ignore rules outside the selected tree.
    walk.parents(false)
        .git_global(false)
        .sort_by_file_name(|a, b| a.cmp(b))
        .follow_links(false)
        .filter_entry(|e| {
            if e.depth() == 0 {
                return true;
            }
            e.file_name().to_str().is_some_and(|s| {
                !matches!(s, ".git" | ".hg" | ".svn")
                    && !s.trim().is_empty()
                    && !s.starts_with(".incoming-")
                    && !s.contains('\\')
                    && !s.contains(char::is_control)
            })
        });
    if !include.is_empty() {
        let mut rules = OverrideBuilder::new(if start.is_dir() { &start } else { root });
        rules.add(include).map_err(|e| e.to_string())?;
        walk.overrides(rules.build().map_err(|e| e.to_string())?);
    }
    let mut searcher = SearcherBuilder::new()
        .binary_detection(BinaryDetection::quit(0))
        .line_number(true)
        .heap_limit(Some(8 << 20))
        .build();
    let mut body = String::new();
    let mut count = 0;
    let mut limited = false;
    for (index, entry) in walk.build().enumerate() {
        if index % 32 == 0 && cancelled() {
            return Err("Search cancelled".into());
        }
        let entry = entry.map_err(|_| String::new())?;
        if !entry.file_type().is_some_and(|t| t.is_file()) {
            continue;
        }
        let path = entry.path();
        let relative = path.strip_prefix(root).map_err(|_| String::new())?;
        if relative.components().count() > 13 {
            limited = true;
            break;
        }
        let mut first = true;
        searcher
            .search_path(
                &matcher,
                path,
                Bytes(|number, line| {
                    if first {
                        if !body.is_empty() {
                            body.push('\n');
                        }
                        writeln!(
                            body,
                            "{prefix}{}",
                            relative.to_string_lossy().replace('\\', "/")
                        )
                        .unwrap();
                        first = false;
                    }
                    let mut end = line.len().min(2000);
                    while end < line.len() && end > 0 && line[end] & 0xc0 == 0x80 {
                        end -= 1;
                    }
                    let line = String::from_utf8_lossy(&line[..end]);
                    writeln!(
                        body,
                        "Line {number}: {}",
                        line.trim_end_matches(['\r', '\n'])
                    )
                    .unwrap();
                    count += 1;
                    limited |= count >= 250 || body.len() >= 128 * 1024;
                    Ok(!limited)
                }),
            )
            .map_err(|_| String::new())?;
        if limited {
            break;
        }
    }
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
pub extern "system" fn Java_app_pocketdsh_NativeSearch_grep(
    mut env: JNIEnv,
    _this: JObject,
    root: JString,
    base: JString,
    pattern: JString,
    include: JString,
    prefix: JString,
    thread: JObject,
) -> jstring {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let mut decode = |s: &JString| {
            env.get_string(s)
                .map(String::from)
                .map_err(|_| String::new())
        };
        grep(
            Path::new(&decode(&root)?),
            &decode(&base)?,
            &decode(&pattern)?,
            &decode(&include)?,
            &decode(&prefix)?,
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
