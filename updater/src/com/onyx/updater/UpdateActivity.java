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
import java.util.zip.ZipFile;

/**
 * The "Software updates" page (Settings > Software updates, or the update
 * notification). Checks the latest GitHub release and, if its tag is a higher
 * version than ro.onyx.version, offers "Update now".
 *
 * Installing: a running Android can't overwrite its own system partition, so
 * the download is handed to TWRP with an OpenRecoveryScript
 * (/cache/recovery/openrecoveryscript). TWRP installs the zip without any
 * input and restarts into Android.
 */
public class UpdateActivity extends Activity {

    static final String TAG = Updates.TAG;
    static final int MIN_BATTERY = 30;
    static final long SPARE_BYTES = 200L * 1024 * 1024;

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
        File dir = Updates.PACKAGE.getParentFile();
        if (r.size > 0 && dir.getUsableSpace() < r.size + SPARE_BYTES) {
            showError("Not enough storage", "The update needs "
                    + ((r.size + SPARE_BYTES) / (1024 * 1024)) + " MB free.");
            return;
        }

        setBusy(true);
        mCancelled = false;
        installing(0);
        button(mSecondary, "Cancel", () -> {
            mCancelled = true;
            setBusy(false);
            showAvailable(r);
        });
        new Thread(() -> {
            PowerManager.WakeLock wl = getSystemService(PowerManager.class)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG + ":download");
            wl.acquire(60 * 60 * 1000L);
            try {
                download(r);
                if (mCancelled) {
                    Updates.PARTIAL.delete();
                    return;
                }
                mUi.post(this::flashing);
                checkPackage();
                writeScript();
                Updates.cancelNotification(this);
                Thread.sleep(3000);           // let "Flashing" show before the restart
                // "recovery-update", not "recovery": Android shows a
                // "Factory data reset" box for a plain restart to recovery.
                // Nothing is wiped either way; TWRP only runs the install line.
                getSystemService(PowerManager.class).reboot("recovery-update");   // PowerManager.REBOOT_RECOVERY_UPDATE (hidden API)
            } catch (Exception e) {
                Log.w(TAG, "install failed", e);
                Updates.PARTIAL.delete();
                Updates.PACKAGE.delete();
                Updates.SCRIPT.delete();
                mUi.post(() -> {
                    if (!isDestroyed()) showError("The update couldn't be installed", e.getMessage());
                });
            } finally {
                if (wl.isHeld()) wl.release();
            }
        }, "onyx-install").start();
    }

    private void installing(int percent) {
        mHeadline.setText("Installing");
        mDetail.setText("Downloading the update. Keep the tablet on Wi-Fi.");
        mDetail.setVisibility(View.VISIBLE);
        spinner(false);
        mProgressBox.setVisibility(View.VISIBLE);
        mPercent.setText(percent + "%");
        mBar.setProgress(percent);
        button(mPrimary, null, null);
    }

    private void flashing() {
        // Can't be measured from here: TWRP does the writing after the restart.
        state("Flashing", "Your tablet will restart and finish installing on its own. "
                + "This takes a few minutes. Don't turn it off.");
        spinner(true);
    }

    private void download(Updates.Release r) throws Exception {
        Updates.PACKAGE.delete();
        Updates.PARTIAL.delete();
        HttpURLConnection c = (HttpURLConnection) new URL(r.url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "onyx-updater");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("Download failed: HTTP " + code);
            long total = r.size > 0 ? r.size : c.getContentLengthLong();
            long done = 0;
            int lastPercent = -1;
            try (InputStream in = c.getInputStream();
                 OutputStream out = new FileOutputStream(Updates.PARTIAL)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (mCancelled) return;
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int p = (int) Math.min(100, done * 100 / total);
                        if (p != lastPercent) {
                            lastPercent = p;
                            mUi.post(() -> { if (!mCancelled && !isDestroyed()) installing(p); });
                        }
                    }
                }
            }
            if (total > 0 && done != total) {
                throw new IOException("Download incomplete (" + done + " of " + total + " bytes)");
            }
            if (!Updates.PARTIAL.renameTo(Updates.PACKAGE)) throw new IOException("Couldn't save the update");
            Updates.PACKAGE.setReadable(true, false);
        } finally {
            c.disconnect();
        }
    }

    /** The zip must be an onyx install zip from this project. */
    private static void checkPackage() throws IOException {
        try (ZipFile z = new ZipFile(Updates.PACKAGE)) {
            if (z.getEntry("META-INF/com/google/android/update-binary") == null
                    || z.getEntry("sha256sums.txt") == null
                    || z.getEntry("boot.img") == null) {
                throw new IOException("The release zip isn't a LineageOS onyx install zip.");
            }
        }
    }

    /** Tells TWRP to install the package on its next start, then restart. */
    private static void writeScript() throws IOException {
        try (OutputStream out = new FileOutputStream(Updates.SCRIPT)) {
            out.write(("install " + Updates.PACKAGE.getAbsolutePath() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
        }
    }
}
