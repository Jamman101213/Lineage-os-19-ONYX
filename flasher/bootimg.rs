//! Android boot image (header v0-v2) handling for the flasher.
//!
//! The flasher boot image is the installed boot image with its ramdisk
//! swapped for the flasher's own. The original boot image is also kept at the
//! end of the boot partition, behind a small trailer, so the flasher can put
//! it back without needing /data.

use std::fs::{File, OpenOptions};
use std::io::{self, Read, Seek, SeekFrom, Write};
use std::path::Path;

const MAGIC: &[u8; 8] = b"ANDROID!";
const TRAILER_MAGIC: &[u8; 8] = b"ONYXORIG";
const TRAILER_SIZE: u64 = 4096;

fn err(msg: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::Other, msg.into())
}

fn u32_at(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes(b[off..off + 4].try_into().unwrap())
}

fn put_u32(b: &mut [u8], off: usize, v: u32) {
    b[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

fn align(x: u64, page: u64) -> u64 {
    (x + page - 1) / page * page
}

/// Sections of a boot image, in order.
pub struct BootImage {
    pub header: Vec<u8>,      // one page
    pub page: u64,
    pub version: u32,
    pub kernel: Vec<u8>,
    pub ramdisk: Vec<u8>,
    pub second: Vec<u8>,
    pub recovery_dtbo: Vec<u8>,
    pub dtb: Vec<u8>,
}

impl BootImage {
    /// Parses a boot image from the start of `data`.
    pub fn parse(data: &[u8]) -> io::Result<BootImage> {
        if data.len() < 4096 || &data[..8] != MAGIC {
            return Err(err("boot partition has no Android boot image"));
        }
        let kernel_size = u32_at(data, 8) as u64;
        let ramdisk_size = u32_at(data, 16) as u64;
        let second_size = u32_at(data, 24) as u64;
        let page = u32_at(data, 36) as u64;
        let version = u32_at(data, 40);
        if !(page == 2048 || page == 4096) || version > 2 {
            return Err(err(format!("unsupported boot image (page {}, header v{})", page, version)));
        }
        let (dtbo_size, dtb_size) = match version {
            1 => (u32_at(data, 1632) as u64, 0),
            2 => (u32_at(data, 1632) as u64, u32_at(data, 1648) as u64),
            _ => (0, 0),
        };
        let mut off = page;
        let mut take = |size: u64| -> io::Result<Vec<u8>> {
            let end = off + size;
            if end as usize > data.len() {
                return Err(err("boot image is cut short"));
            }
            let v = data[off as usize..end as usize].to_vec();
            off = align(end, page);
            Ok(v)
        };
        let kernel = take(kernel_size)?;
        let ramdisk = take(ramdisk_size)?;
        let second = take(second_size)?;
        let recovery_dtbo = take(dtbo_size)?;
        let dtb = take(dtb_size)?;
        Ok(BootImage { header: data[..page as usize].to_vec(), page, version, kernel, ramdisk, second, recovery_dtbo, dtb })
    }

    /// Length of the image as stored (all sections, page aligned).
    pub fn len(&self) -> u64 {
        let p = self.page;
        p + align(self.kernel.len() as u64, p) + align(self.ramdisk.len() as u64, p)
            + align(self.second.len() as u64, p) + align(self.recovery_dtbo.len() as u64, p)
            + align(self.dtb.len() as u64, p)
    }

    /// Serialises the image with the section sizes fixed up.
    pub fn build(&self) -> Vec<u8> {
        let mut h = self.header.clone();
        put_u32(&mut h, 8, self.kernel.len() as u32);
        put_u32(&mut h, 16, self.ramdisk.len() as u32);
        put_u32(&mut h, 24, self.second.len() as u32);
        // The id field (a checksum) is left as the original has it: the
        // unlocked bootloader ignores it, and the 18.1 image's id isn't
        // mkbootimg's SHA-1 anyway.
        if self.version >= 1 && !self.recovery_dtbo.is_empty() {
            // recovery_dtbo_offset: where the section now starts in the image.
            let p = self.page;
            let off = p + align(self.kernel.len() as u64, p) + align(self.ramdisk.len() as u64, p)
                + align(self.second.len() as u64, p);
            h[1636..1644].copy_from_slice(&off.to_le_bytes());
        }

        let mut out = Vec::with_capacity(self.len() as usize);
        out.extend_from_slice(&h);
        for s in [&self.kernel, &self.ramdisk, &self.second, &self.recovery_dtbo, &self.dtb] {
            out.extend_from_slice(s);
            let pad = align(out.len() as u64, self.page) as usize - out.len();
            out.extend(std::iter::repeat(0u8).take(pad));
        }
        out
    }
}

fn partition_size(f: &mut File) -> io::Result<u64> {
    f.seek(SeekFrom::End(0))
}

/// Writes `data` at `offset` and checks it by reading it back from the eMMC.
pub fn write_verified(path: &Path, offset: u64, data: &[u8]) -> io::Result<()> {
    {
        let mut f = OpenOptions::new().write(true).open(path)?;
        f.seek(SeekFrom::Start(offset))?;
        f.write_all(data)?;
        f.sync_all()?;
        crate::sys::flush_block_cache(&f);
    }
    let mut f = File::open(path)?;
    crate::sys::flush_block_cache(&f);
    f.seek(SeekFrom::Start(offset))?;
    let mut back = vec![0u8; data.len()];
    f.read_exact(&mut back)?;
    if back != data {
        return Err(err("boot partition read-back does not match"));
    }
    Ok(())
}

/// Puts the flasher into the boot partition: saves the installed boot image
/// at the end of the partition (and returns it), then writes the installed
/// kernel with the flasher ramdisk at the start.
pub fn install_flasher(boot: &Path, flasher_ramdisk: &[u8]) -> io::Result<Vec<u8>> {
    let mut f = File::open(boot)?;
    let size = partition_size(&mut f)?;
    f.seek(SeekFrom::Start(0))?;
    let mut data = vec![0u8; size as usize];
    f.read_exact(&mut data)?;
    drop(f);

    let orig = BootImage::parse(&data)?;
    let orig_len = orig.len();
    let orig_bytes = data[..orig_len as usize].to_vec();
    if orig.ramdisk.len() >= 6 && is_flasher_ramdisk(&orig.ramdisk) {
        return Err(err("the boot partition already holds the flasher"));
    }

    let mut flasher = BootImage::parse(&data)?;
    flasher.ramdisk = flasher_ramdisk.to_vec();
    let image = flasher.build();

    let keep_off = size - TRAILER_SIZE - align(orig_len, 4096);
    if (image.len() as u64) > keep_off {
        return Err(err("boot partition is too small for the flasher and a copy of the boot image"));
    }

    // 1. Copy of the installed boot image + trailer at the end of the partition.
    let mut trailer = vec![0u8; TRAILER_SIZE as usize];
    trailer[..8].copy_from_slice(TRAILER_MAGIC);
    trailer[8..16].copy_from_slice(&keep_off.to_le_bytes());
    trailer[16..24].copy_from_slice(&orig_len.to_le_bytes());
    write_verified(boot, keep_off, &orig_bytes)?;
    write_verified(boot, size - TRAILER_SIZE, &trailer)?;

    // 2. The flasher at the start.
    if let Err(e) = write_verified(boot, 0, &image) {
        let _ = write_verified(boot, 0, &orig_bytes);
        return Err(e);
    }
    Ok(orig_bytes)
}

/// The boot image saved by install_flasher, read from the end of the partition.
pub fn saved_original(boot: &Path) -> io::Result<Vec<u8>> {
    let mut f = File::open(boot)?;
    let size = partition_size(&mut f)?;
    let mut trailer = vec![0u8; TRAILER_SIZE as usize];
    f.seek(SeekFrom::Start(size - TRAILER_SIZE))?;
    f.read_exact(&mut trailer)?;
    if &trailer[..8] != TRAILER_MAGIC {
        return Err(err("no saved boot image in the boot partition"));
    }
    let off = u64::from_le_bytes(trailer[8..16].try_into().unwrap());
    let len = u64::from_le_bytes(trailer[16..24].try_into().unwrap());
    if off + len > size {
        return Err(err("saved boot image trailer is damaged"));
    }
    let mut data = vec![0u8; len as usize];
    f.seek(SeekFrom::Start(off))?;
    f.read_exact(&mut data)?;
    BootImage::parse(&data)?;
    Ok(data)
}

/// Removes the trailer so an old copy is never mistaken for a current one.
pub fn clear_saved(boot: &Path) -> io::Result<()> {
    let mut f = OpenOptions::new().read(true).write(true).open(boot)?;
    let size = partition_size(&mut f)?;
    f.seek(SeekFrom::Start(size - TRAILER_SIZE))?;
    f.write_all(&vec![0u8; TRAILER_SIZE as usize])?;
    f.sync_all()
}

/// True if a (gzip) ramdisk is the flasher's: it carries a marker file.
fn is_flasher_ramdisk(ramdisk: &[u8]) -> bool {
    // build-flasher.sh stores "onyx-flasher" uncompressed in the gzip header's
    // file-name field, so it can be spotted without unpacking.
    ramdisk.len() > 32 && ramdisk[..32].windows(12).any(|w| w == b"onyx-flasher")
}
