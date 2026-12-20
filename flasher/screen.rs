//! Draws the flasher's progress page on the framebuffer.
//!
//! Text is pre-rendered (tools/render-flasher-text.py, Roboto) into
//! glyphs.bin as 8-bit alpha masks: whole lines for the messages, single
//! characters for the percentage. If there's no framebuffer the flasher still
//! works, it just shows nothing.

use crate::sys;
use std::collections::HashMap;
use std::fs::{self, File, OpenOptions};
use std::os::unix::io::AsRawFd;

static GLYPHS: &[u8] = include_bytes!("glyphs.bin");

const FBIOGET_VSCREENINFO: i32 = 0x4600;
const FBIOPUT_VSCREENINFO: i32 = 0x4601;
const FBIOGET_FSCREENINFO: i32 = 0x4602;
const FBIOPAN_DISPLAY: i32 = 0x4606;
const FBIOBLANK: i32 = 0x4611;
const FB_ACTIVATE_FORCE: u32 = 128;

const BG: u32 = 0x000000;
const TEXT: u32 = 0xffffff;
const DIM: u32 = 0x9e9e9e;
const ACCENT: u32 = 0x4fd8d4;
const TRACK: u32 = 0x2c3a3a;
const ERROR: u32 = 0xff8a80;

#[repr(C)]
#[derive(Default, Clone, Copy)]
struct Bitfield { offset: u32, length: u32, msb_right: u32 }

#[repr(C)]
#[derive(Default, Clone, Copy)]
struct VarInfo {
    xres: u32, yres: u32, xres_virtual: u32, yres_virtual: u32,
    xoffset: u32, yoffset: u32, bits_per_pixel: u32, grayscale: u32,
    red: Bitfield, green: Bitfield, blue: Bitfield, transp: Bitfield,
    nonstd: u32, activate: u32, height: u32, width: u32, accel_flags: u32,
    pixclock: u32, left_margin: u32, right_margin: u32, upper_margin: u32, lower_margin: u32,
    hsync_len: u32, vsync_len: u32, sync: u32, vmode: u32, rotate: u32, colorspace: u32,
    reserved: [u32; 4],
}

#[repr(C)]
#[derive(Clone, Copy)]
struct FixInfo {
    id: [u8; 16], smem_start: u64, smem_len: u32, type_: u32, type_aux: u32, visual: u32,
    xpanstep: u16, ypanstep: u16, ywrapstep: u16, line_length: u32,
    mmio_start: u64, mmio_len: u32, accel: u32, capabilities: u16, reserved: [u16; 2],
}

struct Glyph { w: usize, h: usize, a: &'static [u8] }

struct Fb {
    file: File,
    var: VarInfo,
    map: *mut u8,
    map_len: usize,
    line: usize,
}

pub struct Screen {
    fb: Option<Fb>,
    w: usize,
    h: usize,
    buf: Vec<u32>,
    glyphs: HashMap<&'static str, Glyph>,
    last: Option<(String, i32)>,
    version: String,
}

fn load_glyphs() -> HashMap<&'static str, Glyph> {
    // "OGLY" u16 count, then per entry: u8 key length, key, u16 w, u16 h, w*h alpha bytes.
    let mut m = HashMap::new();
    if GLYPHS.len() < 6 || &GLYPHS[..4] != b"OGLY" { return m; }
    let count = u16::from_le_bytes([GLYPHS[4], GLYPHS[5]]) as usize;
    let mut i = 6;
    for _ in 0..count {
        let kl = GLYPHS[i] as usize;
        let key = std::str::from_utf8(&GLYPHS[i + 1..i + 1 + kl]).unwrap_or("");
        i += 1 + kl;
        let w = u16::from_le_bytes([GLYPHS[i], GLYPHS[i + 1]]) as usize;
        let h = u16::from_le_bytes([GLYPHS[i + 2], GLYPHS[i + 3]]) as usize;
        i += 4;
        m.insert(key, Glyph { w, h, a: &GLYPHS[i..i + w * h] });
        i += w * h;
    }
    m
}

fn open_fb() -> Option<Fb> {
    let path = sys::framebuffer()?;
    let file = OpenOptions::new().read(true).write(true).open(&path).ok()?;
    let fd = file.as_raw_fd();
    let mut var = VarInfo::default();
    let mut fix: FixInfo = unsafe { std::mem::zeroed() };
    unsafe {
        if sys::ioctl(fd, FBIOGET_VSCREENINFO, &mut var as *mut VarInfo) != 0 { return None; }
        if sys::ioctl(fd, FBIOGET_FSCREENINFO, &mut fix as *mut FixInfo) != 0 { return None; }
        sys::ioctl(fd, FBIOBLANK, 0usize); // unblank
    }
    if var.bits_per_pixel != 32 && var.bits_per_pixel != 16 { return None; }
    // Show the first buffer.
    var.xoffset = 0;
    var.yoffset = 0;
    var.activate = FB_ACTIVATE_FORCE;
    unsafe { sys::ioctl(fd, FBIOPUT_VSCREENINFO, &mut var as *mut VarInfo); }
    let line = if fix.line_length > 0 { fix.line_length as usize } else { (var.xres_virtual * var.bits_per_pixel / 8) as usize };
    let map_len = if fix.smem_len > 0 { fix.smem_len as usize } else { line * var.yres_virtual as usize };
    let map = unsafe { sys::mmap(std::ptr::null_mut(), map_len, 3 /*RW*/, 1 /*SHARED*/, fd, 0) };
    if map as isize == -1 || map.is_null() { return None; }
    Some(Fb { file, var, map: map as *mut u8, map_len, line })
}

/// Turns the backlight on (the kernel leaves it to userspace).
fn backlight_on() {
    let mut dirs = vec![std::path::PathBuf::from("/sys/class/leds/lcd-backlight")];
    if let Ok(entries) = fs::read_dir("/sys/class/backlight") {
        dirs.extend(entries.flatten().map(|e| e.path()));
    }
    for d in dirs {
        if let Ok(max) = fs::read_to_string(d.join("max_brightness")) {
            let v = (max.trim().parse::<u32>().unwrap_or(255) * 3 / 5).max(1);
            let _ = fs::write(d.join("brightness"), v.to_string());
        }
    }
}

impl Screen {
    pub fn open() -> Screen {
        let fb = open_fb();
        if fb.is_some() { backlight_on(); }
        let (w, h) = match &fb { Some(f) => (f.var.xres as usize, f.var.yres as usize), None => (800, 1280) };
        Screen { fb, w, h, buf: vec![BG; w * h], glyphs: load_glyphs(), last: None, version: String::new() }
    }

    /// True if there's a framebuffer to draw on, with its size.
    pub fn describe(&self) -> String {
        match &self.fb {
            Some(f) => format!("screen {}x{} {}bpp", f.var.xres, f.var.yres, f.var.bits_per_pixel),
            None => "no screen found".to_string(),
        }
    }

    /// Small all-caps line under the title, e.g. "VERSION 1.1".
    pub fn set_version(&mut self, v: &str) {
        self.version = if v.is_empty() { String::new() } else { format!("VERSION {}", v.to_uppercase()) };
        self.last = None;
    }

    fn fill_rect(&mut self, x: i64, y: i64, w: i64, h: i64, color: u32) {
        let (x0, y0) = (x.max(0) as usize, y.max(0) as usize);
        let x1 = ((x + w).max(0) as usize).min(self.w);
        let y1 = ((y + h).max(0) as usize).min(self.h);
        for yy in y0..y1 {
            for xx in x0..x1 {
                self.buf[yy * self.w + xx] = color;
            }
        }
    }

    fn blit(&mut self, key: &str, x: i64, y: i64, color: u32) -> i64 {
        let Some(g) = self.glyphs.get(key) else { return 0 };
        let (gw, gh, a) = (g.w, g.h, g.a);
        for gy in 0..gh {
            let yy = y + gy as i64;
            if yy < 0 || yy as usize >= self.h { continue; }
            for gx in 0..gw {
                let xx = x + gx as i64;
                if xx < 0 || xx as usize >= self.w { continue; }
                let al = a[gy * gw + gx] as u32;
                if al == 0 { continue; }
                let p = &mut self.buf[yy as usize * self.w + xx as usize];
                *p = blend(*p, color, al);
            }
        }
        gw as i64
    }

    fn width_of(&self, key: &str) -> i64 {
        self.glyphs.get(key).map(|g| g.w as i64).unwrap_or(0)
    }

    fn centered(&mut self, key: &str, y: i64, color: u32) {
        let x = (self.w as i64 - self.width_of(key)) / 2;
        self.blit(key, x, y, color);
    }

    /// Draws the page: `title` is a glyph key ("flashing", "verifying", ...),
    /// `percent` 0-100 or -1 for none. Skips redraws that would look the same.
    pub fn show(&mut self, title: &str, percent: i32, error: bool) {
        let state = (title.to_string(), percent);
        if self.last.as_ref() == Some(&state) { return; }
        self.last = Some(state);

        let (w, h) = (self.w as i64, self.h as i64);
        self.buf.iter_mut().for_each(|p| *p = BG);
        let title_y = h * 37 / 100;
        self.centered(title, title_y, if error { ERROR } else { TEXT });
        if !self.version.is_empty() {
            let keys: Vec<String> = self.version.chars().map(|c| format!("s{}", c)).collect();
            let total: i64 = keys.iter().map(|k| self.width_of(k)).sum();
            let mut x = (w - total) / 2;
            let y = title_y + self.glyphs.get(title).map(|g| g.h as i64).unwrap_or(50) + h / 160;
            for k in &keys {
                x += self.blit(k, x, y, DIM);
            }
        }

        if percent >= 0 {
            let text = format!("{}%", percent.min(100));
            let total: i64 = text.chars().map(|c| self.width_of(&format!("c{}", c))).sum();
            let mut x = (w - total) / 2;
            let y = title_y + h * 9 / 100;
            for c in text.chars() {
                x += self.blit(&format!("c{}", c), x, y, TEXT);
            }
            let bar_w = w * 64 / 100;
            let bar_h = (h / 160).max(6);
            let bx = (w - bar_w) / 2;
            let by = y + h * 15 / 100;
            self.fill_rect(bx, by, bar_w, bar_h, TRACK);
            self.fill_rect(bx, by, bar_w * percent.min(100) as i64 / 100, bar_h, ACCENT);
        }
        let note = if error { "note_error" } else { "note_keep_on" };
        self.centered(note, h * 88 / 100, DIM);
        self.present();
    }

    fn present(&mut self) {
        let Some(fb) = &mut self.fb else { return };
        let v = fb.var;
        let bpp = (v.bits_per_pixel / 8) as usize;
        let rows = (self.h).min(v.yres as usize);
        for y in 0..rows {
            let row = (v.yoffset as usize + y) * fb.line;
            for x in 0..self.w.min(v.xres as usize) {
                let c = self.buf[y * self.w + x];
                let (r, g, b) = ((c >> 16) & 0xff, (c >> 8) & 0xff, c & 0xff);
                let off = row + (v.xoffset as usize + x) * bpp;
                if off + bpp > fb.map_len { continue; }
                unsafe {
                    if bpp == 4 {
                        let px = (scale(r, v.red.length) << v.red.offset)
                            | (scale(g, v.green.length) << v.green.offset)
                            | (scale(b, v.blue.length) << v.blue.offset)
                            | if v.transp.length > 0 { ((1u32 << v.transp.length) - 1) << v.transp.offset } else { 0 };
                        (fb.map.add(off) as *mut u32).write_unaligned(px);
                    } else {
                        let px = ((scale(r, v.red.length) << v.red.offset)
                            | (scale(g, v.green.length) << v.green.offset)
                            | (scale(b, v.blue.length) << v.blue.offset)) as u16;
                        (fb.map.add(off) as *mut u16).write_unaligned(px);
                    }
                }
            }
        }
        let mut var = fb.var;
        unsafe { sys::ioctl(fb.file.as_raw_fd(), FBIOPAN_DISPLAY, &mut var as *mut VarInfo); }
    }
}

fn scale(v: u32, bits: u32) -> u32 {
    if bits >= 8 { v << (bits - 8) } else { v >> (8 - bits) }
}

fn blend(bg: u32, fg: u32, a: u32) -> u32 {
    let mix = |s: u32| {
        let b = (bg >> s) & 0xff;
        let f = (fg >> s) & 0xff;
        ((f * a + b * (255 - a)) / 255) << s
    };
    mix(16) | mix(8) | mix(0)
}
