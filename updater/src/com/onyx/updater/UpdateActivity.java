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

    private void state(String headline, CharSequence detail) {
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
                    "Version " + r.version() + " is out, but the release has no .zip file attached.");
            return;
        }
        state(r == null ? "No updates published yet" : "Your tablet is up to date",
                installedLine() + "\n" + checked);
        button(mPrimary, "Check for updates", this::checkForUpdate);
    }

    private void showAvailable(Updates.Release r) {
        StringBuilder d = new StringBuilder();
        d.append(installedLine());
        if (r.size > 0) d.append("\nDownload size: ").append(r.size / (1024 * 1024)).append(" MB");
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
    // 1. Download the release zip (Installing, percent).
    // 2. Unpack boot, vendor and system to /data/ota_package/update and check
    //    each against sha256sums.txt in the zip (Installing, percent).
    // 3. Ask root (init service onyx_update_prepare) to put the flasher into
    //    the boot partition (Flashing, spinner), then restart normally.
    // 4. The flasher writes and verifies the partitions with its own progress
    //    screen and restarts into the new version. No recovery is used.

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
        long need = Math.max(r.size, 0) + Updates.IMAGES_ESTIMATE + SPARE_BYTES;
        if (Updates.ZIP.getParentFile().getUsableSpace() < need) {
            showError("Not enough storage", "The update needs " + (need / (1024 * 1024))
                    + " MB free while it installs.");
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
                long zipSize = download(r);
                if (mCancelled) {
                    Updates.clearUpdate();
                    return;
                }
                unpack(r, zipSize);
                if (mCancelled) {
                    Updates.clearUpdate();
                    return;
                }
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

    /** Downloads the zip; returns its size. */
    private long download(Updates.Release r) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(r.url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "onyx-updater");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Download failed: HTTP " + code);
            long total = r.size > 0 ? r.size : c.getContentLengthLong();
            // Unpacking writes about IMAGES_ESTIMATE more; the real figure
            // replaces the estimate once sha256sums.txt has been read.
            mDoneBytes = 0;
            mLastPercent = -1;
            mTotalBytes = total + Updates.IMAGES_ESTIMATE;
            long done = 0;
            try (InputStream in = c.getInputStream();
                 OutputStream out = new FileOutputStream(Updates.PARTIAL)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (mCancelled) return done;
                    out.write(buf, 0, n);
                    done += n;
                    progress(n, "Downloading the update. Keep the tablet on Wi-Fi.");
                }
            }
            if (total > 0 && done != total) {
                throw new IOException("Download incomplete (" + done + " of " + total + " bytes)");
            }
            if (!Updates.PARTIAL.renameTo(Updates.ZIP)) throw new IOException("Couldn't save the update");
            return done;
        } finally {
            c.disconnect();
        }
    }

    /** One line of sha256sums.txt: "<sha256>  <name>  <bytes>  <bs>  <count>". */
    private static class Sum {
        String sha;
        long size;
    }

    /**
     * Unpacks boot.img, vendor.img and system.img (from its 1 GiB parts) into
     * the update folder, checking each against sha256sums.txt, then writes the
     * job file for the flasher and deletes the zip.
     */
    private void unpack(Updates.Release r, long zipSize) throws Exception {
        File dir = Updates.UPDATE_DIR;
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Couldn't create " + dir);
        try (ZipFile z = new ZipFile(Updates.ZIP)) {
            ZipEntry sumsEntry = z.getEntry("sha256sums.txt");
            if (sumsEntry == null || z.getEntry("boot.img") == null || z.getEntry("vendor.img") == null) {
                throw new IOException("The release zip isn't a LineageOS onyx install zip.");
            }
            java.util.Map<String, Sum> sums = new java.util.HashMap<>();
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
            for (String name : new String[] {"boot.img", "vendor.img", "system.img"}) {
                if (!sums.containsKey(name)) throw new IOException("sha256sums.txt has no line for " + name);
            }
            long images = sums.get("boot.img").size + sums.get("vendor.img").size + sums.get("system.img").size;
            mTotalBytes = zipSize + images;
            if (dir.getUsableSpace() < images + SPARE_BYTES) {
                throw new IOException("Not enough free storage to unpack the update ("
                        + ((images + SPARE_BYTES) / (1024 * 1024)) + " MB needed).");
            }

            extract(z, java.util.Collections.singletonList("vendor.img"), "vendor.img", sums.get("vendor.img"));
            java.util.List<String> parts = new java.util.ArrayList<>();
            for (int i = 0; z.getEntry(String.format(java.util.Locale.ROOT, "system.img.%02d", i)) != null; i++) {
                parts.add(String.format(java.util.Locale.ROOT, "system.img.%02d", i));
            }
            if (parts.isEmpty()) throw new IOException("The release zip has no system image.");
            extract(z, parts, "system.img", sums.get("system.img"));
            extract(z, java.util.Collections.singletonList("boot.img"), "boot.img", sums.get("boot.img"));
            if (mCancelled) return;

            // The flasher writes these in order; boot must be last.
            String job = "version " + r.version().replaceAll("\\s+", "") + "\n"
                    + "flash vendor vendor.img " + sums.get("vendor.img").size + "\n"
                    + "flash system system.img " + sums.get("system.img").size + "\n"
                    + "flash boot boot.img " + sums.get("boot.img").size + "\n";
            try (FileOutputStream out = new FileOutputStream(new File(dir, "job"))) {
                out.write(job.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
        }
        Updates.ZIP.delete();
    }

    /** Joins the zip entries `parts` into dir/`name`, checking size and SHA-256. */
    private void extract(ZipFile z, java.util.List<String> parts, String name, Sum want) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        File outFile = new File(Updates.UPDATE_DIR, name);
        long written = 0;
        byte[] buf = new byte[1024 * 1024];
        try (FileOutputStream out = new FileOutputStream(outFile)) {
            for (String part : parts) {
                try (InputStream in = z.getInputStream(z.getEntry(part))) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (mCancelled) return;
                        out.write(buf, 0, n);
                        sha.update(buf, 0, n);
                        written += n;
                        progress(n, "Checking the update…");
                    }
                }
            }
            out.getFD().sync();
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : sha.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
        if (written != want.size || !hex.toString().equals(want.sha)) {
            throw new IOException(name + " in the release zip is damaged (checksum doesn't match). "
                    + "Try again; if it keeps happening the release file is bad.");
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
