package com.clipgrab.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.graphics.Color;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.content.FileProvider;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.YoutubeDLResponse;

import kotlin.Unit;
import kotlin.jvm.functions.Function3;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** On-phone YouTube engine: runs a real yt-dlp + ffmpeg on the device (uses the phone's own IP). */
public class YtNative {
  private static class Job {
    volatile String state = "running", stage = "Starting…", error = null, result = null;
    volatile String uri = null, name = null, mime = null;
    volatile float pct = 0;
    volatile long eta = 0, size = 0;
    volatile boolean cancelled = false;
  }

  private final Context ctx;
  private final Map<String, Job> jobs = new HashMap<>();
  private final ExecutorService pool = Executors.newFixedThreadPool(3);

  /** Keeps the downloads alive in the background (foreground service + wake lock). Optional: does nothing if the class isn't there. */
  private void svc(boolean on) {
    try {
      Class<?> c = Class.forName("com.clipgrab.app.DlService");
      c.getMethod(on ? "hold" : "release", android.content.Context.class).invoke(null, ctx);
    } catch (Throwable ignore) {}
  }
  private boolean inited = false;
  private volatile String ffErr = null;   // why ffmpeg could not start (shown in error details)
  private volatile String initErr = null;
  private volatile boolean ffTested = false, ffOk = false;

  private Activity act;
  public YtNative(Context c) { ctx = c.getApplicationContext(); act = c instanceof Activity ? (Activity) c : null; }

  private synchronized void ensureInit() throws Exception {
    if (inited) return;
    YoutubeDL.getInstance().init(ctx);
    try { FFmpeg.getInstance().init(ctx); } catch (Throwable t) { ffErr = shorten(t); }
    try { repairFfmpeg(); } catch (Throwable t) { if (ffErr == null) ffErr = "ffmpeg check: " + shorten(t); }
    inited = true;
  }

  /* ---------- ffmpeg repair: library 0.18.1 ships ffmpeg without libc++_shared.so, so it can't start ---------- */
  private static File findLibDir(File d, int depth) {
    if (d == null || depth > 8) return null;
    File[] fs = d.listFiles();
    if (fs == null) return null;
    for (File f : fs) {
      String n = f.getName();
      if (f.isFile() && (n.startsWith("librubberband.so") || n.startsWith("libavcodec.so"))) return d;
    }
    for (File f : fs) {
      if (f.isDirectory()) { File r = findLibDir(f, depth + 1); if (r != null) return r; }
    }
    return null;
  }

  private static void copyFile(File a, File b) throws Exception {
    try (InputStream in = new FileInputStream(a); OutputStream out = new java.io.FileOutputStream(b)) {
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
    b.setReadable(true, false);
  }

  /** null = could not test, "" = ffmpeg runs fine, anything else = the reason it doesn't run. */
  private String ffTest(File libDir, File natDir) {
    try {
      File bin = new File(natDir, "libffmpeg.so");
      if (!bin.exists()) return null;
      ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), "-version");
      pb.redirectErrorStream(true);
      pb.environment().put("LD_LIBRARY_PATH", (libDir != null ? libDir.getAbsolutePath() + ":" : "") + natDir.getAbsolutePath());
      final Process p = pb.start();
      Thread killer = new Thread(() -> { try { Thread.sleep(8000); p.destroy(); } catch (InterruptedException ignore) {} });
      killer.setDaemon(true);
      killer.start();
      StringBuilder sb = new StringBuilder();
      try (InputStream in = p.getInputStream()) {
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) > 0 && sb.length() < 600) sb.append(new String(b, 0, n, "UTF-8"));
      }
      int rc = p.waitFor();
      killer.interrupt();
      return rc == 0 ? "" : sb.toString().replace('\n', ' ').trim();
    } catch (Throwable t) { return null; }
  }

  private void repairFfmpeg() throws Exception {
    File nat = new File(ctx.getApplicationInfo().nativeLibraryDir);
    File libcpp = new File(nat, "libc++_shared.so");
    File root = new File(ctx.getNoBackupFilesDir(), "youtubedl-android");
    File dir = findLibDir(root, 0);
    if (dir == null) dir = findLibDir(ctx.getFilesDir(), 0);
    if (dir == null) { File c = new File(root, "packages/ffmpeg/usr/lib"); if (c.isDirectory()) dir = c; }
    if (dir != null && libcpp.exists() && !dir.equals(nat)) {
      File dst = new File(dir, "libc++_shared.so");
      if (!dst.exists() || dst.length() != libcpp.length()) copyFile(libcpp, dst);
    }
    String r = ffTest(dir, nat);
    ffTested = r != null;
    ffOk = r != null && r.isEmpty();
    if (r != null && !r.isEmpty()) ffErr = ("ffmpeg: " + r).substring(0, Math.min(200, r.length() + 8));
  }

  @JavascriptInterface
  public void warm() {
    pool.execute(() -> {
      try { ensureInit(); } catch (Throwable t) { initErr = shorten(t); return; }
      // keep yt-dlp fresh in the background (at most once a day) so a failing link never has to wait for an update
      try {
        android.content.SharedPreferences sp = ctx.getSharedPreferences("clipgrab_yt", Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        if (now - sp.getLong("upd", 0) > 86400000L) {
          Thread.sleep(20000);
          doUpdate();
          autoUpdated = true;
          sp.edit().putLong("upd", now).apply();
        }
      } catch (Throwable ignore) {}
    });
  }

  @JavascriptInterface
  public String diag() {
    JSONObject o = new JSONObject();
    try {
      o.put("ready", inited);
      o.put("ffmpeg", ffOk ? "ok" : ffTested ? "fail" : "unknown");
      o.put("err", ffErr == null ? "" : ffErr);
      o.put("initErr", initErr == null ? "" : initErr);
      boolean mux = true;
      try { Class.forName(MUX); } catch (Throwable t) { mux = false; }
      o.put("mux", mux);
    } catch (Exception ignore) {}
    return o.toString();
  }

  private String newJob() {
    String id = UUID.randomUUID().toString().substring(0, 12);
    synchronized (jobs) { jobs.put(id, new Job()); }
    return id;
  }

  private Job job(String id) { synchronized (jobs) { return jobs.get(id); } }

  private static String shorten(Throwable e) {
    String m = String.valueOf(e.getMessage());
    m = m.replace('\n', ' ');
    return m.length() > 300 ? m.substring(m.length() - 300) : m;
  }

  private String withFf(Throwable e) {
    String m = shorten(e);
    return ffErr != null && m.toLowerCase().contains("ffmpeg") ? m + " [ffmpeg did not start: " + ffErr + "]" : m;
  }

  private static final Function3<Float, Long, String, Unit> NOOP = (p, e, l) -> Unit.INSTANCE;


  /* ---------- robust execution: client fallbacks + one-time auto-update to nightly yt-dlp ---------- */
  // null = let yt-dlp pick its own default clients (recommended; hard-coding clients is what broke the engine).
  private static final String[] CLIENT_PLANS = {
    null,
    "youtube:player_client=default,web_embedded",
    "youtube:player_client=mweb,web_safari",
    "youtube:player_client=default,android_vr"
  };
  private static final java.util.regex.Pattern FATAL = java.util.regex.Pattern.compile(
      "private video|video unavailable|this video is unavailable|has been removed|members-only|join this channel"
      + "|is not available in your country|live event will begin|premieres in|copyright", java.util.regex.Pattern.CASE_INSENSITIVE);
  private volatile boolean autoUpdated = false;

  /** mode 0 = normal, 1 = single file without ffmpeg, 2 = clip by trimming a full download */
  private interface ReqFactory { YoutubeDLRequest make(String extractorArgs, int mode); }
  /** Backup system for when ffmpeg can't run: yt-dlp only downloads, Android's own muxer merges / trims. */
  private interface NativeFb { void run(String extractorArgs) throws Throwable; }

  private synchronized void autoUpdateOnce() {
    if (autoUpdated) return;
    autoUpdated = true;
    try { doUpdate(); } catch (Throwable ignore) {}
  }

  private static void clearDir(File d) {
    File[] fs = d == null ? null : d.listFiles();
    if (fs != null) for (File f : fs) { if (f.isDirectory()) deleteDir(f); else f.delete(); }
  }

  private YoutubeDLResponse runPlans(Job j, String id, String url, File dir, boolean clip, boolean trimOk,
                                     ReqFactory fac, NativeFb nf, Function3<Float, Long, String, Unit> cb) throws Throwable {
    Throwable last = null;
    final String[] plans = isYouTube(url) ? CLIENT_PLANS : new String[]{null};
    boolean triedSimple = false, triedNative = false;
    int i = 0;
    while (i < plans.length) {
      if (j.cancelled) throw new Exception("cancelled");
      try {
        return YoutubeDL.getInstance().execute(fac.make(plans[i], 0), id, cb);
      } catch (Throwable e) {
        last = e;
        if (j.cancelled) throw e;
        String m = String.valueOf(e.getMessage());
        if (FATAL.matcher(m).find()) throw e;
        if (dir != null) clearDir(dir);
        String lm = m.toLowerCase();
        boolean ff = lm.contains("ffmpeg") || lm.contains("ffprobe");
        // ffmpeg can't run on this phone: download the parts and merge / cut them with Android's own muxer
        if (ff && nf != null && !triedNative) {
          triedNative = true;
          j.stage = "Using the built-in merger…";
          j.pct = 0;
          try { nf.run(plans[i]); return null; }
          catch (Throwable en) { last = en; if (j.cancelled) throw en; if (dir != null) clearDir(dir); }
        }
        // last resort without ffmpeg: one ready-made file (no merge, so lower quality)
        if (ff && !clip && !triedSimple) {
          triedSimple = true;
          j.stage = "Trying without ffmpeg…";
          try { return YoutubeDL.getInstance().execute(fac.make(plans[i], 1), id, cb); }
          catch (Throwable e2) { last = e2; if (dir != null) clearDir(dir); }
        }
        // first failure: the bundled yt-dlp is probably stale -> pull the nightly build once, then start over
        if (!autoUpdated && isYouTube(url)) {
          j.stage = "Updating the YouTube engine…";
          autoUpdateOnce();
          i = 0;
          continue;
        }
        j.stage = "Trying another way…";
        i++;
      }
    }
    // clip still failing (often a 403 on the direct cut): download it all and trim afterwards
    if (clip && trimOk && !j.cancelled) {
      j.stage = "Trying another way to cut…";
      j.pct = 0;
      try { return YoutubeDL.getInstance().execute(fac.make(plans[0], 2), id, cb); }
      catch (Throwable e3) { last = e3; if (dir != null) clearDir(dir); }
      if (nf != null && !triedNative && !j.cancelled) {
        j.stage = "Using the built-in cutter…";
        j.pct = 0;
        try { nf.run(plans[0]); return null; }
        catch (Throwable e4) { last = e4; }
      }
    }
    throw last != null ? last : new Exception("The phone engine failed");
  }

  /* ---------- backup system: yt-dlp downloads, Android's MediaMuxer merges / cuts (see Mux.java) ---------- */
  private static final String MUX = "com.clipgrab.app.Mux";

  private static Object muxCall(String name, Class<?>[] types, Object... args) throws Throwable {
    Class<?> c;
    try { c = Class.forName(MUX); }
    catch (ClassNotFoundException nf) { throw new Exception("The built-in merger isn’t part of this app build"); }
    try { return c.getMethod(name, types).invoke(null, args); }
    catch (java.lang.reflect.InvocationTargetException ite) { throw ite.getCause() != null ? ite.getCause() : ite; }
  }

  private static boolean hasTrack(File f, String prefix) throws Throwable {
    return (Boolean) muxCall("hasTrack", new Class<?>[]{String.class, String.class}, f.getAbsolutePath(), prefix);
  }

  private static void muxFiles(File v, File a, File out, long su, long eu, boolean webm) throws Throwable {
    muxCall("mux", new Class<?>[]{String.class, String.class, String.class, long.class, long.class, boolean.class},
        v == null ? null : v.getAbsolutePath(), a == null ? null : a.getAbsolutePath(), out.getAbsolutePath(), su, eu, webm);
  }

  private static File biggest(File dir) {
    File best = null;
    File[] fs = dir == null ? null : dir.listFiles();
    if (fs != null) {
      for (File f : fs) {
        String n = f.getName();
        if (f.isDirectory() || n.endsWith(".part") || n.endsWith(".ytdl") || n.endsWith(".temp") || n.endsWith(".json")) continue;
        if (best == null || f.length() > best.length()) best = f;
      }
    }
    return best;
  }

  /** Plain yt-dlp download of one stream, no ffmpeg needed. */
  private void dlTo(String url, String id, File ck, String ea, File outDir, String fmt, String sort,
                    Function3<Float, Long, String, Unit> cb) throws Throwable {
    outDir.mkdirs();
    YoutubeDLRequest rq = new YoutubeDLRequest(url);
    if (ck != null) rq.addOption("--cookies", ck.getAbsolutePath());
    rq.addOption("--no-playlist");
    rq.addOption("--no-mtime");
    rq.addOption("--no-warnings");
    rq.addOption("-N", "4");
    rq.addOption("--retries", "5");
    rq.addOption("--fragment-retries", "5");
    if (ea != null) rq.addOption("--extractor-args", ea);
    rq.addOption("-o", outDir.getAbsolutePath() + "/%(id)s.%(ext)s");
    rq.addOption("-f", fmt);
    if (sort != null) rq.addOption("-S", sort);
    YoutubeDL.getInstance().execute(rq, id, cb);
  }

  /**
   * yt-dlp does not fail when it can't merge: it just leaves the video and the sound as two separate files.
   * Detect that and merge them with the built-in muxer, so the saved video always has sound.
   */
  private void fixUnmerged(Job j, File dir, boolean audio) {
    try {
      if (audio) return;
      java.util.List<File> parts = new java.util.ArrayList<>();
      File[] fs = dir.listFiles();
      if (fs == null) return;
      for (File f : fs) {
        String n = f.getName();
        if (f.isDirectory() || n.endsWith(".part") || n.endsWith(".ytdl") || n.endsWith(".temp") || n.endsWith(".json")) continue;
        parts.add(f);
      }
      if (parts.size() < 2) return;
      File v = null, a = null;
      for (File f : parts) {
        if (v == null && hasTrack(f, "video/")) v = f;
        else if (a == null && hasTrack(f, "audio/")) a = f;
      }
      if (v == null || a == null || hasTrack(v, "audio/")) return;
      boolean webm = v.getName().endsWith(".webm");
      j.stage = "Merging…";
      File out = new File(dir, "merged." + (webm ? "webm" : "mp4"));
      muxFiles(v, a, out, 0, 0, webm);
      v.delete();
      a.delete();
    } catch (Throwable ignore) { /* leave the files as they are */ }
  }

  private void nativeFallback(Job j, String id, String url, File dir, String ea, String q, boolean audio, boolean tt, boolean wm, String fid,
                              File ck, double s, double e, boolean clip, boolean trimOk,
                              Function3<Float, Long, String, Unit> cb) throws Throwable {
    if (clip && !trimOk) throw new Exception("Cutting without ffmpeg only works for videos up to 30 minutes");
    clearDir(dir);
    final File vdir = new File(dir, "src/v"), adir = new File(dir, "src/a");
    final long su = clip ? (long) (s * 1e6) : 0, eu = clip ? (long) (e * 1e6) : 0;
    boolean best = q.equals("best") || !q.matches("\\d+");
    String h = best ? "" : "[height<=" + q + "]";

    if (audio) {
      j.stage = "Downloading audio…";
      dlTo(url, id, ck, ea, adir, "bestaudio[ext=m4a]/bestaudio/best", null, cb);
      File a = biggest(adir);
      if (a == null) throw new Exception("No audio was downloaded");
      boolean webmA = a.getName().endsWith(".webm");
      if (!clip) {
        if (!a.renameTo(new File(dir, a.getName()))) throw new Exception("Couldn’t save the audio");
      } else {
        j.stage = "Cutting…";
        muxFiles(null, a, new File(dir, "audio." + (webmA ? "webm" : "m4a")), su, eu, webmA);
      }
      deleteDir(new File(dir, "src"));
      return;
    }

    String nw = tt ? "[format_id!*=download]" : "";
    String vf = tt && wm ? "bv*[format_id*=download]/b[format_id*=download]/bv*/b"
        : "bv" + h + nw + "/b" + h + nw + "/bv/b";
    if (!fid.isEmpty() && !(tt && wm)) vf = fid + "/" + vf;
    String sort = tt ? "res,br" : best ? "vcodec:h264,res" : "res,vcodec:h264";
    j.stage = "Downloading…";
    dlTo(url, id, ck, ea, vdir, vf, sort, cb);
    File v = biggest(vdir);
    if (v == null) throw new Exception("No video was downloaded");
    boolean webm = v.getName().endsWith(".webm");
    boolean hasA = hasTrack(v, "audio/");
    File a = null;
    if (!hasA) {
      j.stage = "Downloading audio…";
      j.pct = 0;
      dlTo(url, id, ck, ea, adir, webm ? "ba[ext=webm]/ba/bestaudio" : "ba[ext=m4a]/ba/bestaudio", null, cb);
      a = biggest(adir);
      if (a == null) throw new Exception("No audio was downloaded");
    }
    if (!clip && hasA) {
      if (!v.renameTo(new File(dir, v.getName()))) throw new Exception("Couldn’t save the video");
    } else {
      j.stage = clip ? "Cutting…" : "Merging…";
      j.pct = 100;
      muxFiles(v, a, new File(dir, "video." + (webm ? "webm" : "mp4")), su, eu, webm);
    }
    deleteDir(new File(dir, "src"));
  }

  @JavascriptInterface
  public boolean available() { return true; }

  /* ---------- video info (yt-dlp -J), compacted ---------- */
  @JavascriptInterface
  public String infoStart(final String url) {
    final String id = newJob();
    final Job j = job(id);
    pool.execute(() -> {
      File ck = null;
      try {
        if (isInstagram(url)) {
          j.stage = "Reading the post…";
          org.json.JSONObject q = Ig.fetch(url);
          if (q != null) {
            igDirect.put(url, q.getString("video"));
            JSONObject o = new JSONObject();
            o.put("title", q.optString("title", "Instagram video"));
            o.put("uploader", q.optString("user", ""));
            o.put("thumbnail", q.optString("thumb", ""));
            o.put("duration", 0);
            JSONObject f = new JSONObject();
            f.put("format_id", "igdirect"); f.put("format_note", ""); f.put("ext", "mp4");
            f.put("height", q.optInt("height", 1280)); f.put("width", q.optInt("width", 720));
            f.put("vcodec", "avc1"); f.put("acodec", "mp4a"); f.put("tbr", 0); f.put("filesize", 0); f.put("filesize_approx", 0);
            o.put("formats", new JSONArray().put(f));
            o.put("chapters", new JSONArray());
            j.result = o.toString();
            j.state = "done";
            return;
          }
        }
        j.stage = "Warming up the phone engine…";
        ensureInit();
        j.stage = "Reading the video…";
        ck = jobCookies(id, url);
        final File fck = ck;
        final boolean[] useCk = { fck != null };
        ReqFactory infoFac = (ea, mode) -> {
          YoutubeDLRequest rq = new YoutubeDLRequest(url);
          if (useCk[0] && fck != null) rq.addOption("--cookies", fck.getAbsolutePath());
          rq.addOption("-J");
          rq.addOption("--no-playlist");
          rq.addOption("--no-warnings");
          if (ea != null) rq.addOption("--extractor-args", ea);
          return rq;
        };
        YoutubeDLResponse r;
        try {
          r = runPlans(j, id, url, null, false, false, infoFac, null, NOOP);
        } catch (Throwable first) {
          // A suspended / flagged Instagram login makes every link redirect to /accounts/suspended. Try again as a guest.
          String fm = String.valueOf(first.getMessage());
          if (fck != null && isInstagram(url) && fm.matches("(?is).*(suspended|checkpoint|challenge|login|unsupported url).*")) {
            useCk[0] = false;
            igGuestUntil = System.currentTimeMillis() + 600000L;
            j.stage = "Retrying without the Instagram login…";
            r = runPlans(j, id, url, null, false, false, infoFac, null, NOOP);
          } else throw first;
        }
        JSONObject d = new JSONObject(r.getOut());
        JSONObject o = new JSONObject();
        o.put("title", d.optString("title", "Untitled video"));
        o.put("uploader", d.optString("uploader", d.optString("channel", "")));
        o.put("thumbnail", d.optString("thumbnail", ""));
        o.put("duration", d.optDouble("duration", 0));
        JSONArray fs = new JSONArray();
        JSONArray src = d.optJSONArray("formats");
        if (src != null) {
          for (int i = 0; i < src.length(); i++) {
            JSONObject f = src.getJSONObject(i), c = new JSONObject();
            c.put("format_id", f.optString("format_id"));
            c.put("format_note", f.isNull("format_note") ? "" : f.optString("format_note", ""));
            c.put("ext", f.isNull("ext") ? "" : f.optString("ext", ""));
            c.put("height", f.optInt("height", 0));
            c.put("width", f.optInt("width", 0));
            c.put("vcodec", f.optString("vcodec", "none"));
            c.put("acodec", f.optString("acodec", "none"));
            c.put("tbr", f.optDouble("tbr", 0));
            c.put("filesize", f.optLong("filesize", 0));
            c.put("filesize_approx", f.optLong("filesize_approx", 0));
            fs.put(c);
          }
        }
        o.put("formats", fs);
        JSONArray chs = new JSONArray();
        JSONArray cs = d.optJSONArray("chapters");
        if (cs != null) {
          for (int i = 0; i < cs.length() && i < 40; i++) {
            JSONObject c = cs.getJSONObject(i), n = new JSONObject();
            n.put("title", c.optString("title"));
            n.put("start", c.optDouble("start_time", 0));
            n.put("end", c.optDouble("end_time", 0));
            chs.put(n);
          }
        }
        o.put("chapters", chs);
        j.result = o.toString();
        j.state = "done";
      } catch (Throwable e) {
        j.error = withFf(e);
        j.state = "error";
      } finally {
        if (ck != null) ck.delete();
      }
    });
    return id;
  }

  /* ---------- download (+ optional cut) ---------- */
  @JavascriptInterface
  public String start(final String url, final String optsJson) {
    final String id = newJob();
    final Job j = job(id);
    svc(true);
    pool.execute(() -> {
      File dir = new File(ctx.getCacheDir(), "yt/" + id);
      File ck = null;
      try {
        JSONObject o = new JSONObject(optsJson);
        String q = o.optString("q", "best");
        boolean audio = "audio".equals(o.optString("kind"));
        double s = o.optDouble("start", 0), e = o.optDouble("end", 0);
        boolean precise = o.optBoolean("precise", true);
        boolean wmOn = o.optBoolean("wm", false);
        String fidRaw = o.optString("fid", "");
        final String fid = fidRaw.matches("[\\w.\\-+]{1,80}") ? fidRaw : "";   // exact main file chosen from the list
        double durS = o.optDouble("dur", 0);
        String base = o.optString("name", "video").replaceAll("[^\\p{L}\\p{N} _-]", "").trim();
        if (base.isEmpty()) base = "video";
        if (base.length() > 60) base = base.substring(0, 60).trim();

        final boolean igFast = isInstagram(url) && !audio && !(e > s && (s > 0 || e > 0)) && (fid.equals("igdirect") || fid.isEmpty());
        dir.mkdirs();
        boolean got = false;
        if (igFast) {
          got = igDownload(j, url, dir);
          if (j.cancelled) return;
        }
        if (!got) {
        j.stage = "Warming up the phone engine…";
        ensureInit();
        if (j.cancelled) return;

        ck = jobCookies(id, url);
        final File fck = ck;
        final boolean tt = isTikTok(url);
        final boolean fAudio = audio, fPrecise = precise, fWm = wmOn;
        final double fs0 = s, fe0 = e;
        final String fq = q;
        final boolean clip = e > s && (s > 0 || e > 0);
        final boolean trimOk = clip && (durS <= 0 || durS <= 1800);   // trimming downloads the whole video, so keep it sane
        ReqFactory fac = (ea, mode) -> {
          YoutubeDLRequest rq = new YoutubeDLRequest(url);
          if (fck != null) rq.addOption("--cookies", fck.getAbsolutePath());
          rq.addOption("--no-playlist");
          rq.addOption("--no-mtime");
          rq.addOption("--no-warnings");
          rq.addOption("-N", "4");
          rq.addOption("--retries", "5");
          rq.addOption("--fragment-retries", "5");
          if (ea != null) rq.addOption("--extractor-args", ea);
          rq.addOption("-o", dir.getAbsolutePath() + "/%(id)s.%(ext)s");
          boolean best = fq.equals("best") || !fq.matches("\\d+");
          String h = best ? "" : "[height<=" + fq + "]";
          if (fAudio) {
            if (mode == 1) {
              rq.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best");   // no mp3 conversion without ffmpeg
            } else {
              rq.addOption("-f", "bestaudio/best");
              rq.addOption("-x");
              rq.addOption("--audio-format", "mp3");
              rq.addOption("--audio-quality", "192K");
              if (mode == 2) rq.addOption("--postprocessor-args", "ExtractAudio+ffmpeg_o:-ss " + (long) fs0 + " -to " + (long) fe0);
            }
          } else if (mode == 1) {
            String one = fid.isEmpty() ? "" : fid + "[acodec!=none][vcodec!=none]/";
            rq.addOption("-f", one + "b" + h + "[ext=mp4]/b" + h + "/b[ext=mp4]/b");
          } else {
            String nw = tt ? "[format_id!*=download]" : "";   // skip the watermarked TikTok stream
            String f;
            if (mode == 2) f = "bv*" + h + "+ba";
            else if (tt && fWm) f = "bv*[format_id*=download]+ba/b[format_id*=download]/bv*+ba/b";
            else f = "bv*" + h + nw + "+ba/b" + h + nw + "/b";
            if (!fid.isEmpty()) f = fid + "[acodec!=none]/" + fid + "+ba/" + f;
            rq.addOption("-f", f);
            rq.addOption("-S", tt ? "res,br" : "res,vcodec:h264,acodec:aac");
            rq.addOption("--merge-output-format", "mp4");
            if (mode == 2) rq.addOption("--postprocessor-args", "Merger+ffmpeg_o:-ss " + (long) fs0 + " -to " + (long) fe0);
          }
          if (clip && mode == 0) {
            rq.addOption("--download-sections", "*" + (long) fs0 + "-" + (long) fe0);
            if (fPrecise) rq.addOption("--force-keyframes-in-cuts");
          }
          return rq;
        };

        j.stage = "Downloading…";
        Function3<Float, Long, String, Unit> cb = (p, eta, line) -> {
          if (p != null && p >= 0) j.pct = p;
          if (eta != null && eta >= 0) j.eta = eta;
          if (line != null) {
            if (line.contains("[Merger]") || line.contains("[VideoRemuxer]") || line.contains("[ExtractAudio]")
                || line.contains("[ffmpeg]") || line.contains("[VideoConvertor]")) j.stage = "Merging & cutting…";
            else if (line.contains("[download]")) j.stage = "Downloading…";
          }
          return Unit.INSTANCE;
        };
        final File fck2 = ck;
        NativeFb nf = ea -> nativeFallback(j, id, url, dir, ea, fq, fAudio, tt, fWm, fid, fck2, fs0, fe0, clip, trimOk, cb);
        try {
          runPlans(j, id, url, dir, clip, trimOk, fac, nf, cb);
        } catch (Throwable pe) {
          // last chance for Instagram: the public post page, straight download
          if (j.cancelled || !isInstagram(url) || fAudio || !igDownload(j, url, dir)) throw pe;
        }
        }
        if (j.cancelled) return;

        fixUnmerged(j, dir, audio);
        File best = biggest(dir);
        if (best == null || best.length() == 0) throw new Exception("No file was produced");

        j.stage = "Saving to your phone…";
        j.pct = 100;
        String ext = best.getName().substring(best.getName().lastIndexOf('.') + 1).toLowerCase();
        String mime = ext.equals("mp3") ? "audio/mpeg" : ext.equals("mp4") ? "video/mp4"
            : ext.equals("webm") ? "video/webm" : ext.equals("mkv") ? "video/x-matroska"
            : ext.equals("m4a") ? "audio/mp4" : "application/octet-stream";
        String outName = base + "." + ext;
        Uri u = saveToDownloads(best, outName, mime);
        j.uri = u.toString();
        j.name = outName;
        j.mime = mime;
        j.size = best.length();
        j.state = "done";
      } catch (Throwable ex) {
        if (!j.cancelled) { j.error = withFf(ex); j.state = "error"; }
      } finally {
        deleteDir(dir);
        if (ck != null) ck.delete();
        svc(false);
      }
    });
    return id;
  }

  /** Instagram direct download (public embed page). Returns true when a file landed in dir. */
  private boolean igDownload(Job j, String url, File dir) {
    try {
      String v = igDirect.get(url);
      if (v == null) {
        j.stage = "Reading the post…";
        org.json.JSONObject q = Ig.fetch(url);
        if (q == null) return false;
        v = q.getString("video");
      }
      j.stage = "Downloading…";
      dir.mkdirs();
      try { Ig.download(v, new File(dir, "ig_" + System.currentTimeMillis() + ".mp4"), j); return true; }
      catch (Exception first) {
        // the direct link may have expired: read the post again once
        if (j.cancelled) return false;
        clearDir(dir);
        org.json.JSONObject q = Ig.fetch(url);
        if (q == null) return false;
        Ig.download(q.getString("video"), new File(dir, "ig_" + System.currentTimeMillis() + ".mp4"), j);
        return true;
      }
    } catch (Exception ex) { clearDir(dir); return false; }
  }

  private Uri saveToDownloads(File f, String name, String mime) throws Exception {
    if (Build.VERSION.SDK_INT >= 29) {
      ContentResolver cr = ctx.getContentResolver();
      ContentValues v = new ContentValues();
      v.put(MediaStore.Downloads.DISPLAY_NAME, name);
      v.put(MediaStore.Downloads.MIME_TYPE, mime);
      v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
      v.put(MediaStore.Downloads.IS_PENDING, 1);
      Uri u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
      if (u == null) throw new Exception("Couldn’t create the file in Downloads");
      long written = 0;
      try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(u)) {
        byte[] buf = new byte[1 << 16];
        int n;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); written += n; }
        out.flush();
      } catch (Exception e) {
        try { cr.delete(u, null, null); } catch (Exception ignore) {}
        throw e;
      }
      ContentValues done = new ContentValues();
      done.put(MediaStore.Downloads.IS_PENDING, 0);
      cr.update(u, done, null, null);
      // make sure it really is there with the right size before we call it finished
      long have = -1;
      try (android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(u, "r")) { have = pfd.getStatSize(); } catch (Exception ignore) {}
      if (have != written) throw new Exception("The phone did not keep the saved file (" + have + " of " + written + " bytes). Try again.");
      // tell the Gallery about it right away
      try {
        String path = null;
        try (android.database.Cursor c = cr.query(u, new String[]{"_data"}, null, null, null)) { if (c != null && c.moveToFirst()) path = c.getString(0); }
        if (path != null) android.media.MediaScannerConnection.scanFile(ctx, new String[]{path}, new String[]{mime}, null);
      } catch (Exception ignore) {}
      return u;
    }
    File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
    if (dir == null) dir = ctx.getFilesDir();
    dir.mkdirs();
    File dst = new File(dir, name);
    try (InputStream in = new FileInputStream(f); OutputStream out = new java.io.FileOutputStream(dst)) {
      byte[] buf = new byte[1 << 16];
      int n;
      while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
    return FileProvider.getUriForFile(ctx, ctx.getPackageName() + ".fileprovider", dst);
  }

  private static void deleteDir(File d) {
    File[] fs = d.listFiles();
    if (fs != null) for (File f : fs) { if (f.isDirectory()) deleteDir(f); else f.delete(); }
    d.delete();
  }


  /* ---------- TikTok login (cookies stay on this phone, used only by the on-phone yt-dlp) ---------- */
  private volatile boolean ttOpen = false;
  private static final java.util.regex.Pattern SESSION = java.util.regex.Pattern.compile("(^|;\\s*)sessionid=");

  private static String hostOf(String url) {
    try { String h = Uri.parse(url).getHost(); return h == null ? "" : h.toLowerCase(); } catch (Exception e) { return ""; }
  }
  private static boolean isTikTok(String url) { String h = hostOf(url); return h.equals("tiktok.com") || h.endsWith(".tiktok.com"); }
  private static boolean isYouTube(String url) { String h = hostOf(url); return h.equals("youtu.be") || h.equals("youtube.com") || h.endsWith(".youtube.com"); }

  private static boolean isInstagram(String url) { String h = hostOf(url); return h.equals("instagram.com") || h.endsWith(".instagram.com"); }

  private File cookieFile(String site) { return new File(ctx.getFilesDir(), site + "_cookies.txt"); }   // "tt" = TikTok, "ig" = Instagram

  private boolean loggedIn() { return loggedIn("tt"); }

  private boolean loggedIn(String site) {
    File f = cookieFile(site);
    if (!f.exists()) return false;
    try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f))) {
      String line;
      while ((line = r.readLine()) != null) if (line.contains("\tsessionid\t")) return true;
    } catch (Exception ignore) {}
    return false;
  }

  /** Private per-job copy (yt-dlp rewrites the cookie file on exit, so jobs must not share one). */
  private volatile long igGuestUntil = 0;
  private final Map<String, String> igDirect = new java.util.concurrent.ConcurrentHashMap<>();
  private File jobCookies(String id, String url) {
    final String site = isTikTok(url) ? "tt" : isInstagram(url) ? "ig" : null;
    if (site == null || !loggedIn(site)) return null;
    if (site.equals("ig") && System.currentTimeMillis() < igGuestUntil) return null;
    try {
      File dst = new File(ctx.getCacheDir(), "yt/" + id + ".cookies");
      dst.getParentFile().mkdirs();
      try (InputStream in = new FileInputStream(cookieFile(site)); OutputStream out = new java.io.FileOutputStream(dst)) {
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
      }
      return dst;
    } catch (Exception e) { return null; }
  }

  private static String siteUrl(String site) { return site.equals("ig") ? "https://www.instagram.com" : "https://www.tiktok.com"; }
  private static String siteDomain(String site) { return site.equals("ig") ? ".instagram.com" : ".tiktok.com"; }

  private boolean saveCookies(String site) {
    String raw = CookieManager.getInstance().getCookie(siteUrl(site));
    if (raw == null || !SESSION.matcher(raw).find()) return false;
    long exp = System.currentTimeMillis() / 1000 + 180L * 86400;
    StringBuilder sb = new StringBuilder("# Netscape HTTP Cookie File\n");
    for (String part : raw.split(";")) {
      int i = part.indexOf('=');
      if (i <= 0) continue;
      sb.append(siteDomain(site)).append("\tTRUE\t/\tTRUE\t").append(exp).append('\t')
        .append(part.substring(0, i).trim()).append('\t').append(part.substring(i + 1).trim()).append('\n');
    }
    try (java.io.FileOutputStream out = new java.io.FileOutputStream(cookieFile(site))) {
      out.write(sb.toString().getBytes("UTF-8"));
      return true;
    } catch (Exception e) { return false; }
  }

  @JavascriptInterface
  public String ttStatus() { return statusOf("tt"); }
  @JavascriptInterface
  public String igStatus() { return statusOf("ig"); }

  private String statusOf(String site) {
    JSONObject o = new JSONObject();
    try { o.put("in", loggedIn(site)); o.put("open", ttOpen); } catch (Exception ignore) {}
    return o.toString();
  }

  @JavascriptInterface
  public boolean ttLogin() { return openLogin("tt"); }
  @JavascriptInterface
  public boolean igLogin() { return openLogin("ig"); }

  private boolean openLogin(final String site) {
    if (act == null || ttOpen) return false;
    ttOpen = true;
    act.runOnUiThread(() -> {
      try { showLogin(site); } catch (Throwable t) { ttOpen = false; }
    });
    return true;
  }

  @JavascriptInterface
  public boolean ttLogout() { return logoutOf("tt"); }
  @JavascriptInterface
  public boolean igLogout() { return logoutOf("ig"); }

  private boolean logoutOf(final String site) {
    try { cookieFile(site).delete(); } catch (Throwable ignore) {}
    Runnable clear = () -> {
      try {
        CookieManager cm = CookieManager.getInstance();
        String raw = cm.getCookie(siteUrl(site));
        if (raw != null) for (String part : raw.split(";")) {
          int i = part.indexOf('=');
          if (i <= 0) continue;
          String n = part.substring(0, i).trim();
          cm.setCookie(siteUrl(site), n + "=; Max-Age=0; Path=/; Domain=" + siteDomain(site));
          cm.setCookie(siteUrl(site), n + "=; Max-Age=0; Path=/");
        }
        cm.flush();
      } catch (Throwable ignore) {}
    };
    if (act != null) act.runOnUiThread(clear); else clear.run();
    return !loggedIn(site);
  }

  private void showLogin(final String site) {
    final String nm = site.equals("ig") ? "Instagram" : "TikTok";
    final Dialog dlg = new Dialog(act, android.R.style.Theme_Black_NoTitleBar);
    LinearLayout root = new LinearLayout(act);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackgroundColor(Color.parseColor("#0b0b14"));

    LinearLayout bar = new LinearLayout(act);
    bar.setOrientation(LinearLayout.HORIZONTAL);
    bar.setGravity(Gravity.CENTER_VERTICAL);
    bar.setPadding(32, 16, 32, 16);
    TextView title = new TextView(act);
    title.setText("Log in to " + nm);
    title.setTextColor(Color.WHITE);
    title.setTextSize(17);
    title.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    Button done = new Button(act); done.setText("Done");
    Button close = new Button(act); close.setText("Close");
    bar.addView(title); bar.addView(close); bar.addView(done);

    final WebView wv = new WebView(act);
    WebSettings ws = wv.getSettings();
    ws.setJavaScriptEnabled(true);
    ws.setDomStorageEnabled(true);
    ws.setUserAgentString(ws.getUserAgentString().replace("; wv", "").replace("Version/4.0 ", ""));
    CookieManager cm = CookieManager.getInstance();
    cm.setAcceptCookie(true);
    cm.setAcceptThirdPartyCookies(wv, true);
    wv.setWebViewClient(new WebViewClient() {
      @Override public void onPageFinished(WebView v, String u) {
        if (saveCookies(site)) {
          Toast.makeText(act, nm + " login saved", Toast.LENGTH_SHORT).show();
          dlg.dismiss();
        }
      }
    });
    root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    root.addView(wv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
    dlg.setContentView(root);
    dlg.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

    done.setOnClickListener(v -> {
      if (saveCookies(site)) { Toast.makeText(act, nm + " login saved", Toast.LENGTH_SHORT).show(); dlg.dismiss(); }
      else Toast.makeText(act, "Not logged in yet. Finish logging in first.", Toast.LENGTH_SHORT).show();
    });
    close.setOnClickListener(v -> dlg.dismiss());
    dlg.setOnKeyListener((d, k, e) -> {
      if (k == KeyEvent.KEYCODE_BACK && e.getAction() == KeyEvent.ACTION_UP) {
        if (wv.canGoBack()) wv.goBack(); else dlg.dismiss();
        return true;
      }
      return false;
    });
    dlg.setOnDismissListener(d -> {
      ttOpen = false;
      root.removeAllViews();
      wv.stopLoading();
      wv.destroy();
    });
    dlg.show();
    wv.loadUrl(site.equals("ig") ? "https://www.instagram.com/accounts/login/" : "https://www.tiktok.com/login");
  }

  /* ---------- yt-dlp self-update (nightly first: YouTube fixes land there before stable) ---------- */
  private String doUpdate() throws Throwable {
    ensureInit();
    Object status = null;
    for (String name : new String[]{"NIGHTLY", "STABLE"}) {
      Object channel = findChannel(name);
      if (channel == null) continue;
      try {
        for (Method m : YoutubeDL.getInstance().getClass().getMethods()) {
          if (!m.getName().equals("updateYoutubeDL")) continue;
          Class<?>[] pt = m.getParameterTypes();
          if (pt.length == 2) { status = m.invoke(YoutubeDL.getInstance(), ctx, channel); break; }
        }
        if (status != null) break;
      } catch (Throwable ignore) { /* try the next channel */ }
    }
    if (status == null) {
      for (Method m : YoutubeDL.getInstance().getClass().getMethods()) {
        if (m.getName().equals("updateYoutubeDL") && m.getParameterTypes().length == 1) { status = m.invoke(YoutubeDL.getInstance(), ctx); break; }
      }
    }
    return String.valueOf(status);
  }

  @JavascriptInterface
  public String updateStart() {
    final String id = newJob();
    final Job j = job(id);
    pool.execute(() -> {
      try {
        j.stage = "Updating the engine…";
        j.result = doUpdate();
        autoUpdated = true;
        j.state = "done";
      } catch (Throwable e) {
        j.error = withFf(e);
        j.state = "error";
      }
    });
    return id;
  }

  private static Object findChannel(String name) {
    String[] classes = {"com.yausername.youtubedl_android.YoutubeDL$UpdateChannel", "com.yausername.youtubedl_android.UpdateChannel"};
    for (String cn : classes) {
      try {
        Class<?> c = Class.forName(cn);
        for (String n : new String[]{name, "_" + name, name.charAt(0) + name.substring(1).toLowerCase()}) {
          try { Object o = c.getField(n).get(null); if (o != null) return o; } catch (Exception ignore) {}
        }
        for (Class<?> k : c.getDeclaredClasses()) {
          if (k.getSimpleName().equalsIgnoreCase(name) || k.getSimpleName().equalsIgnoreCase("_" + name)) {
            try { return k.getField("INSTANCE").get(null); } catch (Exception ignore) {}
          }
        }
        Object[] en = c.getEnumConstants();
        if (en != null) for (Object o : en) if (o.toString().toUpperCase().contains(name)) return o;
      } catch (Throwable ignore) {}
    }
    return null;
  }

  /* ---------- polling + cancel ---------- */
  @JavascriptInterface
  public String poll(String id) {
    Job j = job(id);
    JSONObject o = new JSONObject();
    try {
      if (j == null) { o.put("state", "error"); o.put("error", "Unknown job"); return o.toString(); }
      o.put("state", j.state);
      o.put("stage", j.stage);
      o.put("pct", j.pct);
      o.put("eta", j.eta);
      o.put("error", j.error == null ? JSONObject.NULL : j.error);
      o.put("result", j.result == null ? JSONObject.NULL : j.result);
      o.put("uri", j.uri == null ? JSONObject.NULL : j.uri);
      o.put("name", j.name == null ? JSONObject.NULL : j.name);
      o.put("mime", j.mime == null ? JSONObject.NULL : j.mime);
      o.put("size", j.size);
    } catch (Exception ignore) {}
    return o.toString();
  }

  @JavascriptInterface
  public void cancel(String id) {
    Job j = job(id);
    if (j != null) { j.cancelled = true; j.state = "cancelled"; }
    try { YoutubeDL.getInstance().destroyProcessById(id); } catch (Throwable ignore) {}
  }

  /* ---------- file access for files saved through MediaStore ---------- */
  @JavascriptInterface
  public boolean existsUri(String uri) {
    try { ctx.getContentResolver().openFileDescriptor(Uri.parse(uri), "r").close(); return true; }
    catch (Exception e) { return false; }
  }

  @JavascriptInterface
  public boolean openUri(String uri, String mime) {
    try {
      Intent i = new Intent(Intent.ACTION_VIEW);
      i.setDataAndType(Uri.parse(uri), mime);
      i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
      ctx.startActivity(i);
      return true;
    } catch (Exception e) { return false; }
  }

  @JavascriptInterface
  public boolean shareUri(String uri, String mime) {
    try {
      Intent i = new Intent(Intent.ACTION_SEND);
      i.setType(mime);
      i.putExtra(Intent.EXTRA_STREAM, Uri.parse(uri));
      i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
      Intent c = Intent.createChooser(i, "Share");
      c.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      ctx.startActivity(c);
      return true;
    } catch (Exception e) { return false; }
  }

  @JavascriptInterface
  public boolean deleteUri(String uri) {
    try { return ctx.getContentResolver().delete(Uri.parse(uri), null, null) > 0; }
    catch (Exception e) { return false; }
  }

  /* ---------- Instagram quick path: public embed page (no login, no yt-dlp start-up) ---------- */
  static final class Ig {
    static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36";
    static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("instagram\\.com/(?:[A-Za-z0-9_.]+/)?(?:p|reel|reels|tv)/([A-Za-z0-9_-]{5,})");

    static String codeOf(String u) {
      java.util.regex.Matcher m = CODE.matcher(u == null ? "" : u);
      return m.find() ? m.group(1) : null;
    }

    /** share links (/share/…) point to the real post through redirects: follow them by hand and look for the shortcode. */
    static String resolveCode(String url) {
      String c = codeOf(url);
      if (c != null) return c;
      String cur = url;
      for (int hop = 0; hop < 6 && cur != null; hop++) {
        try {
          java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(cur).openConnection();
          h.setInstanceFollowRedirects(false);
          h.setConnectTimeout(8000); h.setReadTimeout(8000);
          h.setRequestProperty("User-Agent", UA);
          int rc = h.getResponseCode();
          String loc = h.getHeaderField("Location");
          h.disconnect();
          if (rc >= 300 && rc < 400 && loc != null) {
            if (loc.startsWith("/")) loc = "https://www.instagram.com" + loc;
            c = codeOf(loc);
            if (c != null) return c;
            cur = loc;
          } else break;
        } catch (Exception e) { break; }
      }
      return null;
    }

    static String get(String u) throws Exception {
      java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(u).openConnection();
      h.setConnectTimeout(8000); h.setReadTimeout(12000);
      h.setRequestProperty("User-Agent", UA);
      h.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
      if (h.getResponseCode() != 200) { h.disconnect(); throw new Exception("HTTP " + h.getResponseCode()); }
      try (java.io.InputStream in = h.getInputStream(); java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream()) {
        byte[] b = new byte[16384]; int n; long tot = 0;
        while ((n = in.read(b)) > 0 && tot < 3_000_000) { bo.write(b, 0, n); tot += n; }
        return bo.toString("UTF-8");
      } finally { h.disconnect(); }
    }

    static String unesc(String v) {
      return v.replace("\\\\u0026", "&").replace("\\u0026", "&").replace("\\\\/", "/").replace("\\/", "/")
              .replace("&amp;", "&").replace("\\\"", "\"").replace("\\\\", "\\");
    }

    static String first(String text, String regex) {
      java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex, java.util.regex.Pattern.DOTALL).matcher(text);
      return m.find() ? unesc(m.group(1)) : null;
    }

    /** Pulls video / picture / title / author / size out of the embed (or post) HTML. Returns null if there is no video. */
    static org.json.JSONObject parse(String html) {
      if (html == null) return null;
      String[] variants = { html, html.replace("\\\"", "\"") };
      String video = null, thumb = null, user = null, title = null, w = null, h = null;
      for (String t : variants) {
        if (video == null) video = first(t, "\"video_url\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        if (video == null) video = first(t, "\"contentUrl\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        if (video == null) video = first(t, "property=\"og:video(?::secure_url)?\"\\s+content=\"([^\"]+)\"");
        if (video == null) video = first(t, "<video[^>]*?\\ssrc=\"([^\"]+)\"");
        if (thumb == null) thumb = first(t, "\"display_url\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        if (thumb == null) thumb = first(t, "property=\"og:image\"\\s+content=\"([^\"]+)\"");
        if (thumb == null) thumb = first(t, "class=\"EmbeddedMediaImage\"[^>]*?src=\"([^\"]+)\"");
        if (user == null) user = first(t, "\"username\"\\s*:\\s*\"([^\"\\\\]{1,60})\"");
        if (title == null) title = first(t, "property=\"og:title\"\\s+content=\"([^\"]+)\"");
        if (w == null) w = first(t, "\"dimensions\"\\s*:\\s*\\{\\s*\"height\"\\s*:\\s*(\\d+)\\s*,\\s*\"width\"\\s*:\\s*\\d+");
        if (h == null) h = first(t, "\"dimensions\"\\s*:\\s*\\{\\s*\"height\"\\s*:\\s*\\d+\\s*,\\s*\"width\"\\s*:\\s*(\\d+)");
      }
      if (video == null || !video.startsWith("http")) return null;
      try {
        org.json.JSONObject o = new org.json.JSONObject();
        o.put("video", video);
        o.put("thumb", thumb == null ? "" : thumb);
        o.put("user", user == null ? "" : user);
        o.put("title", title == null || title.isEmpty() ? "Instagram video" : title);
        o.put("height", w == null ? 1280 : Integer.parseInt(w));   // "w" holds the height capture, "h" the width capture
        o.put("width", h == null ? 720 : Integer.parseInt(h));
        return o;
      } catch (Exception e) { return null; }
    }

    static org.json.JSONObject fetch(String url) {
      String code = resolveCode(url);
      if (code == null) return null;
      String[] pages = { "https://www.instagram.com/reel/" + code + "/embed/captioned/", "https://www.instagram.com/p/" + code + "/embed/captioned/",
                         "https://www.instagram.com/p/" + code + "/embed/", "https://www.instagram.com/reel/" + code + "/" };
      for (String pg : pages) {
        try { org.json.JSONObject o = parse(get(pg)); if (o != null) return o; } catch (Exception ignore) {}
      }
      return null;
    }

    /** Straight download of the video file with progress. */
    static File download(String videoUrl, File dst, Job j) throws Exception {
      java.net.HttpURLConnection h = (java.net.HttpURLConnection) new java.net.URL(videoUrl).openConnection();
      h.setConnectTimeout(10000); h.setReadTimeout(20000);
      h.setRequestProperty("User-Agent", UA);
      if (h.getResponseCode() / 100 != 2) throw new Exception("HTTP " + h.getResponseCode());
      long len = h.getContentLengthLong(), got = 0;
      try (java.io.InputStream in = h.getInputStream(); java.io.OutputStream out = new java.io.FileOutputStream(dst)) {
        byte[] b = new byte[65536]; int n;
        while ((n = in.read(b)) > 0) {
          if (j.cancelled) throw new Exception("cancelled");
          out.write(b, 0, n); got += n;
          if (len > 0) j.pct = got * 100f / len;
        }
      } finally { h.disconnect(); }
      if (dst.length() < 1024) throw new Exception("Empty file");
      return dst;
    }
  }
}
