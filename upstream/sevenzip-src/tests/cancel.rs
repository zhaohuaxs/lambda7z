#![cfg(any(windows, target_os = "android"))]

use std::fs;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::time::{Duration, Instant};

const CANCEL_LATENCY: Duration = Duration::from_secs(5);
const JOIN_TIMEOUT: Duration = Duration::from_secs(10);

/// Join a worker without hanging the test process forever when the engine
/// ignores its cancel flag.
fn join_with_timeout<T: Send + 'static>(
    handle: std::thread::JoinHandle<T>,
    timeout: Duration,
) -> T {
    let (sender, receiver) = std::sync::mpsc::channel();
    std::thread::spawn(move || {
        let _ = sender.send(handle.join());
    });
    match receiver.recv_timeout(timeout) {
        Ok(Ok(value)) => value,
        Ok(Err(panic)) => std::panic::resume_unwind(panic),
        Err(_) => panic!("engine did not stop within {timeout:?}"),
    }
}

/// Wait until 7-Zip has reported its first progress line. This makes the
/// cancel arrive while the engine is actually running, not during startup.
fn wait_for_progress(slot: &AtomicI64) {
    let deadline = Instant::now() + Duration::from_secs(10);
    while slot.load(Ordering::Relaxed) < 0 {
        assert!(Instant::now() < deadline, "engine never reported progress");
        std::thread::sleep(Duration::from_millis(10));
    }
}

/// Cancel a compression after the first progress callback. The flag must be
/// observed by a running engine.
#[test]
fn cancelling_a_running_compression_stops_the_engine() {
    let dir = std::env::temp_dir().join(format!("lambda-cancel-run-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    let input = dir.join("blob.bin");
    // Incompressible data keeps level 9 busy long enough to cancel mid-run.
    let mut data = vec![0u8; 64 * 1024 * 1024];
    let mut state = 0x1234_5678u32;
    for byte in &mut data {
        state = state.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
        *byte = (state >> 24) as u8;
    }
    fs::write(&input, data).unwrap();
    let archive = dir.join("out.7z");
    let cancel = Arc::new(AtomicBool::new(false));
    let flag = cancel.clone();
    let slot = Arc::new(AtomicI64::new(-1));
    let slot_thread = slot.clone();
    let handle = std::thread::spawn(move || {
        sevenzip_src::create_with_progress(
            &archive,
            &[input],
            None,
            "7z",
            Some(9),
            slot_thread,
            Some(&flag),
        )
    });

    wait_for_progress(&slot);
    let cancel_at = Instant::now();
    cancel.store(true, Ordering::Release);
    let message = join_with_timeout(handle, JOIN_TIMEOUT).unwrap_err().0;

    assert!(
        message.contains("取消"),
        "cancelled compression reported {message}"
    );
    assert!(
        cancel_at.elapsed() < CANCEL_LATENCY,
        "compression cancel took {:?}",
        cancel_at.elapsed()
    );
    let _ = fs::remove_dir_all(&dir);
}

/// The extraction path uses the same per-call callback as compression. A
/// 1 GiB sparse zero file compresses to a tiny archive but keeps 7-Zip busy
/// writing output long enough to cancel mid-run.
#[test]
fn cancelling_a_running_extraction_stops_the_engine() {
    let dir = std::env::temp_dir().join(format!("lambda-cancel-extract-{}", std::process::id()));
    let _ = fs::remove_dir_all(&dir);
    fs::create_dir_all(&dir).unwrap();
    let input = dir.join("zeros.bin");
    let file = fs::File::create(&input).unwrap();
    file.set_len(1024 * 1024 * 1024).unwrap();
    drop(file);

    let archive = dir.join("zeros.7z");
    let prepared = sevenzip_src::create_with_progress(
        &archive,
        &[input],
        None,
        "7z",
        Some(1),
        Arc::new(AtomicI64::new(-1)),
        None,
    );
    assert!(prepared.is_ok(), "fixture create failed: {prepared:?}");

    let out = dir.join("out");
    let cancel = Arc::new(AtomicBool::new(false));
    let flag = cancel.clone();
    let slot = Arc::new(AtomicI64::new(-1));
    let slot_thread = slot.clone();
    let handle = std::thread::spawn(move || {
        sevenzip_src::extract_selected_with_progress(
            &archive,
            None,
            &out,
            &[],
            slot_thread,
            Some(&flag),
        )
    });

    wait_for_progress(&slot);
    let cancel_at = Instant::now();
    cancel.store(true, Ordering::Release);
    let message = join_with_timeout(handle, JOIN_TIMEOUT).unwrap_err().0;
    println!("extraction cancel latency: {:?}", cancel_at.elapsed());

    assert!(
        message.contains("取消"),
        "cancelled extraction reported {message}"
    );
    assert!(
        cancel_at.elapsed() < CANCEL_LATENCY,
        "extraction cancel took {:?}",
        cancel_at.elapsed()
    );
    let _ = fs::remove_dir_all(&dir);
}
