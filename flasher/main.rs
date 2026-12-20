//! onyx_flasher: installs LineageOS updates without a recovery.
//!
//! One static binary, two jobs:
//!
//! * `onyx_flasher prepare` (in Android, as root, started by init when the
//!   updater app sets sys.onyx.update=prepare): checks the unpacked update in
//!   /data/ota_package/update, then puts the flasher into the boot partition.
//!   That is the installed kernel with a ramdisk whose /init is this program.
//!   The installed boot image is kept at the end of the boot partition (and
//!   in boot.old) so it can be put back.
//!
//! * As /init (pid 1) of that ramdisk, after the restart: shows "Flashing…"
//!   with a percentage, writes each image listed in the job file to its
//!   partition, reads every partition back to check it ("Verifying…"),
//!   writes the new boot image last and restarts into Android. If the power
//!   goes off part way, the boot partition still holds the flasher, so it
//!   starts again. If anything fails it puts the old boot image back.

mod bootimg;
mod screen;
mod sys;

use screen::Screen;
use std::fs::{self, File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

const UPDATE_DIR: &str = "/data/ota_package/update";
const RAMDISK: &str = "/system/etc/onyx/flasher-ramdisk.gz";
const ALLOWED: [&str; 3] = ["vendor", "system", "boot"];
const MAX_ATTEMPTS: u32 = 3;
const CHUNK: usize = 4 * 1024 * 1024;

struct Entry {
    part: String,
    file: PathBuf,
    size: u64,
}

struct Job {
    version: String,
    entries: Vec<Entry>,
}

/// Reads the job file written by the updater app:
///   version 1.1
///   flash vendor vendor.img 234881024
///   flash system system.img 3221225472
///   flash boot boot.img 10010624
fn read_job(dir: &Path) -> Result<Job, String> {
    let text = fs::read_to_string(dir.join("job")).map_err(|e| format!("can't read the job file: {}", e))?;
    let mut job = Job { version: String::new(), entries: Vec::new() };
    for line in text.lines() {
        let f: Vec<&str> = line.split_whitespace().collect();
        match f.as_slice() {
            ["version", v] => job.version = v.to_string(),
            ["flash", part, file, size] => {
                if !ALLOWED.contains(part) {
                    return Err(format!("job names a partition the flasher won't write: {}", part));
                }
                if file.contains('/') {
                    return Err(format!("bad file name in job: {}", file));
                }
                let size: u64 = size.parse().map_err(|_| format!("bad size in job: {}", size))?;
                let path = dir.join(file);
                let actual = fs::metadata(&path).map_err(|e| format!("{}: {}", file, e))?.len();
                if actual != size {
                    return Err(format!("{} is {} bytes, the job says {}", file, actual, size));
                }
                job.entries.push(Entry { part: part.to_string(), file: path, size });
            }
            [] => {}
            _ => return Err(format!("bad line in job: {}", line)),
        }
    }
    if job.entries.is_empty() {
        return Err("the job lists nothing to flash".into());
    }
    if job.entries.last().map(|e| e.part.as_str()) != Some("boot") {
        return Err("the boot image must be flashed last".into());
    }
    for e in &job.entries {
        let p = sys::partition(&e.part).map_err(|e| e.to_string())?;
        let mut f = File::open(&p).map_err(|err| format!("{}: {}", e.part, err))?;
        let psize = f.seek(SeekFrom::End(0)).map_err(|e| e.to_string())?;
        if e.size > psize {
            return Err(format!("{} ({} bytes) doesn't fit in {} ({} bytes)", e.file.display(), e.size, e.part, psize));
        }
    }
    Ok(job)
}

// ------------------------------------------------------------------ logging

struct Log {
    file: Option<File>,
    start: Instant,
}

impl Log {
    fn line(&mut self, msg: &str) {
        let text = format!("[{:7.2}] {}\n", self.start.elapsed().as_secs_f32(), msg);
        if let Ok(mut k) = OpenOptions::new().write(true).open("/dev/kmsg") {
            let _ = k.write_all(format!("onyx_flasher: {}", msg).as_bytes());
        }
        if let Some(f) = &mut self.file {
            let _ = f.write_all(text.as_bytes());
            let _ = f.sync_data();
        }
    }
}

// ------------------------------------------------------------------ prepare (in Android)

fn setprop(value: &str) {
    // Non-ro properties hold at most 91 bytes.
    let value: String = value.chars().take(90).collect();
    let _ = std::process::Command::new("/system/bin/setprop")
        .args(["sys.onyx.update.status", value.as_str()])
        .status();
}

fn prepare(ramdisk_path: &str) -> Result<(), String> {
    let dir = Path::new(UPDATE_DIR);
    read_job(dir)?;
    let ramdisk = fs::read(ramdisk_path).map_err(|e| format!("{}: {}", ramdisk_path, e))?;
    let boot = sys::partition("boot").map_err(|e| e.to_string())?;
    for f in ["result", "attempts", "flasher.log"] {
        let _ = fs::remove_file(dir.join(f));
    }
    let orig = bootimg::install_flasher(&boot, &ramdisk).map_err(|e| e.to_string())?;
    fs::write(dir.join("boot.old"), &orig).map_err(|e| format!("boot.old: {}", e))?;
    sys::sync_all();
    Ok(())
}

// ------------------------------------------------------------------ flash (as /init)

fn copy_with_progress(e: &Entry, done: &mut u64, total: u64, screen: &mut Screen) -> io::Result<()> {
    let dev = sys::partition(&e.part)?;
    let mut src = File::open(&e.file)?;
    let mut dst = OpenOptions::new().write(true).open(&dev)?;
    let mut buf = vec![0u8; CHUNK];
    let mut left = e.size;
    while left > 0 {
        let n = (left as usize).min(CHUNK);
        src.read_exact(&mut buf[..n])?;
        dst.write_all(&buf[..n])?;
        left -= n as u64;
        *done += n as u64;
        screen.show("flashing", (*done * 100 / total) as i32, false);
    }
    dst.sync_all()?;
    sys::flush_block_cache(&dst);
    Ok(())
}

/// Reads the partition back and compares it with the image, byte for byte.
fn verify_with_progress(e: &Entry, done: &mut u64, total: u64, screen: &mut Screen) -> io::Result<bool> {
    let dev = sys::partition(&e.part)?;
    let mut src = File::open(&e.file)?;
    let mut back = File::open(&dev)?;
    sys::flush_block_cache(&back);
    let mut a = vec![0u8; CHUNK];
    let mut b = vec![0u8; CHUNK];
    let mut left = e.size;
    while left > 0 {
        let n = (left as usize).min(CHUNK);
        src.read_exact(&mut a[..n])?;
        back.read_exact(&mut b[..n])?;
        if a[..n] != b[..n] {
            return Ok(false);
        }
        left -= n as u64;
        *done += n as u64;
        screen.show("verifying", (*done * 100 / total) as i32, false);
    }
    Ok(true)
}

fn bump_attempts(dir: &Path) -> u32 {
    let n = fs::read_to_string(dir.join("attempts")).ok()
        .and_then(|s| s.trim().parse::<u32>().ok()).unwrap_or(0) + 1;
    if let Ok(mut f) = File::create(dir.join("attempts")) {
        let _ = f.write_all(n.to_string().as_bytes());
        let _ = f.sync_all();
    }
    n
}

fn write_result(dir: &Path, text: &str) {
    if let Ok(mut f) = File::create(dir.join("result")) {
        let _ = f.write_all(text.as_bytes());
        let _ = f.sync_all();
    }
}

fn run_update(screen: &mut Screen, log: &mut Log) -> Result<(), String> {
    let data = sys::partition("userdata").map_err(|e| e.to_string())?;
    sys::mount_fs(data.to_str().unwrap(), "/data", "ext4",
                  sys::MS_NOATIME | sys::MS_NODEV | sys::MS_NOSUID, "noauto_da_alloc")
        .map_err(|e| format!("can't mount userdata: {}", e))?;
    let dir = Path::new(UPDATE_DIR);
    log.file = OpenOptions::new().create(true).append(true).open(dir.join("flasher.log")).ok();
    log.line("userdata mounted");
    log.line(&screen.describe());

    let attempt = bump_attempts(dir);
    log.line(&format!("attempt {}", attempt));
    if attempt > MAX_ATTEMPTS {
        return Err(format!("stopped after {} attempts", MAX_ATTEMPTS));
    }
    let job = read_job(dir)?;
    log.line(&format!("installing version {}", job.version));
    screen.set_version(&job.version);

    let total: u64 = job.entries.iter().map(|e| e.size * 2).sum();
    let mut done = 0u64;
    for e in &job.entries {
        let mut ok = false;
        for tries in 1..=2 {
            let start = done;
            log.line(&format!("writing {} to {} ({} bytes, try {})", e.file.display(), e.part, e.size, tries));
            copy_with_progress(e, &mut done, total, screen).map_err(|err| format!("writing {}: {}", e.part, err))?;
            log.line(&format!("checking {}", e.part));
            if verify_with_progress(e, &mut done, total, screen).map_err(|err| format!("checking {}: {}", e.part, err))? {
                ok = true;
                break;
            }
            log.line(&format!("{} doesn't match after writing", e.part));
            done = start;
        }
        if !ok {
            return Err(format!("{} doesn't match the update after two tries", e.part));
        }
    }
    let boot = sys::partition("boot").map_err(|e| e.to_string())?;
    let _ = bootimg::clear_saved(&boot);
    write_result(dir, &format!("ok {}\n", job.version));
    let _ = fs::remove_file(dir.join("attempts"));
    log.line("update installed");
    Ok(())
}

/// Puts the boot image that was installed before the update back.
fn restore_boot(log: &mut Log) -> Result<(), String> {
    let boot = sys::partition("boot").map_err(|e| e.to_string())?;
    let orig = match bootimg::saved_original(&boot) {
        Ok(o) => o,
        Err(e) => {
            log.line(&format!("no copy at the end of boot ({}), trying boot.old", e));
            fs::read(Path::new(UPDATE_DIR).join("boot.old")).map_err(|e| format!("boot.old: {}", e))?
        }
    };
    bootimg::BootImage::parse(&orig).map_err(|e| e.to_string())?;
    bootimg::write_verified(&boot, 0, &orig).map_err(|e| e.to_string())?;
    let _ = bootimg::clear_saved(&boot);
    Ok(())
}

fn init_main() -> ! {
    let _ = sys::mount_fs("proc", "/proc", "proc", 0, "");
    let _ = sys::mount_fs("sysfs", "/sys", "sysfs", 0, "");
    if sys::mount_fs("devtmpfs", "/dev", "devtmpfs", 0, "").is_err() {
        let _ = sys::mount_fs("tmpfs", "/dev", "tmpfs", 0, "mode=0755");
    }
    let mut log = Log { file: None, start: Instant::now() };
    log.line("started");
    let mut screen = Screen::open();
    screen.show("preparing", -1, false);

    match run_update(&mut screen, &mut log) {
        Ok(()) => {
            screen.show("restarting", -1, false);
            std::thread::sleep(Duration::from_millis(1500));
        }
        Err(msg) => {
            log.line(&format!("FAILED: {}", msg));
            screen.show("failed", -1, true);
            std::thread::sleep(Duration::from_secs(5));
            screen.show("restoring", -1, true);
            match restore_boot(&mut log) {
                Ok(()) => {
                    log.line("old boot image restored");
                    write_result(Path::new(UPDATE_DIR), &format!("failed {}\n", msg));
                    let _ = fs::remove_file(Path::new(UPDATE_DIR).join("attempts"));
                }
                Err(e) => {
                    // Nothing more can be done from here: stay on the error
                    // page so the tablet can be fixed with fastboot.
                    log.line(&format!("couldn't restore the old boot image: {}", e));
                    screen.show("failed", -1, true);
                    sys::sync_all();
                    loop { std::thread::sleep(Duration::from_secs(60)); }
                }
            }
            std::thread::sleep(Duration::from_secs(2));
        }
    }
    sys::sync_all();
    sys::unmount("/data");
    sys::reboot_now();
}

fn main() {
    if std::process::id() == 1 {
        init_main();
    }
    let args: Vec<String> = std::env::args().collect();
    match args.get(1).map(String::as_str) {
        Some("prepare") => match prepare(args.get(2).map(String::as_str).unwrap_or(RAMDISK)) {
            Ok(()) => {
                setprop("ready");
                eprintln!("flasher installed in boot; restart to install the update");
            }
            Err(e) => {
                setprop(&format!("error {}", e));
                eprintln!("prepare failed: {}", e);
                std::process::exit(1);
            }
        },
        Some("selftest") => {
            // Rebuilds the installed boot image from its parts: it must come
            // out byte for byte the same, or the flasher image would be wrong.
            let boot = sys::partition("boot").expect("boot partition");
            let data = fs::read(&boot).expect("read boot");
            let img = bootimg::BootImage::parse(&data).expect("parse boot");
            let rebuilt = img.build();
            let same = rebuilt[..] == data[..rebuilt.len()];
            eprintln!("boot image v{}: {} bytes, rebuild {}", img.version, img.len(),
                      if same { "identical" } else { "DIFFERENT" });
            std::process::exit(if same { 0 } else { 1 });
        }
        Some("check") => match read_job(Path::new(UPDATE_DIR)) {
            Ok(j) => eprintln!("job ok: version {}, {} images", j.version, j.entries.len()),
            Err(e) => { eprintln!("job invalid: {}", e); std::process::exit(1); }
        },
        _ => {
            eprintln!("usage: onyx_flasher prepare [RAMDISK] | check | selftest");
            std::process::exit(2);
        }
    }
}
