package com.car.cast.receiver;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.AsyncTask;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

public class Updater {
    private static final String API = "https://api.github.com/repos/BeYourDreams/carplayAndroid/releases/latest";

    public static void check(final Activity act, final String assetKeyword) { check(act, assetKeyword, true); }
    public static void check(final Activity act, final String assetKeyword, final boolean silent) {
        new AsyncTask<Void, Void, String[]>() {
            @Override protected String[] doInBackground(Void... v) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(API).openConnection();
                    c.setRequestProperty("Accept", "application/vnd.github+json");
                    c.setConnectTimeout(5000);
                    c.setReadTimeout(5000);
                    BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line; while ((line = br.readLine()) != null) sb.append(line);
                    br.close();
                    JSONObject json = new JSONObject(sb.toString());
                    String tag = json.optString("tag_name", "");
                    String latest = tag.startsWith("v") ? tag.substring(1) : tag;
                    String url = json.optString("html_url", "");
                    JSONArray assets = json.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            JSONObject a = assets.getJSONObject(i);
                            String name = a.optString("name", "");
                            if (name.toLowerCase().contains(assetKeyword)) {
                                url = a.optString("browser_download_url", url);
                                break;
                            }
                        }
                    }
                    return new String[] { latest, url };
                } catch (Exception e) {
                    return null;
                }
            }
            @Override protected void onPostExecute(String[] r) {
                if (act.isFinishing()) return;
                if (r == null) { if (!silent) android.widget.Toast.makeText(act, "检查更新失败", android.widget.Toast.LENGTH_SHORT).show(); return; }
                final String latest = r[0];
                final String url = r[1];
                if (latest.isEmpty() || !isNewer(latest, currentVersion(act))) {
                    if (!silent) android.widget.Toast.makeText(act, "已是最新版本 v" + currentVersion(act), android.widget.Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(act)
                        .setTitle("发现新版本 v" + latest)
                        .setMessage("当前 v" + currentVersion(act) + "，是否下载更新？")
                        .setPositiveButton("下载", (d, w) -> act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))))
                        .setNegativeButton("稍后", null)
                        .show();
            }
        }.execute();
    }

    private static String currentVersion(Activity act) {
        try {
            PackageInfo p = act.getPackageManager().getPackageInfo(act.getPackageName(), 0);
            return p.versionName == null ? "0" : p.versionName;
        } catch (Exception e) { return "0"; }
    }

    private static boolean isNewer(String latest, String current) {
        // ponytail: simple numeric compare; ceiling = non-numeric suffixes; upgrade path = semver parser.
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
