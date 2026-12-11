// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

//! The `regex-filtered` crate 0.2.1 from crates.io, the version and checksum that released
//! `ua-parser` 0.2.2 locks, behind a C interface for the native uap-core runner, used as
//! `ua-parser` uses it for its user-agent and OS parsers: every rule pushed with the default
//! options into a builder with a minimum atom length of 3, and a text parsed by the first
//! regex of the matching iterator, whose captures fill the result. The calls follow
//! ua-parser/uap-rust `d6177e1c`, `ua-parser/src/lib.rs`, as an API-usage reference only.
//!
//! This is its own crate, not part of `../rust-regex`, so adding it moves none of the code
//! the other Rust runners time. Every call that borrows its input as `&str` takes text the
//! runner already validated as UTF-8 before timing, so the shim does not check it again.

use std::ffi::{c_char, CString};
use std::ptr;

use regex_filtered::{Builder, Regexes};

unsafe fn bytes<'a>(data: *const u8, length: usize) -> &'a [u8] {
    if length == 0 { &[] } else { std::slice::from_raw_parts(data, length) }
}

unsafe fn text<'a>(data: *const u8, length: usize) -> &'a str {
    std::str::from_utf8_unchecked(bytes(data, length))
}

#[no_mangle]
pub unsafe extern "C" fn language_rust_regex_filtered_valid_utf8(data: *const u8, length: usize) -> bool {
    std::str::from_utf8(bytes(data, length)).is_ok()
}

/// Builds the collection of `count` rules, rule `i` at `rules[i]` with `lengths[i]` bytes,
/// as uap-rust's user-agent and OS builders do. On failure returns null and stores a
/// message for `language_rust_regex_filtered_free_error`.
#[no_mangle]
pub unsafe extern "C" fn language_rust_regex_filtered_build(
    rules: *const *const u8,
    lengths: *const usize,
    count: usize,
    error: *mut *mut c_char,
) -> *mut Regexes {
    let mut builder = Builder::new_atom_len(3);
    for index in 0..count {
        builder = match builder.push(text(*rules.add(index), *lengths.add(index))) {
            Ok(builder) => builder,
            Err(failure) => {
                *error = CString::new(format!("rule {index}: {failure}").replace('\0', "\\0")).unwrap().into_raw();
                return ptr::null_mut();
            }
        };
    }
    match builder.build() {
        Ok(regexes) => Box::into_raw(Box::new(regexes)),
        Err(failure) => {
            *error = CString::new(failure.to_string().replace('\0', "\\0")).unwrap().into_raw();
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn language_rust_regex_filtered_free(regexes: *mut Regexes) {
    drop(Box::from_raw(regexes));
}

#[no_mangle]
pub unsafe extern "C" fn language_rust_regex_filtered_free_error(error: *mut c_char) {
    drop(CString::from_raw(error));
}

/// The most groups, the whole match included, of any rule: the room `parse` needs for spans.
#[no_mangle]
pub unsafe extern "C" fn language_rust_regex_filtered_max_groups(regexes: *const Regexes) -> usize {
    (*regexes).regexes().iter().map(|regex| regex.captures_len()).max().unwrap_or(1)
}

/// Parses a text as uap-rust does: the first regex of the matching iterator, which yields
/// matching rules in ascending order, then that regex's captures. Writes each group's start
/// and end offsets, `usize::MAX` for a group that did not participate, into `spans`, which has
/// room for `language_rust_regex_filtered_max_groups` groups, and the number of groups through
/// `groups`. Returns the winning rule, or -1 when no rule matches.
#[no_mangle]
pub unsafe extern "C" fn language_rust_regex_filtered_parse(
    regexes: *const Regexes,
    data: *const u8,
    length: usize,
    spans: *mut usize,
    groups: *mut usize,
) -> isize {
    let haystack = text(data, length);
    let Some((index, regex)) = (*regexes).matching(haystack).next() else {
        return -1;
    };
    // regex-filtered yields only a regex that matches the haystack.
    let captures = regex.captures(haystack).expect("a matching regex captures");
    for (group, span) in captures.iter().enumerate() {
        let (start, end) = span.map_or((usize::MAX, usize::MAX), |span| (span.start(), span.end()));
        *spans.add(2 * group) = start;
        *spans.add(2 * group + 1) = end;
    }
    *groups = captures.len();
    index as isize
}
