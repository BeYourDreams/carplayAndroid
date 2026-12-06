package com.car.cast.sender;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Build;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

public class Updater {
    private static final String API = "https://api.github.com/repos/BeYourDreams/carplayAndroid/releases/latest";

    public static void check(final Activity act, final String assetKeyword) { check(act, assetKeyword, true); }
    public static void check(final Activity act, final String assetKeyword, final boolean silent) {
        new AsyncTask<Void, Void, Object[]>() {
            @Override protected Object[] doInBackground(Void... v) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(API).openConnection();
                    c.setRequestProperty("Accept", "application/vnd.github+json");
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(8000);
                    BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line; while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                    JSONObject json = new JSONObject(sb.toString());
                    String tag = json.optString("tag_name", "");
                    String latest = tag.startsWith("v") ? tag.substring(1) : tag;
                    String pageUrl = json.optString("html_url", "");
                    String apkUrl = "";
                    JSONArray assets = json.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.getJSONObject(i);
                            String name = a.optString("name", "").toLowerCase();
                            // auto-match exact app APK
                            if (name.contains(assetKeyword.toLowerCase()) && name.endsWith(".apk")) {
                                apkUrl = a.optString("browser_download_url", "");
                                break;
                            }
                        }
                    }
                    return new Object[] { latest, apkUrl, pageUrl };
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void onPostExecute(Object[] r) {
                if (act.isFinishing()) return;
                if (r == null) { if (!silent) Toast.makeText(act, "检查更新失败", Toast.LENGTH_SHORT).show(); return; }
                final String latest = (String) r[0];
                final String apkUrl = (String) r[1];
                final String pageUrl = (String) r[2];
                if (latest.isEmpty() || !isNewer(latest, currentVersion(act))) {
                    if (!silent) Toast.makeText(act, "已是最新版本 v" + currentVersion(act), Toast.LENGTH_SHORT).show();
                    return;
                }
                final String downloadUrl = (apkUrl != null && !apkUrl.isEmpty()) ? apkUrl : pageUrl;
                Toast.makeText(act, "发现新版本 v" + latest + "，后台下载中…", Toast.LENGTH_LONG).show();
                downloadAndPromptInstall(act, downloadUrl, assetKeyword, latest);
            }
        }.execute();
    }

    private static void downloadAndPromptInstall(final Activity act, final String url, final String assetKeyword, final String latest) {
        new AsyncTask<Void, Void, File>() {
            @Override protected File doInBackground(Void... v) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(10000);
                    c.setReadTimeout(30000);
                    c.setInstanceFollowRedirects(true);
                    InputStream in = c.getInputStream();
                    File dir = act.getExternalCacheDir();
                    if (dir == null) dir = act.getCacheDir();
                    File apk = new File(dir, "carcast-" + assetKeyword + "-update.apk");
                    FileOutputStream fos = new FileOutputStream(apk);
                    byte[] buf = new byte[8192];
                    int n; while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    fos.close(); in.close();
                    apk.setReadable(true, false);
                    return apk;
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void onPostExecute(final File apk) {
                if (act.isFinishing()) return;
                if (apk == null) {
                    Toast.makeText(act, "下载失败，已打开下载链接", Toast.LENGTH_SHORT).show();
                    act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    return;
                }
                new AlertDialog.Builder(act)
                        .setTitle("v" + latest + " 已下载")
                        .setMessage("已自动匹配 " + assetKeyword + " APK，是否立即安装？")
                        .setPositiveButton("安装", (d, w) -> install(act, apk, url))
                        .setNegativeButton("稍后", null)
                        .show();
            }
        }.execute();
    }

    private static void install(Activity act, File apk, String fallbackUrl) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Uri uri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                uri = Uri.parse("content://" + act.getPackageName() + ".fileprovider/" + apk.getName());
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                uri = Uri.fromFile(apk);
            }
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            act.startActivity(i);
        } catch (Exception e) {
            Toast.makeText(act, "无法启动安装，请手动安装", Toast.LENGTH_SHORT).show();
            try { act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl))); } catch (Exception ignored) { }
        }
    }

    private static String currentVersion(Activity act) {
        try {
            PackageInfo p = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            return p.versionName == null ? "0" : p.versionName;
        } catch (Exception e) { return "0"; }
    }

    private static boolean isNewer(String latest, String current) {
        try {
            String[] a = latest.split("\\.");
            String[] b = current.split("\\.");
            int n = Math.max(a.length, b.length);
            for (int i = 0; i < n; i++) {
                int av = i < a.length ? Integer.parseInt(a[i].replaceAll("[^0-9]", "")) : 0;
                int bv = i < b.length ? Integer.parseInt(b[i].replaceAll("[^0-9]", "")) : 0;
                if (av != bv) return av > bv;
            }
            return false;
        } catch (Exception e) { return !latest.equals(current); }
    }
}
