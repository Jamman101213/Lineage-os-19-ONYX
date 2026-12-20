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
//! * As /init (pid 1) of that ramdisk, after the restart:
//!   1. BACKING UP: copies each partition it is about to replace to /data.
//!   2. FLASHING / VERIFYING: writes each image, reads the partition back and
//!      compares it with the image. Boot goes last; if the update has no boot
//!      image, the original one is put back at the end.
//!   3. Restarts into Android.
//!   If the power goes off, the boot partition still holds the flasher, so it
//!   starts again (the backup is only taken once). If anything goes wrong it
//!   shows what in red for 3 seconds, then RESTORING: it writes the backups
//!   back and puts the original boot image back, so the tablet is as it was.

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
    /// Test hook: pretend writing this partition failed, to exercise RESTORING.
    simulate_failure: Option<String>,
}

/// What went wrong, which decides the red title on screen.
#[derive(Clone, Copy, PartialEq)]
enum Kind {
    /// The update files aren't there (or /data can't be read).
    Missing,
    /// The files are there but aren't a usable update.
    Damaged,
    /// Writing or checking a partition failed.
    Failed,
}

struct Fail {
    kind: Kind,
    msg: String,
}

fn fail(kind: Kind, msg: impl Into<String>) -> Fail {
    Fail { kind, msg: msg.into() }
}

/// Reads the job file written by the updater app:
///   version 1.1
///   flash vendor vendor.img 234881024
///   flash system system.img 3221225472
///   flash boot boot.img 10010624
/// Any subset of vendor/system/boot; boot, if there, must be last.
fn read_job(dir: &Path) -> Result<Job, Fail> {
    let text = fs::read_to_string(dir.join("job"))
        .map_err(|e| fail(Kind::Missing, format!("can't read the job file: {}", e)))?;
    let mut job = Job { version: String::new(), entries: Vec::new(), simulate_failure: None };
    for line in text.lines() {
        let f: Vec<&str> = line.split_whitespace().collect();
        match f.as_slice() {
            ["version", v] => job.version = v.to_string(),
            ["simulate-failure", p] => job.simulate_failure = Some(p.to_string()),
            ["flash", part, file, size] => {
                if !ALLOWED.contains(part) {
                    return Err(fail(Kind::Damaged, format!("job names a partition the flasher won't write: {}", part)));
                }
                if file.contains('/') {
                    return Err(fail(Kind::Damaged, format!("bad file name in job: {}", file)));
                }
                let size: u64 = size.parse().map_err(|_| fail(Kind::Damaged, format!("bad size in job: {}", size)))?;
                let path = dir.join(file);
                let actual = fs::metadata(&path)
                    .map_err(|e| fail(Kind::Missing, format!("{}: {}", file, e)))?.len();
                if actual != size {
                    return Err(fail(Kind::Damaged, format!("{} is {} bytes, the job says {}", file, actual, size)));
                }
                job.entries.push(Entry { part: part.to_string(), file: path, size });
            }
            [] => {}
            [key, ..] if key.starts_with('#') => {}
            _ => return Err(fail(Kind::Damaged, format!("bad line in job: {}", line))),
        }
    }
    if job.entries.is_empty() {
        return Err(fail(Kind::Missing, "the job lists nothing to flash"));
    }
    if let Some(i) = job.entries.iter().position(|e| e.part == "boot") {
        if i != job.entries.len() - 1 {
            return Err(fail(Kind::Damaged, "the boot image must be flashed last"));
        }
    }
    for e in &job.entries {
        let psize = part_size(&e.part).map_err(|err| fail(Kind::Failed, format!("{}: {}", e.part, err)))?;
        if e.size > psize {
            return Err(fail(Kind::Damaged, format!("{} ({} bytes) doesn't fit in {} ({} bytes)",
                                                   e.file.display(), e.size, e.part, psize)));
        }
        check_image(e)?;
    }
    Ok(job)
}

/// Basic sanity check of an image's contents, so a wrongly named file is
/// caught before anything is written.
fn check_image(e: &Entry) -> Result<(), Fail> {
    let mut head = vec![0u8; 2048];
    let mut f = File::open(&e.file).map_err(|err| fail(Kind::Missing, format!("{}: {}", e.file.display(), err)))?;
    f.read_exact(&mut head).map_err(|_| fail(Kind::Damaged, format!("{} is too small", e.file.display())))?;
    let ok = match e.part.as_str() {
        "boot" => &head[..8] == b"ANDROID!",
        // ext4 superblock magic 0xEF53 at byte 1080.
        _ => head[1080] == 0x53 && head[1081] == 0xEF,
    };
    if ok { Ok(()) } else {
        Err(fail(Kind::Damaged, format!("{} isn't a {} image", e.file.display(), e.part)))
    }
}

fn part_size(part: &str) -> io::Result<u64> {
    let p = sys::partition(part)?;
    let mut f = File::open(&p)?;
    f.seek(SeekFrom::End(0))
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
    read_job(dir).map_err(|f| f.msg)?;
    let ramdisk = fs::read(ramdisk_path).map_err(|e| format!("{}: {}", ramdisk_path, e))?;
    let boot = sys::partition("boot").map_err(|e| e.to_string())?;
    for f in ["result", "attempts", "flasher.log", "backup-done"] {
        let _ = fs::remove_file(dir.join(f));
    }
    remove_backups(dir);
    let orig = bootimg::install_flasher(&boot, &ramdisk).map_err(|e| e.to_string())?;
    fs::write(dir.join("boot.old"), &orig).map_err(|e| format!("boot.old: {}", e))?;
    sys::sync_all();
    Ok(())
}

// ------------------------------------------------------------------ flash (as /init)

/// Shared progress over all the steps, so one bar fills once.
struct Progress {
    done: u64,
    total: u64,
}

impl Progress {
    fn add(&mut self, n: u64, title: &str, screen: &mut Screen) {
        self.done += n;
        let pct = if self.total > 0 { (self.done * 100 / self.total).min(100) as i32 } else { 0 };
        screen.show(title, pct);
    }
}

/// Copies `len` bytes from `src` to `dst` (files or partitions), then makes
/// sure they're on the eMMC.
fn copy(src: &Path, dst: &Path, len: u64, title: &str, p: &mut Progress, screen: &mut Screen) -> io::Result<()> {
    let mut s = File::open(src)?;
    let mut d = OpenOptions::new().write(true).create(true).open(dst)?;
    let mut buf = vec![0u8; CHUNK];
    let mut left = len;
    while left > 0 {
        let n = (left as usize).min(CHUNK);
        s.read_exact(&mut buf[..n])?;
        d.write_all(&buf[..n])?;
        left -= n as u64;
        p.add(n as u64, title, screen);
    }
    d.sync_all()?;
    sys::flush_block_cache(&d);
    Ok(())
}

/// Reads `dev` back and compares it with `file`, byte for byte.
fn same(file: &Path, dev: &Path, len: u64, title: &str, p: &mut Progress, screen: &mut Screen) -> io::Result<bool> {
    let mut a_f = File::open(file)?;
    let mut b_f = File::open(dev)?;
    sys::flush_block_cache(&b_f);
    let mut a = vec![0u8; CHUNK];
    let mut b = vec![0u8; CHUNK];
    let mut left = len;
    while left > 0 {
        let n = (left as usize).min(CHUNK);
        a_f.read_exact(&mut a[..n])?;
        b_f.read_exact(&mut b[..n])?;
        if a[..n] != b[..n] {
            return Ok(false);
        }
        left -= n as u64;
        p.add(n as u64, title, screen);
    }
    Ok(true)
}

/// Writes an image to a partition and checks it, with one retry.
fn write_checked(file: &Path, part: &str, len: u64, titles: (&str, &str), p: &mut Progress,
                 screen: &mut Screen, log: &mut Log) -> Result<(), Fail> {
    let dev = sys::partition(part).map_err(|e| fail(Kind::Failed, format!("{}: {}", part, e)))?;
    for tries in 1..=2 {
        let start = p.done;
        log.line(&format!("writing {} to {} ({} bytes, try {})", file.display(), part, len, tries));
        copy(file, &dev, len, titles.0, p, screen)
            .map_err(|e| fail(Kind::Failed, format!("writing {}: {}", part, e)))?;
        log.line(&format!("checking {}", part));
        if same(file, &dev, len, titles.1, p, screen)
            .map_err(|e| fail(Kind::Failed, format!("checking {}: {}", part, e)))? {
            return Ok(());
        }
        log.line(&format!("{} doesn't match after writing", part));
        p.done = start;
    }
    Err(fail(Kind::Failed, format!("{} doesn't match after two tries", part)))
}

fn backup_path(dir: &Path, part: &str) -> PathBuf {
    dir.join(format!("backup-{}.img", part))
}

fn remove_backups(dir: &Path) {
    for part in ALLOWED {
        let _ = fs::remove_file(backup_path(dir, part));
    }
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

fn mount_data(log: &mut Log) -> Result<(), Fail> {
    let data = sys::partition("userdata").map_err(|e| fail(Kind::Missing, e.to_string()))?;
    sys::mount_fs(data.to_str().unwrap(), "/data", "ext4",
                  sys::MS_NOATIME | sys::MS_NODEV | sys::MS_NOSUID, "noauto_da_alloc")
        .map_err(|e| fail(Kind::Missing, format!("can't mount userdata: {}", e)))?;
    log.file = OpenOptions::new().create(true).append(true).open(Path::new(UPDATE_DIR).join("flasher.log")).ok();
    log.line("userdata mounted");
    Ok(())
}

fn run_update(screen: &mut Screen, log: &mut Log) -> Result<(), Fail> {
    let dir = Path::new(UPDATE_DIR);
    if !dir.join("job").exists() {
        return Err(fail(Kind::Missing, "no update in /data/ota_package/update"));
    }
    log.line(&screen.describe());

    let attempt = bump_attempts(dir);
    log.line(&format!("attempt {}", attempt));
    if attempt > MAX_ATTEMPTS {
        return Err(fail(Kind::Failed, format!("stopped after {} attempts", MAX_ATTEMPTS)));
    }
    let job = read_job(dir)?;
    log.line(&format!("installing version {}", job.version));

    // Partitions that get replaced (boot is handled with its saved copy).
    let parts: Vec<&Entry> = job.entries.iter().filter(|e| e.part != "boot").collect();
    let backed_up = dir.join("backup-done").exists();
    let mut sizes = Vec::new();
    for e in &parts {
        sizes.push(part_size(&e.part).map_err(|err| fail(Kind::Failed, format!("{}: {}", e.part, err)))?);
    }
    let backup_total: u64 = if backed_up { 0 } else { sizes.iter().sum() };
    let flash_total: u64 = job.entries.iter().map(|e| e.size * 2).sum();
    let mut p = Progress { done: 0, total: backup_total + flash_total };

    // 1. Back up, once: after an interrupted attempt the partitions may
    //    already be half written, so the first backup must be kept.
    if !backed_up {
        for (e, size) in parts.iter().zip(&sizes) {
            let dev = sys::partition(&e.part).map_err(|err| fail(Kind::Failed, err.to_string()))?;
            log.line(&format!("backing up {} ({} bytes)", e.part, size));
            copy(&dev, &backup_path(dir, &e.part), *size, "backing_up", &mut p, screen)
                .map_err(|err| fail(Kind::Failed, format!("backing up {}: {}", e.part, err)))?;
        }
        File::create(dir.join("backup-done")).and_then(|f| f.sync_all())
            .map_err(|e| fail(Kind::Failed, format!("backup-done: {}", e)))?;
        sys::sync_all();
    } else {
        log.line("using the backup from the first attempt");
    }

    // 2. Flash and check.
    for e in &job.entries {
        write_checked(&e.file, &e.part, e.size, ("flashing", "verifying"), &mut p, screen, log)?;
        if job.simulate_failure.as_deref() == Some(e.part.as_str()) {
            return Err(fail(Kind::Failed, format!("simulated failure after writing {}", e.part)));
        }
    }

    // 3. No boot image in the update: put the original one back.
    let boot = sys::partition("boot").map_err(|e| fail(Kind::Failed, e.to_string()))?;
    if !job.entries.iter().any(|e| e.part == "boot") {
        log.line("update has no boot image: putting the original back");
        restore_boot(log).map_err(|e| fail(Kind::Failed, e))?;
    }
    let _ = bootimg::clear_saved(&boot);
    write_result(dir, &format!("ok {}\n", job.version));
    for f in ["attempts", "backup-done"] {
        let _ = fs::remove_file(dir.join(f));
    }
    remove_backups(dir);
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

/// Undoes everything: writes the backups back, then the original boot image.
fn restore_all(screen: &mut Screen, log: &mut Log) -> Result<(), String> {
    let dir = Path::new(UPDATE_DIR);
    let mut backups = Vec::new();
    for part in ["vendor", "system"] {
        let b = backup_path(dir, part);
        if let Ok(m) = fs::metadata(&b) {
            backups.push((part, b, m.len()));
        }
    }
    // Only trust backups that were finished.
    if !dir.join("backup-done").exists() {
        backups.clear();
    }
    let total: u64 = backups.iter().map(|(_, _, len)| len * 2).sum();
    let mut p = Progress { done: 0, total };
    screen.style(false, "note_restoring");
    screen.show("restoring", if total > 0 { 0 } else { -1 });
    for (part, file, len) in &backups {
        log.line(&format!("restoring {} from its backup", part));
        write_checked(file, part, *len, ("restoring", "restoring"), &mut p, screen, log)
            .map_err(|f| f.msg)?;
    }
    restore_boot(log)?;
    log.line("restored");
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
    screen.style(false, "note_keep_on");
    screen.show("preparing", -1);

    let result = mount_data(&mut log).and_then(|_| run_update(&mut screen, &mut log));
    let dir = Path::new(UPDATE_DIR);
    match result {
        Ok(()) => {
            screen.show("restarting", -1);
            std::thread::sleep(Duration::from_millis(1500));
        }
        Err(f) => {
            log.line(&format!("FAILED: {}", f.msg));
            let title = match f.kind {
                Kind::Missing => "missing",
                Kind::Damaged => "damaged",
                Kind::Failed => "failed",
            };
            screen.style(true, "note_error");
            screen.show(title, -1);
            std::thread::sleep(Duration::from_secs(3));
            match restore_all(&mut screen, &mut log) {
                Ok(()) => {
                    write_result(dir, &format!("failed {}\n", f.msg));
                    for name in ["attempts", "backup-done"] {
                        let _ = fs::remove_file(dir.join(name));
                    }
                    remove_backups(dir);
                    screen.style(false, "note_restored");
                    screen.show("restored", -1);
                    std::thread::sleep(Duration::from_secs(2));
                }
                Err(e) => {
                    // Nothing more can be done from here: stay on the error
                    // page so the tablet can be fixed with fastboot.
                    log.line(&format!("couldn't restore: {}", e));
                    screen.style(true, "note_restore_failed");
                    screen.show("restore_failed", -1);
                    sys::sync_all();
                    loop { std::thread::sleep(Duration::from_secs(60)); }
                }
            }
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
            Err(f) => { eprintln!("job invalid: {}", f.msg); std::process::exit(1); }
        },
        _ => {
            eprintln!("usage: onyx_flasher prepare [RAMDISK] | check | selftest");
            std::process::exit(2);
        }
    }
}
