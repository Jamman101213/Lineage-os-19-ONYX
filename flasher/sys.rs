//! Thin wrappers around the libc calls the flasher needs (musl, static).

use std::ffi::CString;
use std::fs;
use std::io;
use std::os::raw::{c_char, c_int, c_ulong, c_void};
use std::path::{Path, PathBuf};

extern "C" {
    fn mount(src: *const c_char, target: *const c_char, fstype: *const c_char,
             flags: c_ulong, data: *const c_void) -> c_int;
    fn umount2(target: *const c_char, flags: c_int) -> c_int;
    fn mknod(path: *const c_char, mode: u32, dev: u64) -> c_int;
    fn reboot(cmd: c_int) -> c_int;
    fn sync();
    pub fn ioctl(fd: c_int, req: c_int, ...) -> c_int;
    pub fn mmap(addr: *mut c_void, len: usize, prot: c_int, flags: c_int, fd: c_int, off: i64) -> *mut c_void;
}

pub const MS_NOSUID: c_ulong = 2;
pub const MS_NODEV: c_ulong = 4;
pub const MS_NOATIME: c_ulong = 1024;
const RB_AUTOBOOT: c_int = 0x01234567;
const BLKFLSBUF: c_int = 0x1261;
const S_IFBLK: u32 = 0o060000;
const S_IFCHR: u32 = 0o020000;

fn cstr(s: &str) -> CString {
    CString::new(s).unwrap()
}

pub fn mount_fs(src: &str, target: &str, fstype: &str, flags: c_ulong, data: &str) -> io::Result<()> {
    let _ = fs::create_dir_all(target);
    let (s, t, f, d) = (cstr(src), cstr(target), cstr(fstype), cstr(data));
    let r = unsafe { mount(s.as_ptr(), t.as_ptr(), f.as_ptr(), flags, d.as_ptr() as *const c_void) };
    if r == 0 { Ok(()) } else { Err(io::Error::last_os_error()) }
}

pub fn unmount(target: &str) {
    let t = cstr(target);
    unsafe { umount2(t.as_ptr(), 0); }
}

pub fn sync_all() {
    unsafe { sync(); }
}

pub fn reboot_now() -> ! {
    sync_all();
    unsafe { reboot(RB_AUTOBOOT); }
    loop {
        std::thread::sleep(std::time::Duration::from_secs(1));
    }
}

/// Drops the kernel's cached copy of a block device, so a read-back really
/// reads the eMMC.
pub fn flush_block_cache(f: &fs::File) {
    use std::os::unix::io::AsRawFd;
    unsafe { ioctl(f.as_raw_fd(), BLKFLSBUF, 0usize); }
}

fn makedev(major: u64, minor: u64) -> u64 {
    ((major & 0xfffff000) << 32) | ((major & 0xfff) << 8)
        | ((minor & 0xffffff00) << 12) | (minor & 0xff)
}

/// Parses a sysfs uevent file into (MAJOR, MINOR, DEVNAME, PARTNAME).
fn uevent(dir: &Path) -> Option<(u64, u64, String, String)> {
    let text = fs::read_to_string(dir.join("uevent")).ok()?;
    let (mut maj, mut min, mut dev, mut part) = (None, None, String::new(), String::new());
    for line in text.lines() {
        if let Some(v) = line.strip_prefix("MAJOR=") { maj = v.parse().ok(); }
        if let Some(v) = line.strip_prefix("MINOR=") { min = v.parse().ok(); }
        if let Some(v) = line.strip_prefix("DEVNAME=") { dev = v.to_string(); }
        if let Some(v) = line.strip_prefix("PARTNAME=") { part = v.to_string(); }
    }
    Some((maj?, min?, dev, part))
}

/// /dev path for a device in sysfs, creating the node if devtmpfs didn't.
fn node_for(dir: &Path, block: bool) -> Option<PathBuf> {
    let (maj, min, dev, _) = uevent(dir)?;
    if dev.is_empty() { return None; }
    let path = PathBuf::from("/dev").join(&dev);
    if !path.exists() {
        if let Some(parent) = path.parent() { let _ = fs::create_dir_all(parent); }
        let p = cstr(path.to_str()?);
        let kind = if block { S_IFBLK } else { S_IFCHR };
        unsafe { mknod(p.as_ptr(), kind | 0o600, makedev(maj, min)); }
    }
    Some(path)
}

/// Block device of a GPT partition by its name (system, vendor, boot, userdata).
pub fn partition(name: &str) -> io::Result<PathBuf> {
    // Inside Android the named links exist already.
    let byname = PathBuf::from("/dev/block/by-name").join(name);
    if byname.exists() {
        return Ok(byname);
    }
    for e in fs::read_dir("/sys/class/block")? {
        let dir = e?.path();
        if let Some((_, _, _, part)) = uevent(&dir) {
            if part == name {
                if let Some(p) = node_for(&dir, true) {
                    return Ok(p);
                }
            }
        }
    }
    Err(io::Error::new(io::ErrorKind::NotFound, format!("partition {} not found", name)))
}

/// The first framebuffer device, if the kernel has one.
pub fn framebuffer() -> Option<PathBuf> {
    for p in ["/dev/graphics/fb0", "/dev/fb0"] {
        if Path::new(p).exists() { return Some(PathBuf::from(p)); }
    }
    node_for(Path::new("/sys/class/graphics/fb0"), false)
}
