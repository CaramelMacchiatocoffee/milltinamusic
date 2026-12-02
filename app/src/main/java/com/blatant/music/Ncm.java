package com.blatant.music;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * NetEase Cloud Music's own web (weapi) and desktop (eapi) endpoints, ported from the
 * 1.7.10 client's NcmApi. Only the transport lives here: encryption, cookies, HTTP.
 * The app parses the answers itself. Plain Java so it can be run on a desktop JVM too.
 */
public final class Ncm {
    /** Where the cookies live between runs. */
    public interface Store {
        String load();

        void save(String text);
    }

    private static final String WEAPI_KEY = "0CoJUm6Qyw8W8jud";
    private static final String IV = "0102030405060708";
    private static final String EAPI_KEY = "e82ckenh8dichen8";
    private static final BigInteger RSA_MODULUS = new BigInteger(
            "e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec"
            + "4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d81"
            + "3cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7", 16);
    private static final BigInteger RSA_EXPONENT = BigInteger.valueOf(0x10001);
    private static final String BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String WEB = "https://music.163.com";
    private static final String PC = "https://interface.music.163.com";
    private static final String WEB_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36 Edg/124.0.0.0";
    private static final String PC_AGENT = "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/91.0.4472.164 NeteaseMusicDesktop/3.0.18.203152";
    private static final String APP_VERSION = "3.0.18.203152";
    private static final String APP = "https://interface3.music.163.com";
    private static final String ANDROID_VERSION = "9.5.61";
    private static final String ANDROID_AGENT = "NeteaseMusic/9.5.61.260802021928(9005061);Dalvik/2.1.0 (Linux; U; Android 15; PJZ110 Build/AP3A.240617.008)";
    /** NeteaseCloudMusicApi's fixed anti-cheat token for subscribe calls. */
    private static final String CHECK_TOKEN = "9ca17ae2e6ffcda170e2e6ee8af14fbabdb988f225b3868eb2c15a879b9a83d274a790ac8ff54a97b889d5d42af0feaec3b92af58cff99c470a7eafd88f75e839a9ea7c14e909da883e83fb692a3abdb6b92adee9e";
    /** The cookies worth keeping; NetEase sets a dozen more that change nothing here. */
    private static final String[] KEPT = {"MUSIC_U", "MUSIC_A", "__csrf", "NMTID"};
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<String, String> cookies = new LinkedHashMap<>();
    private final Store store;

    /** Called with how long each request took, for the log. */
    public interface Log {
        void line(String text);
    }

    public volatile Log log;

    public Ncm(Store store) {
        this.store = store;
        load();
        if (!cookies.containsKey("deviceId")) {
            cookies.put("deviceId", randomHex(26).toUpperCase());
            save();
        }
    }

    public synchronized boolean loggedIn() {
        return cookies.containsKey("MUSIC_U");
    }

    /** Signs out locally: the device id stays, everything else goes. */
    public synchronized void logout() {
        String device = cookies.get("deviceId");
        cookies.clear();
        cookies.put("deviceId", device);
        save();
    }

    /**
     * Takes the cookies from a sign-in page or a pasted value: either a Cookie header
     * ("a=1; MUSIC_U=...") or a bare MUSIC_U. True when a MUSIC_U came with it.
     */
    public synchronized boolean signIn(String text) {
        if (text == null) return false;
        text = text.trim();
        boolean got = false;
        if (!text.contains("=")) {
            if (text.isEmpty()) return false;
            cookies.remove("MUSIC_A");
            cookies.put("MUSIC_U", text);
            got = true;
        } else {
            for (String part : text.split(";")) {
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                String name = part.substring(0, eq).trim();
                String value = part.substring(eq + 1).trim();
                if (!kept(name) || value.isEmpty()) continue;
                cookies.put(name, value);
                got |= name.equals("MUSIC_U");
            }
            if (got) cookies.remove("MUSIC_A");
        }
        save();
        return got;
    }

    // ---- requests -------------------------------------------------------------------

    /** music.163.com/weapi + path, the web player's encrypted form. Answers the JSON text. */
    public String weapi(String path, String json) throws IOException {
        String csrf;
        synchronized (this) {
            csrf = cookies.get("__csrf");
        }
        JSONObject data = object(json);
        try {
            data.put("csrf_token", csrf == null ? "" : csrf);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        String secret = randomBase62(16);
        String params = aesCbc(aesCbc(data.toString(), WEAPI_KEY), secret);
        String reversed = new StringBuilder(secret).reverse().toString();
        StringBuilder key = new StringBuilder(
                new BigInteger(1, reversed.getBytes(StandardCharsets.UTF_8)).modPow(RSA_EXPONENT, RSA_MODULUS).toString(16));
        while (key.length() < 256) key.insert(0, '0');
        String body = "params=" + URLEncoder.encode(params, "UTF-8") + "&encSecKey=" + key;
        String query = path.indexOf('?') >= 0 ? "&" : "?";
        return request(WEB + "/weapi" + path + query + "csrf_token=" + (csrf == null ? "" : csrf), body, WEB_AGENT, null);
    }

    /** The desktop app's eapi; [path] starts with /api/. Answers the JSON text. */
    private String eapi(String path, String json, boolean checked) throws IOException {
        return eapi(path, json, checked, false);
    }

    /**
     * eapi as the Android app asks: os=android in the header and the cookies. The home
     * page picks (推荐歌单 and the other blocks) are made per client, so asked as the
     * desktop app they are not the ones the phone app shows.
     */
    public String appEapi(String path, String json) throws IOException {
        return eapi(path, json, false, true);
    }

    private String eapi(String path, String json, boolean checked, boolean android) throws IOException {
        JSONObject data = object(json);
        JSONObject header = new JSONObject();
        try {
            synchronized (this) {
                header.put("osver", android ? "15" : "Microsoft-Windows-10-Professional-build-19045-64bit");
                header.put("deviceId", cookies.get("deviceId"));
                header.put("appver", android ? ANDROID_VERSION : APP_VERSION);
                header.put("versioncode", android ? "9005061" : "140");
                if (android) header.put("mobilename", "PJZ110");
                header.put("buildver", String.valueOf(System.currentTimeMillis() / 1000L));
                header.put("resolution", android ? "1080x2412" : "1920x1080");
                header.put("os", android ? "android" : "pc");
                header.put("channel", android ? "oppo" : "netease");
                header.put("requestId", System.currentTimeMillis() + "_" + (1000 + RANDOM.nextInt(9000)));
                String csrf = cookies.get("__csrf");
                if (csrf != null) header.put("__csrf", csrf);
                if (cookies.containsKey("MUSIC_U")) {
                    header.put("MUSIC_U", cookies.get("MUSIC_U"));
                } else if (cookies.containsKey("MUSIC_A")) {
                    header.put("MUSIC_A", cookies.get("MUSIC_A"));
                }
            }
            data.put("header", header);
            data.put("e_r", false);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        String text = data.toString();
        String digest = hex(md5(("nobody" + path + "use" + text + "md5forencrypt").getBytes(StandardCharsets.UTF_8)));
        String message = path + "-36cd479b6b5-" + text + "-36cd479b6b5-" + digest;
        String params;
        try {
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(EAPI_KEY.getBytes(StandardCharsets.UTF_8), "AES"));
            params = hex(cipher.doFinal(message.getBytes(StandardCharsets.UTF_8))).toUpperCase();
        } catch (Exception e) {
            throw new IOException(e);
        }
        if (!android) {
            return request(PC + "/eapi" + path.substring("/api".length()), "params=" + params, PC_AGENT, checked ? CHECK_TOKEN : null);
        }
        // The app sends its header fields as the cookies too.
        StringBuilder cookie = new StringBuilder();
        for (java.util.Iterator<String> it = header.keys(); it.hasNext(); ) {
            String k = it.next();
            if (k.equals("requestId")) continue;
            if (cookie.length() > 0) cookie.append("; ");
            cookie.append(k).append('=').append(header.optString(k));
        }
        synchronized (this) {
            String nmtid = cookies.get("NMTID");
            if (nmtid != null) cookie.append("; NMTID=").append(nmtid);
        }
        return request(APP + "/eapi" + path.substring("/api".length()), "params=" + params, ANDROID_AGENT, null, cookie.toString());
    }

    /** eapi with the anti-cheat token some writes want (saving a playlist). */
    public String eapiChecked(String path, String json) throws IOException {
        return eapi(path, json, true);
    }

    public String eapi(String path, String json) throws IOException {
        return eapi(path, json, false);
    }

    /**
     * Uploads a JPEG to NetEase's picture store, the way the web player does, and answers
     * its picture id, which avatar and playlist-cover updates take.
     */
    public String uploadImage(byte[] jpeg, String name) throws IOException {
        try {
            JSONObject data = new JSONObject();
            data.put("bucket", "yyimgs");
            data.put("ext", "jpg");
            data.put("filename", name);
            data.put("local", false);
            data.put("nos_product", 0);
            data.put("return_body", "{\"code\":200,\"size\":\"$(ObjectSize)\"}");
            data.put("type", "other");
            JSONObject answer = new JSONObject(weapi("/nos/token/alloc", data.toString()));
            JSONObject result = answer.optJSONObject("result");
            if (result == null) throw new IOException("No upload slot: " + answer.optInt("code"));
            String key = result.getString("objectKey");
            HttpURLConnection c = (HttpURLConnection) new URL(
                    "https://nosup-hz1.127.net/yyimgs/" + key + "?offset=0&complete=true&version=1.0").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(30000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("x-nos-token", result.getString("token"));
            c.setRequestProperty("Content-Type", "image/jpeg");
            c.setFixedLengthStreamingMode(jpeg.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(jpeg);
            }
            int status = c.getResponseCode();
            InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
            Log l = log;
            if (l != null) l.line("upload " + key + " " + status + " " + jpeg.length / 1024 + " KB " + text);
            if (status != 200) throw new IOException("Upload failed: HTTP " + status);
            return result.get("docId").toString();
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** A plain GET on music.163.com with the cookies (lyrics). */
    public String get(String url) throws IOException {
        return request(url, null, WEB_AGENT, null);
    }

    /** The play address of one song, or null when NetEase gives none. Signs in as a guest first if needed. */
    public JSONObject songUrl(long id, String level) throws IOException {
        anonymous();
        JSONObject data = new JSONObject();
        try {
            data.put("ids", "[" + id + "]");
            data.put("level", level);
            data.put("encodeType", level.equals("lossless") || level.equals("hires") ? "flac" : "mp3");
            JSONObject answer = new JSONObject(eapi("/api/song/enhance/player/url/v1", data.toString()));
            JSONArray list = answer.optJSONArray("data");
            if (list == null || list.length() == 0) return null;
            JSONObject one = list.getJSONObject(0);
            return one.isNull("url") ? null : one;
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    /** NetEase hands out play addresses only to a signed-in user or a registered guest. */
    private void anonymous() throws IOException {
        String device;
        synchronized (this) {
            if (cookies.containsKey("MUSIC_U") || cookies.containsKey("MUSIC_A")) return;
            device = cookies.get("deviceId");
        }
        String xorKey = "3go8&$8*3*3h0k(2)2";
        StringBuilder xored = new StringBuilder();
        for (int i = 0; i < device.length(); i++) {
            xored.append((char) (device.charAt(i) ^ xorKey.charAt(i % xorKey.length())));
        }
        String hash = Base64.getEncoder().encodeToString(md5(xored.toString().getBytes(StandardCharsets.UTF_8)));
        JSONObject data = new JSONObject();
        try {
            data.put("username", Base64.getEncoder().encodeToString(
                    (device + " " + hash).getBytes(StandardCharsets.UTF_8)));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        weapi("/register/anonimous", data.toString());
    }

    private String request(String address, String body, String agent, String antiCheat) throws IOException {
        return request(address, body, agent, antiCheat, null);
    }

    private String request(String address, String body, String agent, String antiCheat, String cookie) throws IOException {
        long start = System.nanoTime();
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", agent);
        if (cookie == null) c.setRequestProperty("Referer", "https://music.163.com/");
        c.setRequestProperty("Cookie", cookie != null ? cookie : cookieHeader());
        if (antiCheat != null) c.setRequestProperty("X-antiCheatToken", antiCheat);
        if (body != null) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(bytes);
            }
        }
        int status = c.getResponseCode();
        keepCookies(c);
        InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
        if (in == null) throw new IOException("HTTP " + status);
        String text;
        try {
            text = new String(readAll(in), StandardCharsets.UTF_8);
        } finally {
            in.close();
        }
        Log l = log;
        if (l != null) {
            String path = address.replaceFirst("^https?://[^/]+", "").replaceFirst("\\?.*", "");
            l.line(path + " " + status + " " + text.length() / 1024 + " KB " + (System.nanoTime() - start) / 1000000 + " ms");
        }
        return text;
    }

    private synchronized String cookieHeader() {
        StringBuilder h = new StringBuilder("__remember_me=true; os=pc; appver=").append(APP_VERSION);
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            h.append("; ").append(e.getKey()).append('=').append(e.getValue());
        }
        return h.toString();
    }

    private static boolean kept(String name) {
        for (String k : KEPT) {
            if (k.equals(name)) return true;
        }
        return false;
    }

    private synchronized void keepCookies(HttpURLConnection c) {
        boolean changed = false;
        for (Map.Entry<String, List<String>> field : c.getHeaderFields().entrySet()) {
            if (field.getKey() == null || !field.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String line : field.getValue()) {
                String pair = line.split(";", 2)[0];
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String name = pair.substring(0, eq).trim();
                String value = pair.substring(eq + 1).trim();
                if (!kept(name)) continue;
                if (value.isEmpty() || line.toLowerCase().contains("max-age=0")) {
                    changed |= cookies.remove(name) != null;
                } else if (!value.equals(cookies.get(name))) {
                    cookies.put(name, value);
                    changed = true;
                }
            }
        }
        if (changed) save();
    }

    private synchronized void load() {
        String text = store.load();
        if (text == null) return;
        try {
            JSONObject saved = new JSONObject(text);
            for (java.util.Iterator<String> it = saved.keys(); it.hasNext(); ) {
                String k = it.next();
                cookies.put(k, saved.getString(k));
            }
        } catch (JSONException ignored) {
            // Starts as a new device.
        }
    }

    private synchronized void save() {
        store.save(new JSONObject(cookies).toString());
    }

    // ---- helpers --------------------------------------------------------------------

    private static JSONObject object(String json) throws IOException {
        try {
            return json == null || json.isEmpty() ? new JSONObject() : new JSONObject(json);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }

    private static String aesCbc(String text, String key) throws IOException {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES"),
                    new IvParameterSpec(IV.getBytes(StandardCharsets.UTF_8)));
            return Base64.getEncoder().encodeToString(cipher.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    private static byte[] md5(byte[] bytes) throws IOException {
        try {
            return MessageDigest.getInstance("MD5").digest(bytes);
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder t = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            t.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return t.toString();
    }

    private static String randomBase62(int length) {
        StringBuilder t = new StringBuilder(length);
        for (int i = 0; i < length; i++) t.append(BASE62.charAt(RANDOM.nextInt(BASE62.length())));
        return t.toString();
    }

    private static String randomHex(int length) {
        byte[] bytes = new byte[(length + 1) / 2];
        RANDOM.nextBytes(bytes);
        return hex(bytes).substring(0, length);
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
