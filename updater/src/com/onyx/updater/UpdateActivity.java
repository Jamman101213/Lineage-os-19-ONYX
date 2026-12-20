package com.onyx.updater;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.format.DateFormat;
import android.text.method.LinkMovementMethod;
import android.util.Log;
import android.view.View;
import android.view.animation.LinearInterpolator;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * The "Software updates" page (Settings > Software updates, or the update
 * notification). Checks the latest GitHub release and, if its tag is a higher
 * version than ro.onyx.version, offers "Update now".
 *
 * Installing: a running Android can't overwrite its own system partition, so
 * the images are written by the update flasher (flasher/ in the repo) after a
 * restart. No recovery is involved. See the comment above startInstall().
 */
public class UpdateActivity extends Activity {

    static final String TAG = Updates.TAG;
    static final int MIN_BATTERY = 30;
    static final long SPARE_BYTES = 300L * 1024 * 1024;

    private final Handler mUi = new Handler(Looper.getMainLooper());
    private TextView mHeadline, mDetail, mPercent, mNotesLabel, mNotes;
    private View mProgressBox;
    private ProgressBar mBar;
    private ImageView mSpinner;
    private ObjectAnimator mSpin;
    private Button mPrimary, mSecondary;
    private volatile boolean mCancelled;
    private boolean mBusy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_update);
        if (getResources().getBoolean(R.bool.light_bars)) {
            getWindow().getInsetsController().setSystemBarsAppearance(
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
        mHeadline = findViewById(R.id.headline);
        mDetail = findViewById(R.id.detail);
        mProgressBox = findViewById(R.id.progress_box);
        mPercent = findViewById(R.id.percent);
        mBar = findViewById(R.id.bar);
        mSpinner = findViewById(R.id.spinner);
        // One calm turn every 1.6 s (the stock spinner is much quicker).
        mSpin = ObjectAnimator.ofFloat(mSpinner, View.ROTATION, 0f, 360f);
        mSpin.setDuration(1600);
        mSpin.setRepeatCount(ValueAnimator.INFINITE);
        mSpin.setInterpolator(new LinearInterpolator());
        mNotesLabel = findViewById(R.id.notes_label);
        mNotes = findViewById(R.id.notes);
        mNotes.setMovementMethod(LinkMovementMethod.getInstance());
        mPrimary = findViewById(R.id.primary);
        mSecondary = findViewById(R.id.secondary);
        findViewById(R.id.back).setOnClickListener(v -> onBackPressed());

        Updates.schedulePeriodic(this);
        checkForUpdate();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!mBusy) checkForUpdate();   // opened again from the notification
    }

    @Override
    public void onBackPressed() {
        if (mBusy) return;   // use Cancel while downloading; nothing can stop the flash
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        mCancelled = true;
        super.onDestroy();
    }

    // ---------------------------------------------------------------- screen states

    /** Fills the "Update history" list, newest first. */
    private void showHistory() {
        android.widget.LinearLayout list = findViewById(R.id.history_list);
        list.removeAllViews();
        java.util.List<History.Item> items = History.load(this);
        java.text.DateFormat df = java.text.DateFormat.getDateTimeInstance(
                java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT);
        if (items.isEmpty()) {
            list.addView(historyRow("No updates installed yet", null));
            return;
        }
        for (History.Item it : items) {
            String title;
            String sub = df.format(new Date(it.time));
            if (it.ok) {
                title = it.from.isEmpty() || it.from.equals(it.to)
                        ? "Installed version " + it.to
                        : "Version " + it.from + " \u2192 " + it.to;
                sub += " \u00b7 Installed";
            } else {
                title = "Update to " + (it.tag.isEmpty() ? "a new version" : it.tag) + " failed";
                sub += " \u00b7 Nothing changed" + (it.why.isEmpty() ? "" : ": " + it.why);
            }
            list.addView(historyRow(title, sub));
        }
    }

    private View historyRow(String title, String sub) {
        android.widget.LinearLayout row = new android.widget.LinearLayout(this);
        row.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = Math.round(12 * getResources().getDisplayMetrics().density);
        row.setPadding(0, pad, 0, pad);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(16);
        t.setTextColor(mHeadline.getCurrentTextColor());
        row.addView(t);
        if (sub != null) {
            TextView s2 = new TextView(this);
            s2.setText(sub);
            s2.setTextSize(14);
            s2.setTextColor(mDetail.getCurrentTextColor());
            row.addView(s2);
        }
        return row;
    }

    private void state(String headline, CharSequence detail) {
        showHistory();
        mHeadline.setText(headline);
        mDetail.setText(detail);
        mDetail.setVisibility(detail == null || detail.length() == 0 ? View.GONE : View.VISIBLE);
        mProgressBox.setVisibility(View.GONE);
        spinner(false);
        button(mPrimary, null, null);
        button(mSecondary, null, null);
    }

    private void spinner(boolean on) {
        mSpinner.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on && !mSpin.isStarted()) mSpin.start();
        if (!on) mSpin.cancel();
    }

    private void notes(CharSequence notes) {
        boolean show = notes != null && notes.length() > 0;
        mNotesLabel.setVisibility(show ? View.VISIBLE : View.GONE);
        mNotes.setVisibility(show ? View.VISIBLE : View.GONE);
        mNotes.setText(show ? notes : "");
    }

    private void button(Button b, String text, Runnable action) {
        if (text == null) {
            b.setVisibility(View.GONE);
            return;
        }
        b.setVisibility(View.VISIBLE);
        b.setText(text);
        b.setOnClickListener(v -> action.run());
    }

    private String installedLine() {
        return "Installed: LineageOS 19.1, version " + Updates.installedVersion();
    }

    private void showError(String headline, String message) {
        setBusy(false);
        state(headline, message);
        button(mPrimary, "Try again", this::checkForUpdate);
    }

    private void setBusy(boolean busy) {
        mBusy = busy;
        if (busy) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // ---------------------------------------------------------------- check

    private void checkForUpdate() {
        mCancelled = false;
        state("Checking for updates…", installedLine());
        notes(null);
        spinner(true);
        new Thread(() -> {
            try {
                Updates.Release r = Updates.fetchLatest();
                mUi.post(() -> {
                    if (mCancelled || isDestroyed()) return;
                    showResult(r);
                });
            } catch (Exception e) {
                Log.w(TAG, "check failed", e);
                mUi.post(() -> {
                    if (!mCancelled && !isDestroyed()) {
                        showError("Couldn't check for updates",
                                "Check the Wi-Fi connection and try again.\n\n" + e.getMessage());
                    }
                });
            }
        }, "onyx-check").start();
    }

    private void showResult(Updates.Release r) {
        String checked = "Last checked: " + DateFormat.getTimeFormat(this).format(new Date());
        if (r != null && Updates.isNewer(r)) {
            showAvailable(r);
            return;
        }
        Updates.cancelNotification(this);
        if (r != null && Updates.compareVersions(r.tag, Updates.installedVersion()) > 0) {
            showError("Update can't be installed",
                    "Version " + r.version() + " is out, but the release has no update attached: "
                            + "it needs a .zip, or images named boot.img, vendor.img and/or "
                            + "system.img (or system.img.00, .01, …).");
            return;
        }
        state(r == null ? "No updates published yet" : "Your tablet is up to date",
                installedLine() + "\n" + checked);
        button(mPrimary, "Check for updates", this::checkForUpdate);
    }

    private void showAvailable(Updates.Release r) {
        StringBuilder d = new StringBuilder();
        d.append(installedLine());
        if (r.downloadSize() > 0) {
            d.append("\nDownload size: ").append(r.downloadSize() / (1024 * 1024)).append(" MB");
        }
        d.append("\n\nYour tablet restarts to finish installing. Your apps and files stay.");
        state("Version " + r.version() + " is available", d);
        if (r.name != null && !r.name.trim().isEmpty() && !r.name.trim().equals(r.tag)) {
            mHeadline.setText(r.name.trim());
            mDetail.setText("Version " + r.version() + "\n" + d);
        }
        notes(Updates.formatNotes(this, r));
        button(mPrimary, "Update now", () -> startInstall(r));
    }

    // ---------------------------------------------------------------- install
    //
    // 1. Download the update (Installing, percent): either a release .zip
    //    (this project's TWRP zip, or any zip holding correctly named images),
    //    or images attached to the release directly. The names that count are
    //    boot.img, vendor.img and system.img (or system.img.00, .01, …); any
    //    of them can be left out.
    // 2. Unpack and check them (sha256sums.txt if the zip has one, otherwise
    //    the zip's CRC and the image headers), write the job file.
    // 3. Ask root (init service onyx_update_prepare) to put the flasher into
    //    the boot partition (Flashing, spinner), then restart normally.
    // 4. The flasher backs up, writes and verifies the partitions with its own
    //    progress screen and restarts into the new version. If anything goes
    //    wrong it restores the backup. No recovery is used.

    private void startInstall(Updates.Release r) {
        // Safety checks before anything is downloaded.
        BatteryManager bm = getSystemService(BatteryManager.class);
        int level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        Intent bat = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int plugged = bat == null ? 0 : bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (level < MIN_BATTERY && plugged == 0) {
            showError("Charge your tablet first", "The battery is at " + level
                    + "%. Charge it to at least " + MIN_BATTERY + "% or plug in the charger.");
            return;
        }
        if ("encrypted".equals(Updates.getProp("ro.crypto.state", ""))) {
            showError("Can't update this tablet", "Its storage is encrypted, and the installer "
                    + "can't read encrypted storage. Install the zip with a recovery instead.");
            return;
        }
        // Download + unpacked images + the flasher's backup of system and vendor.
        long need = Math.max(r.downloadSize(), 0) + Updates.IMAGES_ESTIMATE
                + Updates.SYSTEM_PARTITION + Updates.VENDOR_PARTITION + SPARE_BYTES;
        if (Updates.ZIP.getParentFile().getUsableSpace() < need) {
            showError("Not enough storage", "The update needs " + (need / (1024 * 1024))
                    + " MB free while it installs (the download, the unpacked update, and a "
                    + "backup of the current version in case something goes wrong).");
            return;
        }

        setBusy(true);
        mCancelled = false;
        installing(0, "Downloading the update. Keep the tablet on Wi-Fi.");
        button(mSecondary, "Cancel", () -> {
            mCancelled = true;
            setBusy(false);
            showAvailable(r);
        });
        new Thread(() -> {
            PowerManager.WakeLock wl = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":install");
            wl.acquire(60 * 60 * 1000L);
            try {
                Updates.clearUpdate();
                File dir = Updates.UPDATE_DIR;
                if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("Couldn't create " + dir);
                mDoneBytes = 0;
                mTotalBytes = 0;
                mLastPercent = -1;
                java.util.Map<String, Long> images;
                if (r.url != null) {
                    long zipSize = downloadTo(r.url, r.size, Updates.ZIP, r.size + Updates.IMAGES_ESTIMATE);
                    if (mCancelled) { Updates.clearUpdate(); return; }
                    images = unpack(zipSize);
                } else {
                    images = downloadImages(r);
                }
                if (mCancelled) { Updates.clearUpdate(); return; }
                writeJob(r, images);
                mUi.post(() -> {
                    button(mSecondary, null, null);
                    flashing();
                });
                prepareFlasher();
                Updates.cancelNotification(this);
                Thread.sleep(2500);           // let "Flashing" show before the restart
                // A normal restart: the boot partition now starts the flasher.
                getSystemService(PowerManager.class).reboot(null);
            } catch (Exception e) {
                Log.w(TAG, "install failed", e);
                Updates.clearUpdate();
                mUi.post(() -> {
                    if (!isDestroyed()) showError("The update couldn't be installed", e.getMessage());
                });
            } finally {
                if (wl.isHeld()) wl.release();
            }
        }, "onyx-install").start();
    }

    private void installing(int percent, String what) {
        mHeadline.setText("Installing");
        mDetail.setText(what);
        mDetail.setVisibility(View.VISIBLE);
        spinner(false);
        mProgressBox.setVisibility(View.VISIBLE);
        mPercent.setText(percent + "%");
        mBar.setProgress(percent);
        button(mPrimary, null, null);
    }

    private void flashing() {
        // Can't be measured from here: the flasher does the writing after the
        // restart, with its own progress screen.
        state("Flashing", "Your tablet will restart and install the update on its own, "
                + "with a progress screen. This takes about 3 minutes. Don't turn it off.");
        spinner(true);
    }

    /** Shared progress for download + unpack, so one bar fills once. */
    private long mDoneBytes, mTotalBytes;
    private int mLastPercent = -1;

    private void progress(long add, String what) {
        mDoneBytes += add;
        if (mTotalBytes <= 0) return;
        int p = (int) Math.min(100, mDoneBytes * 100 / mTotalBytes);
        if (p != mLastPercent) {
            mLastPercent = p;
            mUi.post(() -> { if (!mCancelled && !isDestroyed()) installing(p, what); });
        }
    }

    /**
     * Downloads `url` to `out` (appending if `append`); returns the bytes
     * written. `total` is the progress total to use if none is set yet.
     */
    private long downloadTo(String url, long expected, File out, long total) throws Exception {
        return downloadTo(url, expected, out, total, false);
    }

    private long downloadTo(String url, long expected, File out, long total, boolean append) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "onyx-updater");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Download failed: HTTP " + code);
            long size = expected > 0 ? expected : c.getContentLengthLong();
            if (mTotalBytes <= 0) mTotalBytes = total > 0 ? total : size;
            long done = 0;
            File part = append ? out : Updates.PARTIAL;
            try (InputStream in = c.getInputStream();
                 FileOutputStream o = new FileOutputStream(part, append)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (mCancelled) return done;
                    o.write(buf, 0, n);
                    done += n;
                    progress(n, "Downloading the update. Keep the tablet on Wi-Fi.");
                }
                o.getFD().sync();
            }
            if (size > 0 && done != size) {
                throw new IOException("Download incomplete (" + done + " of " + size + " bytes)");
            }
            if (!append && !Updates.PARTIAL.renameTo(out)) throw new IOException("Couldn't save the update");
            return done;
        } finally {
            c.disconnect();
        }
    }

    /** Release with images attached directly: download them into the update folder. */
    private java.util.Map<String, Long> downloadImages(Updates.Release r) throws Exception {
        mTotalBytes = r.downloadSize();
        java.util.Map<String, Long> images = new java.util.LinkedHashMap<>();
        for (String name : Updates.IMAGE_NAMES) {
            File out = new File(Updates.UPDATE_DIR, name);
            if (name.equals("system.img") && !r.images.containsKey(name)) {
                // system.img.00, .01, … joined in order (TreeMap keeps them sorted).
                long sum = 0;
                for (java.util.Map.Entry<String, Updates.Asset> e : r.images.entrySet()) {
                    if (!e.getKey().startsWith("system.img.")) continue;
                    sum += downloadTo(e.getValue().url, e.getValue().size, out, 0, true);
                    if (mCancelled) return images;
                }
                if (sum > 0) images.put(name, sum);
                continue;
            }
            Updates.Asset a = r.images.get(name);
            if (a == null) continue;
            images.put(name, downloadTo(a.url, a.size, out, 0));
            if (mCancelled) return images;
        }
        for (java.util.Map.Entry<String, Long> e : images.entrySet()) {
            checkImage(new File(Updates.UPDATE_DIR, e.getKey()), e.getKey());
        }
        return images;
    }

    /** One line of sha256sums.txt: "<sha256>  <name>  <bytes>  <bs>  <count>". */
    private static class Sum {
        String sha;
        long size;
    }

    /**
     * Unpacks boot.img, vendor.img and system.img (whole, or from its parts)
     * from the zip into the update folder and checks them; deletes the zip.
     * Returns the images found, with their sizes.
     */
    private java.util.Map<String, Long> unpack(long zipSize) throws Exception {
        java.util.Map<String, Long> images = new java.util.LinkedHashMap<>();
        try (ZipFile z = new ZipFile(Updates.ZIP)) {
            // sha256sums.txt (this project's zips) is used when present.
            java.util.Map<String, Sum> sums = new java.util.HashMap<>();
            ZipEntry sumsEntry = z.getEntry("sha256sums.txt");
            if (sumsEntry != null) {
                String text = Updates.readAll(z.getInputStream(sumsEntry));
                for (String line : text.split("\n")) {
                    String[] f = line.trim().split("\\s+");
                    if (f.length >= 3) {
                        Sum s = new Sum();
                        s.sha = f[0].toLowerCase();
                        s.size = Long.parseLong(f[2]);
                        sums.put(f[1], s);
                    }
                }
            }
            // What's in the zip, by name.
            java.util.Map<String, java.util.List<ZipEntry>> found = new java.util.LinkedHashMap<>();
            long total = 0;
            for (String name : Updates.IMAGE_NAMES) {
                java.util.List<ZipEntry> parts = new java.util.ArrayList<>();
                ZipEntry whole = z.getEntry(name);
                if (whole != null) {
                    parts.add(whole);
                } else if (name.equals("system.img")) {
                    for (int i = 0; ; i++) {
                        ZipEntry e = z.getEntry(String.format(java.util.Locale.ROOT, "system.img.%02d", i));
                        if (e == null) break;
                        parts.add(e);
                    }
                }
                if (!parts.isEmpty()) {
                    found.put(name, parts);
                    for (ZipEntry e : parts) total += Math.max(e.getSize(), 0);
                }
            }
            if (found.isEmpty()) {
                throw new IOException("The release zip has no images in it. It needs files named "
                        + "boot.img, vendor.img and/or system.img (or system.img.00, .01, …).");
            }
            mTotalBytes = zipSize + total;
            File dir = Updates.UPDATE_DIR;
            if (dir.getUsableSpace() < total + Updates.SYSTEM_PARTITION + Updates.VENDOR_PARTITION + SPARE_BYTES) {
                throw new IOException("Not enough free storage to unpack the update.");
            }
            for (java.util.Map.Entry<String, java.util.List<ZipEntry>> e : found.entrySet()) {
                images.put(e.getKey(), extract(z, e.getValue(), e.getKey(), sums.get(e.getKey())));
                if (mCancelled) return images;
            }
        }
        Updates.ZIP.delete();
        return images;
    }

    /**
     * Joins zip entries into dir/`name`. Checks each entry's CRC, the SHA-256
     * from sha256sums.txt if there is one, and the image header. Returns the size.
     */
    private long extract(ZipFile z, java.util.List<ZipEntry> parts, String name, Sum want) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        File outFile = new File(Updates.UPDATE_DIR, name);
        long written = 0;
        byte[] buf = new byte[1024 * 1024];
        try (FileOutputStream out = new FileOutputStream(outFile)) {
            for (ZipEntry part : parts) {
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                try (InputStream in = z.getInputStream(part)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (mCancelled) return written;
                        out.write(buf, 0, n);
                        sha.update(buf, 0, n);
                        crc.update(buf, 0, n);
                        written += n;
                        progress(n, "Checking the update…");
                    }
                }
                if (part.getCrc() != -1 && crc.getValue() != part.getCrc()) {
                    throw new IOException(part.getName() + " in the release zip is damaged. Try again.");
                }
            }
            out.getFD().sync();
        }
        if (want != null) {
            StringBuilder hex = new StringBuilder();
            for (byte b : sha.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
            if (written != want.size || !hex.toString().equals(want.sha)) {
                throw new IOException(name + " in the release zip is damaged (checksum doesn't match). "
                        + "Try again; if it keeps happening the release file is bad.");
            }
        }
        checkImage(outFile, name);
        return written;
    }

    /** A boot image starts with ANDROID!; system and vendor are ext4. */
    private static void checkImage(File f, String name) throws IOException {
        byte[] head = new byte[2048];
        try (InputStream in = new java.io.FileInputStream(f)) {
            int got = 0;
            while (got < head.length) {
                int n = in.read(head, got, head.length - got);
                if (n < 0) break;
                got += n;
            }
            if (got < head.length) throw new IOException(name + " is too small to be an image.");
        }
        boolean ok = name.equals("boot.img")
                ? new String(head, 0, 8, StandardCharsets.US_ASCII).equals("ANDROID!")
                : (head[1080] & 0xff) == 0x53 && (head[1081] & 0xff) == 0xEF;
        if (!ok) {
            throw new IOException(name + " isn't a " + name.replace(".img", "")
                    + " image. Check the files attached to the release.");
        }
        long limit = name.equals("system.img") ? Updates.SYSTEM_PARTITION
                : name.equals("vendor.img") ? Updates.VENDOR_PARTITION : 32L * 1024 * 1024;
        if (f.length() > limit) throw new IOException(name + " is bigger than its partition.");
    }

    /** The flasher's instructions (boot last), plus what the history needs. */
    private static void writeJob(Updates.Release r, java.util.Map<String, Long> images) throws IOException {
        StringBuilder job = new StringBuilder("version " + r.version().replaceAll("\\s+", "") + "\n");
        for (String[] p : new String[][] {{"vendor", "vendor.img"}, {"system", "system.img"}, {"boot", "boot.img"}}) {
            Long size = images.get(p[1]);
            if (size != null) job.append("flash ").append(p[0]).append(' ').append(p[1]).append(' ').append(size).append('\n');
        }
        writeFile(new File(Updates.UPDATE_DIR, "job"), job.toString());
        writeFile(new File(Updates.UPDATE_DIR, "meta"), "from " + Updates.installedVersion() + "\n"
                + "tag " + r.version() + "\n");
    }

    private static void writeFile(File f, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
    }

    /**
     * Has init's root service put the flasher into the boot partition, and
     * waits for its answer in sys.onyx.update.status.
     */
    private static void prepareFlasher() throws Exception {
        Updates.setProp("sys.onyx.update.status", "waiting");
        Updates.setProp("sys.onyx.update", "idle");
        Updates.setProp("sys.onyx.update", "prepare");
        long until = System.currentTimeMillis() + 120_000;
        while (System.currentTimeMillis() < until) {
            String st = Updates.getProp("sys.onyx.update.status", "");
            if (st.equals("ready")) return;
            if (st.startsWith("error")) {
                throw new IOException("Couldn't set up the installer: " + st.substring(5).trim());
            }
            Thread.sleep(500);
        }
        throw new IOException("The installer didn't answer. Restart the tablet and try again.");
    }
}
