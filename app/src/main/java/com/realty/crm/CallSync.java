package com.realty.crm;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.CallLog;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Calendar;
import java.util.HashSet;
import java.util.Set;

/**
 * Talks to the CRM on Hostinger:
 *  - sends every new call from the phone's call log
 *  - finds the phone's own call recording and uploads it
 *  - asks for a label after the call
 *  - checks for new property matches
 */
public class CallSync {

    static final String PREFS = "crm2";
    static final long RECORDING_WAIT_MS = 3L * 60 * 60 * 1000; // keep looking for a recording for 3 hours

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** CRM address, always ending with "/" */
    static String baseUrl(Context c) {
        String u = prefs(c).getString("crm_url", "");
        if (u == null || u.trim().isEmpty()) u = c.getString(R.string.app_url);
        return cleanUrl(u);
    }

    static String cleanUrl(String u) {
        u = u == null ? "" : u.trim();
        if (u.isEmpty()) return "";
        if (!u.startsWith("http")) u = "https://" + u;
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        int qm = u.indexOf('?');
        if (qm >= 0) u = u.substring(0, qm);
        if (u.endsWith("index.php")) u = u.substring(0, u.length() - "index.php".length());
        if (!u.endsWith("/")) u = u + "/";
        return u;
    }

    static String token(Context c) {
        String t = prefs(c).getString("token", "");
        return t == null ? "" : t.trim();
    }

    static boolean ready(Context c) {
        return !baseUrl(c).isEmpty() && !token(c).isEmpty();
    }

    static boolean hasPermission(Context c) {
        return c.checkSelfPermission("android.permission.READ_CALL_LOG") == PackageManager.PERMISSION_GRANTED;
    }

    static String audioPermission() {
        return Build.VERSION.SDK_INT >= 33 ? "android.permission.READ_MEDIA_AUDIO" : "android.permission.READ_EXTERNAL_STORAGE";
    }

    static boolean hasAudioPermission(Context c) {
        return c.checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    /** Only calls made AFTER this moment are sent (old call history is not uploaded). */
    static void startFromNowIfNeeded(Context c) {
        if (prefs(c).getLong("lastCallTime", 0L) == 0L) {
            prefs(c).edit().putLong("lastCallTime", System.currentTimeMillis()).apply();
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Calls                                                              */
    /* ------------------------------------------------------------------ */

    /** Sends all new calls. Returns how many were sent. Safe to call often. */
    static synchronized int syncNow(Context c) {
        if (!ready(c) || !hasPermission(c)) return 0;
        SharedPreferences p = prefs(c);
        long last = p.getLong("lastCallTime", 0L);
        if (last == 0L) {
            startFromNowIfNeeded(c);
            return 0;
        }
        boolean workHoursOnly = p.getBoolean("workHoursOnly", false);
        int sent = 0;
        Cursor cur = null;
        try {
            cur = c.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE,
                            CallLog.Calls.DURATION, CallLog.Calls.DATE},
                    CallLog.Calls.DATE + " > ?",
                    new String[]{String.valueOf(last)},
                    CallLog.Calls.DATE + " ASC");
            if (cur == null) return 0;
            while (cur.moveToNext()) {
                String number = cur.getString(0);
                String name = cur.getString(1);
                int type = cur.getInt(2);
                long duration = cur.getLong(3);
                long date = cur.getLong(4);

                String direction = null;
                if (type == CallLog.Calls.OUTGOING_TYPE) direction = "outgoing";
                else if (type == CallLog.Calls.INCOMING_TYPE) direction = "incoming";
                else if (type == CallLog.Calls.MISSED_TYPE || type == CallLog.Calls.REJECTED_TYPE) direction = "missed";

                boolean shouldSend = direction != null && number != null && number.trim().length() > 0
                        && (!workHoursOnly || inWorkHours(date));
                if (shouldSend) {
                    JSONObject r = sendCall(c, number, name, direction, duration, date);
                    if (r == null) break; // no internet or server problem: try again later from this call
                    sent++;
                    long callId = r.optLong("call_id", 0);
                    boolean fresh = System.currentTimeMillis() - (date + duration * 1000L) < 30L * 60 * 1000;
                    if (callId > 0 && duration > 0 && p.getBoolean("uploadRecordings", true)) {
                        addPendingRecording(c, callId, date, duration, number, name);
                    }
                    if (callId > 0 && r.optBoolean("needs_label", false) && fresh) {
                        JSONObject ct = r.optJSONObject("contact");
                        String shown = name;
                        if ((shown == null || shown.isEmpty()) && ct != null) shown = ct.optString("name", "");
                        Notify.askLabel(c, callId, number, shown);
                    }
                }
                last = date;
                p.edit().putLong("lastCallTime", last).apply();
            }
        } catch (Exception e) {
            // ignore, will retry on the next call or in 15 minutes
        } finally {
            if (cur != null) cur.close();
        }
        if (sent > 0) {
            p.edit()
             .putLong("lastSyncAt", System.currentTimeMillis())
             .putInt("syncedCount", p.getInt("syncedCount", 0) + sent)
             .apply();
        }
        return sent;
    }

    /** Monday to Saturday, 8 AM to 9 PM */
    static boolean inWorkHours(long time) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(time);
        int day = cal.get(Calendar.DAY_OF_WEEK);
        int hour = cal.get(Calendar.HOUR_OF_DAY);
        return day != Calendar.SUNDAY && hour >= 8 && hour < 21;
    }

    static JSONObject sendCall(Context c, String number, String name, String direction, long duration, long when) {
        try {
            String body = "number=" + enc(number) + "&name=" + enc(name) + "&type=" + direction
                    + "&duration=" + duration + "&when=" + when;
            JSONObject r = request(c, "call_log", body);
            if (r != null && r.optBoolean("ok", false)) {
                setError(c, "");
                return r;
            }
        } catch (Exception e) {
            setError(c, "No internet / CRM not reachable");
        }
        return null;
    }

    /* ------------------------------------------------------------------ */
    /*  Call recordings (made by the phone's own recorder)                 */
    /* ------------------------------------------------------------------ */

    static synchronized void addPendingRecording(Context c, long callId, long start, long duration, String number, String name) {
        try {
            JSONArray arr = new JSONArray(prefs(c).getString("pendingRec", "[]"));
            JSONObject o = new JSONObject();
            o.put("id", callId);
            o.put("start", start);
            o.put("end", start + duration * 1000L);
            o.put("number", number == null ? "" : number);
            o.put("name", name == null ? "" : name);
            arr.put(o);
            prefs(c).edit().putString("pendingRec", arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    static int pendingRecordings(Context c) {
        try {
            return new JSONArray(prefs(c).getString("pendingRec", "[]")).length();
        } catch (Exception e) {
            return 0;
        }
    }

    /** Looks for the recording of each recent call and uploads it. */
    static synchronized void processRecordings(Context c) {
        if (!ready(c)) return;
        SharedPreferences p = prefs(c);
        if (!p.getBoolean("uploadRecordings", true) || !hasAudioPermission(c)) return;
        try {
            JSONArray arr = new JSONArray(p.getString("pendingRec", "[]"));
            JSONArray keep = new JSONArray();
            long now = System.currentTimeMillis();
            Set<String> used = new HashSet<String>(p.getStringSet("usedRec", new HashSet<String>()));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (now - o.getLong("end") > RECORDING_WAIT_MS) continue; // give up on this one
                long[] found = findRecording(c, o.getLong("start"), o.getLong("end"), o.optString("number"), o.optString("name"), used);
                if (found == null) {
                    keep.put(o);
                    continue;
                }
                Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, found[0]);
                if (upload(c, o.getLong("id"), uri)) {
                    used.add(String.valueOf(found[0]));
                    p.edit().putInt("recCount", p.getInt("recCount", 0) + 1).apply();
                } else {
                    keep.put(o);
                }
            }
            // remember only the newest 300 uploaded files
            if (used.size() > 300) used = new HashSet<String>();
            p.edit().putString("pendingRec", keep.toString()).putStringSet("usedRec", used).apply();
        } catch (Exception ignored) {
        }
    }

    /** Returns {mediaId} of the best matching audio file, or null. */
    static long[] findRecording(Context c, long start, long end, String number, String name, Set<String> used) {
        ContentResolver cr = c.getContentResolver();
        boolean q = Build.VERSION.SDK_INT >= 29;
        String pathCol = q ? "relative_path" : "_data";
        String[] proj = new String[]{MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.SIZE, pathCol};
        long from = start / 1000 - 90;
        long to = end / 1000 + 20 * 60;
        String digits = number == null ? "" : number.replaceAll("\\D", "");
        String last6 = digits.length() >= 6 ? digits.substring(digits.length() - 6) : "";
        String lname = name == null ? "" : name.trim().toLowerCase();
        Cursor cur = null;
        long bestId = -1;
        int bestScore = 0;
        long bestGap = Long.MAX_VALUE;
        try {
            cur = cr.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj,
                    MediaStore.Audio.Media.DATE_ADDED + ">=? AND " + MediaStore.Audio.Media.DATE_ADDED + "<=?",
                    new String[]{String.valueOf(from), String.valueOf(to)}, null);
            if (cur == null) return null;
            while (cur.moveToNext()) {
                long id = cur.getLong(0);
                if (used.contains(String.valueOf(id))) continue;
                String file = cur.getString(1) == null ? "" : cur.getString(1);
                long added = cur.getLong(2);
                long size = cur.getLong(3);
                String path = cur.getString(4) == null ? "" : cur.getString(4);
                if (size <= 0) continue;
                String all = (path + "/" + file).toLowerCase();
                String allDigits = file.replaceAll("\\D", "");
                int score = 0;
                if (last6.length() == 6 && allDigits.contains(last6)) score += 5;
                if (lname.length() > 2 && all.contains(lname)) score += 3;
                if (all.contains("call")) score += 3;
                if (all.contains("record") || all.contains("rec_") || all.contains("/rec")) score += 1;
                if (score < 3) continue; // not a call recording (e.g. a WhatsApp voice note)
                long gap = Math.abs(added - end / 1000);
                if (score > bestScore || (score == bestScore && gap < bestGap)) {
                    bestScore = score;
                    bestGap = gap;
                    bestId = id;
                }
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (cur != null) cur.close();
        }
        return bestId >= 0 ? new long[]{bestId} : null;
    }

    static boolean upload(Context c, long callId, Uri uri) {
        HttpURLConnection con = null;
        InputStream in = null;
        try {
            ContentResolver cr = c.getContentResolver();
            String fileName = "recording.m4a";
            Cursor n = cr.query(uri, new String[]{MediaStore.Audio.Media.DISPLAY_NAME}, null, null, null);
            if (n != null) {
                if (n.moveToFirst() && n.getString(0) != null) fileName = n.getString(0);
                n.close();
            }
            fileName = fileName.replaceAll("[\"\\r\\n]", "_");
            long length;
            AssetFileDescriptor afd = cr.openAssetFileDescriptor(uri, "r");
            if (afd == null) return false;
            length = afd.getLength();
            afd.close();
            if (length <= 0 || length > 60L * 1024 * 1024) return length > 60L * 1024 * 1024; // skip files over 60 MB

            String b = "----YugamCRM" + System.currentTimeMillis();
            byte[] head = ("--" + b + "\r\nContent-Disposition: form-data; name=\"call_id\"\r\n\r\n" + callId + "\r\n"
                    + "--" + b + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + fileName + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n").getBytes("UTF-8");
            byte[] tail = ("\r\n--" + b + "--\r\n").getBytes("UTF-8");

            con = open(c, "upload_recording");
            con.setDoOutput(true);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + b);
            con.setFixedLengthStreamingMode(head.length + length + tail.length);
            con.setReadTimeout(120000);
            OutputStream os = con.getOutputStream();
            os.write(head);
            in = cr.openInputStream(uri);
            if (in == null) return false;
            byte[] buf = new byte[64 * 1024];
            int r;
            while ((r = in.read(buf)) != -1) os.write(buf, 0, r);
            os.write(tail);
            os.flush();
            os.close();
            JSONObject res = readJson(c, con);
            return res != null && res.optBoolean("ok", false);
        } catch (Exception e) {
            return false;
        } finally {
            try { if (in != null) in.close(); } catch (Exception ignored) { }
            if (con != null) con.disconnect();
        }
    }

    /* ------------------------------------------------------------------ */
    /*  Property match alerts                                              */
    /* ------------------------------------------------------------------ */

    static void checkAlerts(Context c) {
        if (!ready(c)) return;
        SharedPreferences p = prefs(c);
        long after = p.getLong("alertId", -1);
        try {
            HttpURLConnection con = open(c, "alerts&after_id=" + Math.max(after, 0));
            JSONObject r = readJson(c, con);
            con.disconnect();
            if (r == null) return;
            long lastId = r.optLong("last_id", 0);
            if (after < 0) { // first time: don't flood with old matches
                p.edit().putLong("alertId", lastId).apply();
                return;
            }
            JSONArray a = r.optJSONArray("alerts");
            long max = after;
            if (a != null) {
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    Notify.match(c, o.optLong("id"), o.optString("title"), o.optString("text"));
                    max = Math.max(max, o.optLong("id"));
                }
            }
            p.edit().putLong("alertId", max).apply();
        } catch (Exception ignored) {
        }
    }

    /* ------------------------------------------------------------------ */
    /*  HTTP helpers                                                       */
    /* ------------------------------------------------------------------ */

    static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    static HttpURLConnection open(Context c, String action) throws Exception {
        URL url = new URL(baseUrl(c) + "api.php?action=" + action + "&token=" + enc(token(c)));
        HttpURLConnection con = (HttpURLConnection) url.openConnection();
        con.setConnectTimeout(20000);
        con.setReadTimeout(40000);
        con.setRequestProperty("X-Token", token(c));
        con.setRequestProperty("User-Agent", "RealtyCRMApp/2.0");
        return con;
    }

    static JSONObject request(Context c, String action, String formBody) throws Exception {
        HttpURLConnection con = open(c, action);
        try {
            con.setDoOutput(true);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            byte[] data = formBody.getBytes("UTF-8");
            con.setFixedLengthStreamingMode(data.length);
            OutputStream os = con.getOutputStream();
            os.write(data);
            os.close();
            return readJson(c, con);
        } finally {
            con.disconnect();
        }
    }

    static JSONObject readJson(Context c, HttpURLConnection con) throws Exception {
        int code = con.getResponseCode();
        InputStream is = code < 400 ? con.getInputStream() : con.getErrorStream();
        String text = is == null ? "" : readAll(is);
        if (code == 401) {
            setError(c, "Logged out — open the app and log in again");
            return null;
        }
        if (code != 200) {
            setError(c, "CRM problem (" + code + ")");
            return null;
        }
        return new JSONObject(text);
    }

    static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = is.read(buf)) != -1) bo.write(buf, 0, r);
        is.close();
        return bo.toString("UTF-8");
    }

    static void setError(Context c, String e) {
        prefs(c).edit().putString("lastError", e).apply();
    }

    /** Logs in with mobile + password. Returns null on success, or an error message. */
    static String login(Context c, String url, String phone, String password) {
        HttpURLConnection con = null;
        try {
            String base = cleanUrl(url);
            con = (HttpURLConnection) new URL(base + "api.php?action=login").openConnection();
            con.setConnectTimeout(20000);
            con.setReadTimeout(30000);
            con.setDoOutput(true);
            con.setRequestMethod("POST");
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
            con.setRequestProperty("User-Agent", "RealtyCRMApp/2.0");
            byte[] data = ("phone=" + enc(phone) + "&password=" + enc(password)).getBytes("UTF-8");
            con.setFixedLengthStreamingMode(data.length);
            OutputStream os = con.getOutputStream();
            os.write(data);
            os.close();
            int code = con.getResponseCode();
            InputStream is = code < 400 ? con.getInputStream() : con.getErrorStream();
            String text = is == null ? "" : readAll(is);
            JSONObject r;
            try {
                r = new JSONObject(text);
            } catch (Exception e) {
                return "This address is not your CRM. Check the CRM address.";
            }
            if (code != 200 || r.has("error")) return r.optString("error", "Login failed");
            JSONObject u = r.getJSONObject("user");
            prefs(c).edit()
                    .putString("crm_url", base)
                    .putString("token", r.getString("token"))
                    .putString("userName", u.optString("name"))
                    .putString("company", r.optString("company"))
                    .putString("lastError", "")
                    .apply();
            return null;
        } catch (java.net.UnknownHostException e) {
            return "CRM address not found. Check the address and your internet.";
        } catch (Exception e) {
            return "Could not connect: " + e.getMessage();
        } finally {
            if (con != null) con.disconnect();
        }
    }
}
