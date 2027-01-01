//! `tracing` output to logcat, one record per line under the `slipstream` tag.

use std::ffi::CString;
use std::io::{self, Write};

use tracing::{Level, Metadata};
use tracing_subscriber::filter::{EnvFilter, LevelFilter};
use tracing_subscriber::fmt::MakeWriter;
use tracing_subscriber::prelude::*;

const ANDROID_LOG_VERBOSE: i32 = 2;
const ANDROID_LOG_DEBUG: i32 = 3;
const ANDROID_LOG_INFO: i32 = 4;
const ANDROID_LOG_WARN: i32 = 5;
const ANDROID_LOG_ERROR: i32 = 6;

fn priority(level: &Level) -> i32 {
    match *level {
        Level::TRACE => ANDROID_LOG_VERBOSE,
        Level::DEBUG => ANDROID_LOG_DEBUG,
        Level::INFO => ANDROID_LOG_INFO,
        Level::WARN => ANDROID_LOG_WARN,
        Level::ERROR => ANDROID_LOG_ERROR,
    }
}

#[cfg(target_os = "android")]
#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(prio: i32, tag: *const std::ffi::c_char, text: *const std::ffi::c_char)
    -> i32;
}

#[cfg(not(target_os = "android"))]
unsafe fn __android_log_write(
    _prio: i32,
    _tag: *const std::ffi::c_char,
    text: *const std::ffi::c_char,
) -> i32 {
    // SAFETY: the caller passes a NUL-terminated string.
    eprintln!("{}", unsafe { std::ffi::CStr::from_ptr(text) }.to_string_lossy());
    0
}

/// Buffers one formatted event and writes it to logcat on drop.
struct LogcatWriter {
    priority: i32,
    bytes: Vec<u8>,
}

struct LogcatMakeWriter;

impl<'a> MakeWriter<'a> for LogcatMakeWriter {
    type Writer = LogcatWriter;

    fn make_writer(&'a self) -> Self::Writer {
        LogcatWriter { priority: ANDROID_LOG_INFO, bytes: Vec::new() }
    }

    fn make_writer_for(&'a self, metadata: &Metadata<'_>) -> Self::Writer {
        LogcatWriter { priority: priority(metadata.level()), bytes: Vec::new() }
    }
}

impl Write for LogcatWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.bytes.extend_from_slice(buf);
        Ok(buf.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Drop for LogcatWriter {
    fn drop(&mut self) {
        write_bytes(self.priority, &self.bytes);
    }
}

/// One record under the `slipstream` tag, at logcat priority `priority`.
pub fn write(priority: i32, text: &str) {
    write_bytes(priority, text.as_bytes());
}

fn write_bytes(priority: i32, text: &[u8]) {
    let text: Vec<u8> = text.iter().copied().filter(|&b| b != 0).collect();
    let Ok(text) = CString::new(text.trim_ascii_end()) else {
        return;
    };
    // SAFETY: both strings are NUL-terminated and outlive the call.
    unsafe { __android_log_write(priority, c"slipstream".as_ptr(), text.as_ptr()) };
}

pub fn init() {
    let logcat = tracing_subscriber::fmt::layer()
        .with_ansi(false)
        .without_time()
        .with_writer(LogcatMakeWriter)
        .with_filter(
            EnvFilter::builder()
                .with_default_directive(LevelFilter::DEBUG.into())
                // catplay's per-frame noise would rotate useful lines out.
                .parse_lossy(
                    "debug,catplay_carplay=info,\
                     catplay_carplay::screen::tx::screen_tx_session=warn,\
                     catplay_carplay::rtsp_session::rtsp_transmitter=warn,\
                     catplay_carplay::events::events_server=warn,\
                     catplay_hap::cipher=warn",
                ),
        );
    let _ = tracing_subscriber::registry()
        .with(logcat)
        .with(crate::report::layer())
        .try_init();
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn android_priorities_preserve_tracing_severity() {
        for (level, expected) in [
            (Level::TRACE, 2), (Level::DEBUG, 3), (Level::INFO, 4),
            (Level::WARN, 5), (Level::ERROR, 6),
        ] {
            assert_eq!(priority(&level), expected);
        }
    }
}
