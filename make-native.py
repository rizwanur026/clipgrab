# Runs inside GitHub Actions after "cap add android".
#   python3 make-native.py add      -> adds the in-app updater (download + install) and sets the app version
#   python3 make-native.py remove   -> puts the plain Capacitor MainActivity back (used if the build fails)
import glob
import os
import re
import sys

APP_ID = "com.pocketly.app"
JAVA_DIR = os.path.join("android", "app", "src", "main", "java", *APP_ID.split("."))
RES = os.path.join("android", "app", "src", "main", "res")
MANIFEST = os.path.join("android", "app", "src", "main", "AndroidManifest.xml")
GRADLE = os.path.join("android", "app", "build.gradle")

PLUGIN = '''package com.pocketly.app;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

@CapacitorPlugin(name = "Updater")
public class UpdaterPlugin extends Plugin {

    private static volatile int percent = -1;

    @PluginMethod
    public void progress(PluginCall call) {
        JSObject r = new JSObject();
        r.put("percent", percent);
        call.resolve(r);
    }

    @PluginMethod
    public void download(final PluginCall call) {
        final String link = call.getString("url");
        if (link == null || link.length() == 0) {
            call.reject("no url");
            return;
        }
        percent = 0;
        new Thread(new Runnable() {
            @Override
            public void run() {
                HttpURLConnection c = null;
                try {
                    File out = new File(getContext().getCacheDir(), "update.apk");
                    if (out.exists()) {
                        out.delete();
                    }
                    String cur = link;
                    for (int i = 0; i < 6; i++) {
                        c = (HttpURLConnection) new URL(cur).openConnection();
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(20000);
                        c.setReadTimeout(30000);
                        int code = c.getResponseCode();
                        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                            String loc = c.getHeaderField("Location");
                            c.disconnect();
                            if (loc == null) {
                                throw new Exception("bad redirect");
                            }
                            cur = new URL(new URL(cur), loc).toString();
                            continue;
                        }
                        if (code != 200) {
                            throw new Exception("HTTP " + code);
                        }
                        break;
                    }
                    int total = c.getContentLength();
                    InputStream in = c.getInputStream();
                    FileOutputStream fo = new FileOutputStream(out);
                    byte[] buf = new byte[32768];
                    long got = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        fo.write(buf, 0, n);
                        got += n;
                        if (total > 0) {
                            percent = (int) (got * 100L / total);
                        }
                    }
                    fo.close();
                    in.close();
                    c.disconnect();
                    if (out.length() < 100000) {
                        throw new Exception("file too small");
                    }
                    percent = 100;
                    call.resolve();
                } catch (Exception e) {
                    percent = -1;
                    String m = e.getMessage();
                    call.reject(m == null ? "download failed" : m);
                }
            }
        }).start();
    }

    @PluginMethod
    public void install(PluginCall call) {
        File f = new File(getContext().getCacheDir(), "update.apk");
        if (!f.exists()) {
            call.reject("no file");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !getContext().getPackageManager().canRequestPackageInstalls()) {
            Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getContext().getPackageName()));
            s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(s);
            call.reject("permission");
            return;
        }
        Uri uri = FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fileprovider", f);
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(uri, "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(i);
        call.resolve();
    }
}
'''

MAIN_WITH = '''package com.pocketly.app;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(UpdaterPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
'''

MAIN_PLAIN = '''package com.pocketly.app;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {}
'''

FILE_PATHS = '''<?xml version="1.0" encoding="utf-8"?>
<paths xmlns:android="http://schemas.android.com/apk/res/android">
    <external-path name="my_images" path="." />
    <cache-path name="my_cache_images" path="." />
    <files-path name="my_files" path="." />
</paths>
'''


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)


def main_activity_path():
    found = glob.glob(os.path.join("android", "app", "src", "main", "java", "**", "MainActivity.java"), recursive=True)
    return found[0] if found else os.path.join(JAVA_DIR, "MainActivity.java")


def add():
    write(os.path.join(JAVA_DIR, "UpdaterPlugin.java"), PLUGIN)
    write(main_activity_path(), MAIN_WITH)
    write(os.path.join(RES, "xml", "file_paths.xml"), FILE_PATHS)

    with open(MANIFEST, encoding="utf-8") as f:
        m = f.read()
    changed = False
    for name in ("REQUEST_INSTALL_PACKAGES", "POST_NOTIFICATIONS", "RECEIVE_BOOT_COMPLETED", "USE_EXACT_ALARM"):
        if name not in m:
            m = m.replace("</manifest>", '    <uses-permission android:name="android.permission.' + name + '" />\n</manifest>')
            changed = True
    if changed:
        write(MANIFEST, m)

    build = os.environ.get("BUILD_NUM", "").strip()
    if build.isdigit():
        with open(GRADLE, encoding="utf-8") as f:
            g = f.read()
        g = re.sub(r"versionCode\s+\d+", "versionCode " + build, g)
        g = re.sub(r'versionName\s+"[^"]*"', 'versionName "2.6.' + build + '"', g)
        write(GRADLE, g)
    print("updater added")


def remove():
    write(main_activity_path(), MAIN_PLAIN)
    p = os.path.join(JAVA_DIR, "UpdaterPlugin.java")
    if os.path.exists(p):
        os.remove(p)
    print("updater removed")


if __name__ == "__main__":
    mode = sys.argv[1] if len(sys.argv) > 1 else "add"
    if mode == "remove":
        remove()
    else:
        add()
