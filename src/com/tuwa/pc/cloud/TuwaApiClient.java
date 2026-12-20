package com.tuwa.pc.cloud;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * 途蛙云端 API 客户端 —— 从 Android 版 TuwaApiClient 移植到纯 Java（去掉 Kotlin/Android 依赖）。
 *
 * 用于短信登录、拉取云端资源目录、下载书籍/字体/封面。
 * 接口与字段名严格对齐反编译源码，拿到真实 JSON 样本后可微调。
 */
public class TuwaApiClient {

    public static final String BASE_URL = "http://prod.app.tuwa.starot.com";
    public static final String FILE_BASE_URL = "http://p.s3.tuwa.starot.com";
    public static final String FIRM_URL = "http://prod.study.tuwa.starot.com/wms/firm?ver=0";
    private static final int TIMEOUT = 15000;

    private String token = "";
    private String userId = "";
    private String phone = "";
    private String bindCode = "";
    private long tokenExpired;
    private String lastError = "";
    private String lastResponse = "";

    /** 日志回调（把云端操作实时打到主界面日志区）。 */
    private final Consumer<String> logger;

    public TuwaApiClient(Consumer<String> logger) {
        this.logger = logger != null ? logger : s -> {};
    }

    private void log(String s) {
        logger.accept(s);
    }

    // ------------------------------------------------------------------
    // 登录
    // ------------------------------------------------------------------

    /** 发送短信验证码。 */
    public boolean sendSms(String phone) {
        try {
            String url = BASE_URL + "/ums/send/sms?phone=" + phone;
            HttpURLConnection conn = createConnection(url, "GET");
            conn.getResponseCode();
            String body = readBody(conn);
            conn.disconnect();
            lastResponse = take(body, 300);
            JSONObject json = new JSONObject(body);
            int code = json.optInt("code");
            if (code == 200) {
                lastError = "";
                log("[云端] 验证码已发送");
                return true;
            }
            lastError = json.optString("message", "未知错误");
            log("[云端] 发送验证码失败: code=" + code + " " + lastError);
            return false;
        } catch (Exception e) {
            lastError = msg(e, "网络异常");
            log("[云端] 发送验证码异常: " + lastError);
            return false;
        }
    }

    /** 短信登录，成功保存 token。 */
    public boolean login(String phone, String code) {
        try {
            HttpURLConnection conn = createConnection(BASE_URL + "/ums/login/sms", "POST");
            String params = "phone=" + phone + "&code=" + code + "&type=android";
            conn.setDoOutput(true); // POST 写请求体必须开启，否则 getOutputStream() 抛异常
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            OutputStream os = conn.getOutputStream();
            os.write(params.getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            String body = readBody(conn);
            conn.disconnect();
            lastResponse = take(body, 300);
            JSONObject json = new JSONObject(body);
            int respCode = json.optInt("code");
            if (respCode != 200) {
                lastError = json.optString("message", "登录失败");
                log("[云端] 登录失败: code=" + respCode + " " + lastError);
                return false;
            }
            JSONObject data = json.optJSONObject("data");
            if (data == null) {
                lastError = "登录响应无 data 字段: " + lastResponse;
                log("[云端] " + lastError);
                return false;
            }
            this.token = data.optString("token", "");
            this.userId = data.optString("userId", "");
            this.phone = data.optString("phone", phone);
            this.bindCode = data.optString("bindCode", "");
            this.tokenExpired = data.optLong("expired", 0L);
            lastError = "";
            log("[云端] 登录成功 userId=" + userId + " token=" + mask(token));
            return !token.isEmpty();
        } catch (Exception e) {
            lastError = msg(e, "登录异常");
            log("[云端] 登录异常: " + lastError);
            return false;
        }
    }

    public boolean isLoggedIn() {
        return token != null && !token.isEmpty();
    }

    // ------------------------------------------------------------------
    // 设备 / 分类 / 资源目录
    // ------------------------------------------------------------------

    /** 获取宝宝（孩子）列表。 */
    public List<Baby> getBabyList() {
        List<Baby> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(BASE_URL + "/ums/baby/list", "GET");
            String body = readBody(conn);
            conn.disconnect();
            lastResponse = take(body, 500);
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") != 200) {
                lastError = "code=" + json.optInt("code") + ", msg=" + json.optString("message");
                return list;
            }
            JSONArray arr = json.optJSONArray("data");
            if (arr == null) {
                lastError = "data 字段不是数组";
                return list;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                list.add(new Baby(
                        o.optString("id", ""),
                        o.optString("nickname", ""),
                        o.optString("avatar", ""),
                        o.optInt("gender", 1),
                        o.optInt("year", 0),
                        o.optInt("month", 0),
                        o.optInt("grade", 0),
                        o.optString("testingCovidUrl", "")));
            }
        } catch (Exception e) {
            lastError = msg(e, "获取宝宝列表异常");
            log("[云端] " + lastError);
        }
        return list;
    }

    /** 获取某宝宝名下的设备产品（含 rid）。 */
    public List<Product> getProducts(String babyId) {
        List<Product> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(BASE_URL + "/ums/baby/product?id=" + babyId, "GET");
            String body = readBody(conn);
            conn.disconnect();
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") == 200) {
                JSONArray arr = json.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        list.add(new Product(
                                o.optInt("productId", 0),
                                o.optString("name", ""),
                                o.optString("sn", ""),
                                o.optString("mac", ""),
                                o.optInt("rid", 0),
                                o.optInt("cid", 0),
                                o.optString("cname", ""),
                                o.optLong("bindTime", 0L)));
                    }
                }
            }
        } catch (Exception e) {
            lastError = msg(e, "获取产品列表异常");
        }
        return list;
    }

    /** 获取功能分类。 */
    public List<Category> getCategories(int rid) {
        List<Category> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(BASE_URL + "/ums/study/category?rId=" + rid + "&cId=0", "GET");
            String body = readBody(conn);
            conn.disconnect();
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") == 200) {
                JSONArray arr = json.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        list.add(new Category(o.optInt("id", 0), o.optString("name", ""),
                                o.optString("cover", ""), o.optString("icon", "")));
                    }
                }
            }
        } catch (Exception e) {
            lastError = msg(e, "获取分类异常");
        }
        return list;
    }

    /** 获取学段（某功能分类下的子分类），如背单词下有小学/初中/高中。 */
    public List<Category> getStages(int rid, int funcCid) {
        List<Category> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(
                    BASE_URL + "/ums/study/category?rId=" + rid + "&cId=" + funcCid, "GET");
            String body = readBody(conn);
            conn.disconnect();
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") == 200) {
                JSONArray arr = json.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        list.add(new Category(o.optInt("id", 0), o.optString("name", ""),
                                o.optString("cover", ""), o.optString("icon", "")));
                    }
                }
            }
        } catch (Exception e) {
            lastError = msg(e, "获取学段异常");
        }
        return list;
    }

    /**
     * 获取出版社组（某学段下）。每组含直属 books 与子出版社 press 列表。
     * 对应 /ums/study/press?rId=&cId=&lock=2
     */
    public List<PressGroup> getPressGroups(int rid, int stageId) {
        List<PressGroup> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(
                    BASE_URL + "/ums/study/press?rId=" + rid + "&cId=" + stageId + "&lock=2", "GET");
            String body = readBody(conn);
            conn.disconnect();
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") == 200) {
                JSONArray arr = json.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        int gid = o.optInt("id", 0);
                        String gname = o.optString("name", "");
                        List<Category> subPresses = new ArrayList<>();
                        JSONArray spArr = o.optJSONArray("press");
                        if (spArr != null) {
                            for (int j = 0; j < spArr.length(); j++) {
                                JSONObject sp = spArr.getJSONObject(j);
                                subPresses.add(new Category(sp.optInt("id", 0),
                                        sp.optString("name", ""), sp.optString("cover", ""),
                                        sp.optString("icon", "")));
                            }
                        }
                        List<CloudBook> books = new ArrayList<>();
                        JSONArray bkArr = o.optJSONArray("books");
                        if (bkArr != null) {
                            for (int k = 0; k < bkArr.length(); k++) {
                                books.add(parseCloudBook(bkArr.getJSONObject(k), 0));
                            }
                        }
                        list.add(new PressGroup(gid, gname, subPresses, books));
                    }
                }
            }
        } catch (Exception e) {
            lastError = msg(e, "获取出版社组异常");
        }
        return list;
    }

    /**
     * 获取资源目录（分类 + 书籍）。这是云同步的核心接口。
     * 对应 /ums/study/progress?rId=
     */
    public List<CategoryWithBooks> getProgress(int rid) {
        List<CategoryWithBooks> result = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(BASE_URL + "/ums/study/progress?rId=" + rid, "GET");
            String body = readBody(conn);
            conn.disconnect();
            lastResponse = take(body, 500);
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") != 200) {
                lastError = "code=" + json.optInt("code") + ", msg=" + json.optString("message");
                log("[云端] 资源目录失败: " + lastError);
                return result;
            }
            JSONArray dataArray = json.optJSONArray("data");
            if (dataArray == null) {
                lastError = "data 字段不是数组";
                return result;
            }
            for (int i = 0; i < dataArray.length(); i++) {
                JSONObject catObj = dataArray.getJSONObject(i);
                int cid = catObj.optInt("cid", 0);
                String catName = catObj.optString("name", "");
                String catCover = catObj.optString("cover", "");
                String catIcon = catObj.optString("icon", "");
                List<CloudBook> books = new ArrayList<>();
                JSONArray bookArr = catObj.optJSONArray("list");
                if (bookArr != null) {
                    for (int j = 0; j < bookArr.length(); j++) {
                        JSONObject b = bookArr.getJSONObject(j);
                        books.add(parseCloudBook(b, cid));
                    }
                }
                result.add(new CategoryWithBooks(new Category(cid, catName, catCover, catIcon), books));
            }
            lastError = "";
        } catch (Exception e) {
            lastError = msg(e, "获取资源目录异常");
            log("[云端] " + lastError);
        }
        return result;
    }

    /** 按分类取书籍列表（对应 /ums/study/book）。 */
    public List<CloudBook> getBooks(int rid, int cId) {
        List<CloudBook> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(
                    BASE_URL + "/ums/study/book?rId=" + rid + "&cId=" + cId + "&lock=2", "GET");
            String body = readBody(conn);
            conn.disconnect();
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") == 200) {
                JSONArray arr = json.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        list.add(parseCloudBook(arr.getJSONObject(i), cId));
                    }
                }
            }
        } catch (Exception e) {
            lastError = msg(e, "获取书籍列表异常");
        }
        return list;
    }

    /** 电子书专区列表（对应 /wms/custom/ebook/list）。 */
    public List<CloudBook> getCustomEbookList(int pageNum) {
        List<CloudBook> list = new ArrayList<>();
        try {
            HttpURLConnection conn = createConnection(
                    BASE_URL + "/wms/custom/ebook/list?pageNum=" + pageNum, "GET");
            String body = readBody(conn);
            conn.disconnect();
            JSONObject json = new JSONObject(body);
            if (json.optInt("code") == 200) {
                JSONArray arr = json.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        int bookId = o.optInt("id", 0);
                        CloudBook b = new CloudBook();
                        b.bookId = bookId;
                        b.url = o.optString("downloadUrl", "");
                        b.size = o.optLong("fileSize", 0L);
                        b.name = o.optString("name", "电子书" + bookId);
                        b.cover = o.optString("coverUrl", "");
                        b.categoryId = 6;
                        b.count = o.optInt("count", 0);
                        list.add(b);
                    }
                }
            }
        } catch (Exception e) {
            lastError = msg(e, "获取电子书列表异常");
        }
        return list;
    }

    /** 把 JSON 对象解析成 CloudBook。字段对齐源码 getProgress / getBooks。 */
    private CloudBook parseCloudBook(JSONObject b, int defaultCid) {
        CloudBook cb = new CloudBook();
        cb.pushId = b.optInt("pushId", 0);
        cb.bookId = b.optInt("bookId", 0);
        cb.pressId = b.optInt("pressId", 0);
        cb.press = b.optString("press", "");
        cb.categoryId = b.optInt("categoryId", defaultCid);
        cb.name = b.optString("name", "");
        cb.planId = b.optInt("planId", 0);
        cb.url = b.optString("url", "");
        cb.size = b.optLong("size", 0L);
        cb.cover = b.optString("cover", "");
        cb.totalTime = b.optInt("totalTime", 0);
        cb.totalStudy = b.optInt("totalStudy", 0);
        cb.todayStudy = b.optInt("todayStudy", 0);
        cb.todayReview = b.optInt("todayReview", 0);
        cb.studyMode = b.optInt("studyMode", 0);
        cb.status = b.optInt("status", b.optInt("download", 0));
        cb.type = b.optInt("type", 0);
        cb.count = b.optInt("count", 0);
        cb.md5 = extractMd5(b);
        return cb;
    }

    /** 从 JSON 里找 32 位 md5（兼容多种字段名）。 */
    private static String extractMd5(JSONObject obj) {
        String[] keys = {"md5", "fileMd5", "md5sum", "MD5", "hash", "fileHash", "file_md5", "checksum"};
        for (String k : keys) {
            String v = obj.optString(k, "");
            if (v != null && !v.trim().isEmpty() && v.length() == 32) {
                return v;
            }
        }
        return "";
    }

    // ------------------------------------------------------------------
    // 下载
    // ------------------------------------------------------------------

    /** 下载书籍到 destPath，返回响应头信息（含官方 MD5）。 */
    public DownloadResult downloadBook(String fileUrl, String destPath, Consumer<Integer> progress) {
        HttpURLConnection conn = null;
        try {
            String url = fileUrl.startsWith("http") ? fileUrl : FILE_BASE_URL + fileUrl;
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(TIMEOUT);
            conn.setReadTimeout(120000);
            conn.setRequestMethod("GET");
            String ossMd5B64 = nvl(conn.getHeaderField("Content-MD5"));
            String etag = nvl(conn.getHeaderField("ETag"));
            long contentLength = conn.getContentLengthLong();
            String lastModified = nvl(conn.getHeaderField("Last-Modified"));
            String crc64 = nvl(conn.getHeaderField("x-oss-hash-crc64ecma"));
            String serverTime = nvl(conn.getHeaderField("x-oss-server-time"));
            String requestId = nvl(conn.getHeaderField("x-oss-request-id"));
            String objType = nvl(conn.getHeaderField("x-oss-object-type"));
            String storage = nvl(conn.getHeaderField("x-oss-storage-class"));

            long total = conn.getContentLengthLong();
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(destPath)) {
                byte[] buf = new byte[8192];
                long downloaded = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    downloaded += n;
                    if (total > 0 && progress != null) {
                        progress.accept((int) (100 * downloaded / total));
                    }
                }
            }
            conn.disconnect();
            return new DownloadResult(true, ossMd5B64, etag, contentLength, lastModified,
                    crc64, serverTime, requestId, objType, storage);
        } catch (Exception e) {
            log("[云端] 下载失败: " + msg(e, ""));
            return new DownloadResult(false, "", "", 0L, "", "", "", "", "", "");
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        }
    }

    /** HEAD 请求，拿文件头信息（用于跳过已存在文件）。 */
    public DownloadResult headBook(String fileUrl) {
        try {
            String url = fileUrl.startsWith("http") ? fileUrl : FILE_BASE_URL + fileUrl;
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(TIMEOUT);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("HEAD");
            String ossMd5B64 = nvl(conn.getHeaderField("Content-MD5"));
            String etag = nvl(conn.getHeaderField("ETag"));
            long cl = conn.getContentLengthLong();
            String lm = nvl(conn.getHeaderField("Last-Modified"));
            String crc = nvl(conn.getHeaderField("x-oss-hash-crc64ecma"));
            conn.disconnect();
            return new DownloadResult(true, ossMd5B64, etag, cl, lm, crc, "", "", "", "");
        } catch (Exception e) {
            return new DownloadResult(false, "", "", 0L, "", "", "", "", "", "");
        }
    }

    /** 下载封面。 */
    public boolean downloadCover(String coverUrl, String destPath) {
        if (coverUrl == null || coverUrl.isEmpty()) return false;
        try {
            String url = coverUrl.startsWith("http") ? coverUrl : FILE_BASE_URL + coverUrl;
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(TIMEOUT);
            conn.setReadTimeout(30000);
            conn.setRequestMethod("GET");
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(destPath)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            conn.disconnect();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** 获取字体信息（对应 /wms/firm?ver=0 的 fontlib 字段）。 */
    public FontInfo getFontInfo() {
        try {
            HttpURLConnection conn = createConnection(FIRM_URL, "GET");
            conn.setRequestProperty("User-Agent", "IOT CLINET 1.0");
            String body = readBody(conn);
            conn.disconnect();
            lastResponse = take(body, 1000);
            JSONObject json = new JSONObject(body);
            JSONObject fontlib = json.optJSONObject("fontlib");
            if (fontlib != null) {
                return new FontInfo(
                        fontlib.optString("name", ""),
                        fontlib.optString("version", ""),
                        fontlib.optLong("size", 0L),
                        fontlib.optString("url", ""),
                        body);
            }
            lastError = "OTA 返回中无 fontlib 字段";
        } catch (Exception e) {
            lastError = msg(e, "getFontInfo 异常");
        }
        return new FontInfo("", "", 0L, "", "");
    }

    /** 下载字体。 */
    public boolean downloadFont(String fontUrl, String destPath, Consumer<Integer> progress) {
        try {
            String url = fontUrl.startsWith("http") ? fontUrl : FILE_BASE_URL + fontUrl;
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(TIMEOUT);
            conn.setReadTimeout(120000);
            conn.setRequestMethod("GET");
            long total = conn.getContentLengthLong();
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(destPath)) {
                byte[] buf = new byte[8192];
                long done = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    done += n;
                    if (total > 0 && progress != null) progress.accept((int) (100 * done / total));
                }
            }
            conn.disconnect();
            return true;
        } catch (Exception e) {
            log("[云端] 字体下载失败: " + msg(e, ""));
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 底层 HTTP
    // ------------------------------------------------------------------

    private HttpURLConnection createConnection(String urlStr, String method) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(TIMEOUT);
        conn.setReadTimeout(TIMEOUT);
        conn.setRequestMethod(method);
        conn.setRequestProperty("User-Agent", "okhttp/4.9.2");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        if (token != null && !token.isEmpty()) {
            // 注意：服务端要求非常规格式 'Bearer '<token>（Bearer 带单引号），
            // 这是从真机抓包确认的（源码里 "'Bearer '" + token 并非反编译错误）。
            conn.setRequestProperty("Authorization", "'Bearer '" + token);
        }
        return conn;
    }

    private String readBody(HttpURLConnection conn) throws IOException {
        InputStream stream;
        try {
            stream = conn.getInputStream();
        } catch (Exception e) {
            stream = conn.getErrorStream();
        }
        if (stream == null) return "";
        String enc = conn.getHeaderField("Content-Encoding");
        InputStream use = stream;
        if (enc != null && enc.toLowerCase(Locale.ROOT).contains("gzip")) {
            use = new GZIPInputStream(stream);
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(use, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) sb.append(line);
        reader.close();
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static String nvl(String s) { return s == null ? "" : s; }

    private static String take(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    private static String msg(Exception e, String def) {
        String m = e.getMessage();
        return (m == null || m.isEmpty()) ? def : m;
    }

    /** token 打码，日志里只显示首尾。 */
    public static String mask(String s) {
        if (s == null || s.isEmpty()) return "";
        if (s.length() <= 8) return "****";
        return s.substring(0, 4) + "****" + s.substring(s.length() - 4);
    }

    public String getToken() { return token; }
    public void setToken(String token) { this.token = token == null ? "" : token; }
    public String getUserId() { return userId; }
    public String getPhone() { return phone; }
    public String getBindCode() { return bindCode; }
    public long getTokenExpired() { return tokenExpired; }
    public String getLastError() { return lastError; }
    public String getLastResponse() { return lastResponse; }

    // ------------------------------------------------------------------
    // 数据模型（精简自 Android 版内部类）
    // ------------------------------------------------------------------

    public static class Baby {
        public final String id, name, avatar, testingCovidUrl;
        public final int gender, year, month, grade;
        public Baby(String id, String name, String avatar, int gender, int year, int month,
                    int grade, String testingCovidUrl) {
            this.id = id; this.name = name; this.avatar = avatar;
            this.gender = gender; this.year = year; this.month = month; this.grade = grade;
            this.testingCovidUrl = testingCovidUrl;
        }
    }

    public static class Product {
        public final int productId, rid, cid;
        public final String name, sn, mac, cname;
        public final long bindTime;
        public Product(int productId, String name, String sn, String mac, int rid, int cid,
                       String cname, long bindTime) {
            this.productId = productId; this.name = name; this.sn = sn; this.mac = mac;
            this.rid = rid; this.cid = cid; this.cname = cname; this.bindTime = bindTime;
        }
    }

    public static class Category {
        public final int id;
        public final String name, cover, icon;
        public Category(int id, String name, String cover, String icon) {
            this.id = id; this.name = name; this.cover = cover; this.icon = icon;
        }
    }

    /** 云端书籍。字段对齐源码 CloudBook。 */
    public static class CloudBook {
        public int pushId, bookId, pressId, categoryId, planId;
        public int totalTime, totalStudy, todayStudy, todayReview, studyMode, status, type, count;
        public long size;
        public String name = "", press = "", url = "", cover = "", md5 = "";
        /** 层级路径，如「背单词/小学/配套教材词汇/人教版三年级起」，仅用于界面显示。 */
        public String path = "";

        /** 从 url 取文件名（原版逻辑：substringAfterLast(url, '/')）。 */
        public String fileName() {
            if (url == null) return "";
            int idx = url.lastIndexOf('/');
            String fn = idx >= 0 ? url.substring(idx + 1) : url;
            // 去掉查询串
            int q = fn.indexOf('?');
            return q >= 0 ? fn.substring(0, q) : fn;
        }
    }

    public static class CategoryWithBooks {
        public final Category category;
        public final List<CloudBook> books;
        public CategoryWithBooks(Category category, List<CloudBook> books) {
            this.category = category; this.books = books;
        }
    }

    /** 出版社组：含组直属书籍和子出版社列表。 */
    public static class PressGroup {
        public final int id;
        public final String name;
        public final List<Category> subPresses;
        public final List<CloudBook> books;
        public PressGroup(int id, String name, List<Category> subPresses, List<CloudBook> books) {
            this.id = id; this.name = name; this.subPresses = subPresses; this.books = books;
        }
    }

    public static class DownloadResult {
        public final boolean ok;
        public final String contentMd5Base64, etag, lastModified, crc64, serverTime, requestId,
                objectType, storageClass;
        public final long contentLength;
        public DownloadResult(boolean ok, String contentMd5Base64, String etag, long contentLength,
                              String lastModified, String crc64, String serverTime, String requestId,
                              String objectType, String storageClass) {
            this.ok = ok; this.contentMd5Base64 = contentMd5Base64; this.etag = etag;
            this.contentLength = contentLength; this.lastModified = lastModified; this.crc64 = crc64;
            this.serverTime = serverTime; this.requestId = requestId; this.objectType = objectType;
            this.storageClass = storageClass;
        }
    }

    public static class FontInfo {
        public final String name, version, url, rawJson;
        public final long size;
        public FontInfo(String name, String version, long size, String url, String rawJson) {
            this.name = name; this.version = version; this.size = size; this.url = url;
            this.rawJson = rawJson;
        }
    }
}
