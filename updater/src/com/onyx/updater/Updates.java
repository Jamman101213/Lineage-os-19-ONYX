package com.onyx.updater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.TypedArray;
import android.text.Html;
import android.text.style.BulletSpan;
import android.text.style.QuoteSpan;
import android.text.Spanned;
import android.text.SpannableStringBuilder;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Shared by the update page, the background check and the boot receiver. */
final class Updates {

    static final String TAG = "OnyxUpdater";

    /** Latest release of the repo. Override for testing with persist.sys.onyx.updater.api. */
    static final String DEFAULT_API =
            "https://api.github.com/repos/Jamman101213/Lineage-os-19-ONYX/releases/latest";
    static final String API_PROP = "persist.sys.onyx.updater.api";
    /** Installed version, set in /system/build.prop by the image build. */
    static final String VERSION_PROP = "ro.onyx.version";

    /** The downloaded release zip (deleted once unpacked). */
    static final File ZIP = new File("/data/ota_package/onyx-update.zip");
    static final File PARTIAL = new File("/data/ota_package/onyx-update.zip.part");
    /** Unpacked images, the job file, and the flasher's result and log. */
    static final File UPDATE_DIR = new File("/data/ota_package/update");
    /** Space for the unpacked images before their real size is known. */
    static final long IMAGES_ESTIMATE = 3500L * 1024 * 1024;
    static final int RESULT_NOTIFICATION_ID = 2;

    static final int JOB_PERIODIC = 1;
    static final int JOB_BOOT = 2;
    static final long CHECK_EVERY_MS = 3 * 60 * 60 * 1000L;

    static final String CHANNEL = "updates";
    static final int NOTIFICATION_ID = 1;

    private Updates() {}

    /** What the latest release offers. */
    static class Release {
        String tag;
        String name;
        String notesHtml;   // GitHub's rendering of the release text
        String notesText;   // the release text as written (Markdown)
        String url;         // first .zip asset, if any
        long size;
        /** Image assets by name (boot.img, vendor.img, system.img, system.img.00…). */
        java.util.Map<String, Asset> images = new java.util.TreeMap<>();

        String version() { return clean(tag); }

        /** True if there's something to install: a zip, or correctly named images. */
        boolean installable() { return url != null || !images.isEmpty(); }

        /** Bytes to download. */
        long downloadSize() {
            if (url != null) return size;
            long t = 0;
            for (Asset a : images.values()) t += Math.max(a.size, 0);
            return t;
        }
    }

    static class Asset {
        String url;
        long size;
    }

    /** Image names an update may carry. system.img may also come as system.img.00, .01, … */
    static final String[] IMAGE_NAMES = {"boot.img", "vendor.img", "system.img"};

    static boolean isImageName(String n) {
        return n.equals("boot.img") || n.equals("vendor.img") || n.equals("system.img")
                || n.matches("system\\.img\\.\\d\\d");
    }

    /** Partition sizes on onyx, for the space needed by the flasher's backup. */
    static final long SYSTEM_PARTITION = 3221225472L;
    static final long VENDOR_PARTITION = 234881024L;

    static String installedVersion() {
        return getProp(VERSION_PROP, "0");
    }

    /** True if the release is a newer version than the installed one and has a zip. */
    static boolean isNewer(Release r) {
        return r != null && r.installable() && compareVersions(r.tag, installedVersion()) > 0;
    }

    // ------------------------------------------------------------ GitHub

    /** Returns the latest release, or null if the repo has none. */
    static Release fetchLatest() throws Exception {
        String api = getProp(API_PROP, "");
        if (api.isEmpty()) api = DEFAULT_API;
        HttpURLConnection c = (HttpURLConnection) new URL(api).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(15000);
        // "full" gives both the Markdown text and GitHub's HTML rendering of it.
        c.setRequestProperty("Accept", "application/vnd.github.full+json");
        c.setRequestProperty("User-Agent", "onyx-updater");
        try {
            int code = c.getResponseCode();
            if (code == 404) return null;
            if (code != 200) throw new IOException("GitHub answered HTTP " + code);
            JSONObject json = new JSONObject(readAll(c.getInputStream()));
            Release r = new Release();
            r.tag = json.getString("tag_name");
            r.name = json.optString("name", "");
            r.notesHtml = json.optString("body_html", "");
            r.notesText = json.optString("body", "");
            JSONArray assets = json.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    String n = a.getString("name");
                    if (n.toLowerCase().endsWith(".zip") && r.url == null) {
                        r.url = a.getString("browser_download_url");
                        r.size = a.optLong("size", -1);
                    } else if (isImageName(n)) {
                        Asset as = new Asset();
                        as.url = a.getString("browser_download_url");
                        as.size = a.optLong("size", -1);
                        r.images.put(n, as);
                    }
                }
            }
            return r;
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------ release notes

    /** The release text with its formatting (bold, italic, headings, lists, links…). */
    static CharSequence formatNotes(Context ctx, Release r) {
        String html = r.notesHtml;
        if (html == null || html.trim().isEmpty()) {
            if (r.notesText == null || r.notesText.trim().isEmpty()) return "";
            html = markdownToHtml(r.notesText);
        }
        // Blank line between paragraphs, headings, lists and quotes; single
        // line between list items.
        Spanned s = Html.fromHtml(fixHtml(html), Html.FROM_HTML_SEPARATOR_LINE_BREAK_LIST_ITEM);
        SpannableStringBuilder b = new SpannableStringBuilder(s);
        styleSpans(ctx, b);
        while (b.length() > 0 && Character.isWhitespace(b.charAt(b.length() - 1))) {
            b.delete(b.length() - 1, b.length());
        }
        while (b.length() > 0 && Character.isWhitespace(b.charAt(0))) {
            b.delete(0, 1);
        }
        return b;
    }

    /** Roomier bullets and accent-coloured quote bars than Html's defaults. */
    private static void styleSpans(Context ctx, SpannableStringBuilder b) {
        float d = ctx.getResources().getDisplayMetrics().density;
        TypedArray a = ctx.obtainStyledAttributes(new int[] {
                android.R.attr.textColorPrimary, android.R.attr.colorAccent});
        int text = a.getColor(0, 0xff000000);
        int accent = a.getColor(1, 0xff008080);
        a.recycle();
        for (BulletSpan old : b.getSpans(0, b.length(), BulletSpan.class)) {
            swap(b, old, new BulletSpan(Math.round(14 * d), text, Math.round(3 * d)));
        }
        for (QuoteSpan old : b.getSpans(0, b.length(), QuoteSpan.class)) {
            swap(b, old, new QuoteSpan(accent, Math.round(4 * d), Math.round(12 * d)));
        }
    }

    private static void swap(SpannableStringBuilder b, Object old, Object span) {
        int start = b.getSpanStart(old), end = b.getSpanEnd(old), flags = b.getSpanFlags(old);
        b.removeSpan(old);
        b.setSpan(span, start, end, flags);
    }

    /** Turns GitHub HTML into the tags Android's Html class understands. */
    static String fixHtml(String html) {
        String h = html;
        // Code blocks: keep line breaks, monospace.
        Matcher pre = Pattern.compile("(?s)<pre[^>]*>(.*?)</pre>").matcher(h);
        StringBuffer sb = new StringBuffer();
        while (pre.find()) {
            String body = pre.group(1).replaceAll("(?s)</?code[^>]*>", "")
                    .replace("\n", "<br>");
            pre.appendReplacement(sb, Matcher.quoteReplacement("<p><tt>" + body + "</tt></p>"));
        }
        pre.appendTail(sb);
        h = sb.toString();
        h = h.replaceAll("<code[^>]*>", "<tt>").replace("</code>", "</tt>");
        // Numbered lists: Html only draws bullets, so write the numbers in.
        Matcher ol = Pattern.compile("(?s)<ol[^>]*>(.*?)</ol>").matcher(h);
        sb = new StringBuffer();
        while (ol.find()) {
            Matcher li = Pattern.compile("(?s)<li[^>]*>(.*?)</li>").matcher(ol.group(1));
            StringBuilder items = new StringBuilder("<p>");
            int n = 1;
            while (li.find()) {
                items.append(n++).append(". ").append(li.group(1).replaceAll("</?p[^>]*>", ""))
                        .append("<br>");
            }
            items.append("</p>");
            ol.appendReplacement(sb, Matcher.quoteReplacement(items.toString()));
        }
        ol.appendTail(sb);
        h = sb.toString();
        // Task lists, images, horizontal rules.
        h = h.replaceAll("<input[^>]*checked[^>]*>", "\u2611 ")
                .replaceAll("<input[^>]*>", "\u2610 ")
                .replaceAll("<img[^>]*>", "")
                .replaceAll("<hr[^>]*>", "<br>");
        // Paragraphs inside list items make big gaps.
        h = h.replaceAll("(?s)<li>\\s*<p[^>]*>(.*?)</p>\\s*</li>", "<li>$1</li>");
        return h;
    }

    /**
     * Small Markdown renderer, used only if GitHub didn't send HTML:
     * headings, bold, italic, strikethrough, code, links, lists, quotes.
     */
    static String markdownToHtml(String md) {
        StringBuilder out = new StringBuilder();
        String list = null;
        for (String raw : md.replace("\r", "").split("\n")) {
            String line = raw.trim();
            String item = null, kind = null;
            Matcher m;
            if ((m = Pattern.compile("^[-*+]\\s+(.*)").matcher(line)).matches()) {
                item = m.group(1); kind = "ul";
            } else if ((m = Pattern.compile("^\\d+[.)]\\s+(.*)").matcher(line)).matches()) {
                item = m.group(1); kind = "ol";
            }
            if (list != null && !list.equals(kind)) {
                out.append("</").append(list).append(">");
                list = null;
            }
            if (item != null) {
                if (list == null) {
                    out.append("<").append(kind).append(">");
                    list = kind;
                }
                out.append("<li>").append(inline(item)).append("</li>");
                continue;
            }
            if (line.isEmpty()) {
                continue;
            }
            if ((m = Pattern.compile("^(#{1,6})\\s+(.*?)\\s*#*$").matcher(line)).matches()) {
                int level = m.group(1).length();
                out.append("<h").append(level).append(">").append(inline(m.group(2)))
                        .append("</h").append(level).append(">");
            } else if (line.startsWith(">")) {
                out.append("<blockquote>").append(inline(line.substring(1).trim())).append("</blockquote>");
            } else if (line.matches("^([-*_])\\s*(\\1\\s*){2,}$")) {
                out.append("<br>");
            } else {
                out.append("<p>").append(inline(line)).append("</p>");
            }
        }
        if (list != null) out.append("</").append(list).append(">");
        return out.toString();
    }

    private static String inline(String s) {
        String h = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        h = h.replaceAll("`([^`]+)`", "<tt>$1</tt>");
        h = h.replaceAll("\\*\\*\\*(.+?)\\*\\*\\*", "<b><i>$1</i></b>");
        h = h.replaceAll("\\*\\*(.+?)\\*\\*", "<b>$1</b>");
        h = h.replaceAll("__(.+?)__", "<b>$1</b>");
        h = h.replaceAll("(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])", "<i>$1</i>");
        h = h.replaceAll("(?<!\\w)_(?!\\s)(.+?)(?<!\\s)_(?!\\w)", "<i>$1</i>");
        h = h.replaceAll("~~(.+?)~~", "<del>$1</del>");
        h = h.replaceAll("\\[([^\\]]+)\\]\\((https?://[^)\\s]+)\\)", "<a href=\"$2\">$1</a>");
        return h;
    }

    // ------------------------------------------------------------ background checks

    /** Checks every 3 hours when online. Leaves an existing schedule alone. */
    static void schedulePeriodic(Context ctx) {
        JobScheduler js = ctx.getSystemService(JobScheduler.class);
        JobInfo current = js.getPendingJob(JOB_PERIODIC);
        if (current != null && current.getIntervalMillis() == CHECK_EVERY_MS) return;
        js.schedule(new JobInfo.Builder(JOB_PERIODIC, new ComponentName(ctx, UpdateCheckJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(CHECK_EVERY_MS)
                .setPersisted(true)
                .build());
    }

    /** One check as soon as there's a network connection (used at boot). */
    static void scheduleSoon(Context ctx) {
        ctx.getSystemService(JobScheduler.class).schedule(
                new JobInfo.Builder(JOB_BOOT, new ComponentName(ctx, UpdateCheckJob.class))
                        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                        .build());
    }

    /** Runs a check and shows or clears the notification. Call off the main thread. */
    static void backgroundCheck(Context ctx) {
        if (PARTIAL.exists() || ZIP.exists() || new File(UPDATE_DIR, "job").exists()) return;   // an install is under way
        try {
            Release r = fetchLatest();
            if (isNewer(r)) {
                notifyAvailable(ctx, r);
            } else {
                cancelNotification(ctx);
            }
        } catch (Exception e) {
            Log.w(TAG, "background check failed", e);
        }
    }

    static void notifyAvailable(Context ctx, Release r) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                ctx.getString(R.string.channel_name), NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(ctx.getString(R.string.channel_description));
        nm.createNotificationChannel(ch);

        Intent open = new Intent(ctx, UpdateActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentTitle("System update available")
                .setContentText("LineageOS version " + r.version() + " is ready to install. Tap to update.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SYSTEM)
                .build();
        nm.notify(NOTIFICATION_ID, n);
    }

    /** After a restart: reports what the flasher did, adds it to the history,
     *  and deletes the update files. */
    static void finishUpdate(Context ctx) {
        String result = readSmall(new File(UPDATE_DIR, "result"));
        String meta = readSmall(new File(UPDATE_DIR, "meta"));
        File log = new File(UPDATE_DIR, "flasher.log");
        if (log.exists()) log.renameTo(new File(UPDATE_DIR.getParentFile(), "last-update.log"));
        if (result != null) {
            String from = metaValue(meta, "from");
            String tag = metaValue(meta, "tag");
            // The version the tablet is really on now, not what the release said.
            String now = installedVersion();
            if (result.startsWith("ok")) {
                History.add(ctx, from, now, tag, true, "");
                notifyResult(ctx, "LineageOS updated", "Your tablet is now on version " + now + ".");
            } else {
                String why = result.replaceFirst("^failed", "").trim();
                History.add(ctx, from, now, tag, false, why);
                notifyResult(ctx, "Update couldn't be installed",
                        "Nothing was changed: your tablet is still on version " + now + ". " + why);
            }
        }
        clearUpdate();
    }

    private static String readSmall(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAll(in).trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static String metaValue(String meta, String key) {
        if (meta == null) return "";
        for (String line : meta.split("\n")) {
            if (line.startsWith(key + " ")) return line.substring(key.length() + 1).trim();
        }
        return "";
    }

    /** Deletes the download and unpacked images. */
    static void clearUpdate() {
        PARTIAL.delete();
        ZIP.delete();
        File[] files = UPDATE_DIR.listFiles();
        if (files != null) for (File f : files) f.delete();
        UPDATE_DIR.delete();
    }

    private static void notifyResult(Context ctx, String title, String text) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                ctx.getString(R.string.channel_name), NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(ctx.getString(R.string.channel_description));
        nm.createNotificationChannel(ch);
        PendingIntent pi = PendingIntent.getActivity(ctx, 1,
                new Intent(ctx, UpdateActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(RESULT_NOTIFICATION_ID, new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_system_update)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build());
    }

    static void cancelNotification(Context ctx) {
        ctx.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    // ------------------------------------------------------------ helpers

    /** Compares versions like "1", "1.0", "v1.1". Missing parts count as 0, so 1 == 1.0. */
    static int compareVersions(String a, String b) {
        int[] x = parseVersion(a), y = parseVersion(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int xi = i < x.length ? x[i] : 0;
            int yi = i < y.length ? y[i] : 0;
            if (xi != yi) return Integer.compare(xi, yi);
        }
        return 0;
    }

    static int[] parseVersion(String v) {
        String[] parts = clean(v).split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String digits = parts[i].replaceAll("^(\\d*).*$", "$1");
            out[i] = digits.isEmpty() ? 0 : Integer.parseInt(digits);
        }
        return out;
    }

    static String clean(String tag) {
        String t = tag == null ? "" : tag.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        return t;
    }

    static void setProp(String key, String value) throws Exception {
        Class<?> sp = Class.forName("android.os.SystemProperties");
        sp.getMethod("set", String.class, String.class).invoke(null, key, value);
    }

    static String getProp(String key, String def) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            return (String) sp.getMethod("get", String.class, String.class).invoke(null, key, def);
        } catch (Exception e) {
            return def;
        }
    }

    static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }
}
