package com.tuwa.pc.data;

import com.tuwa.pc.model.Book;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 【v2.3】资源包导出/导入：把本地已下载的全部书籍（文件 + 元数据）打包成单个 zip，
 * 便于在官方资源服务器关闭后分享给其它人。
 *
 * <p>包结构：
 * <pre>
 *   manifest.json       格式标识、版本、导出时间、书籍元数据数组
 *   files/{fileName}    实际书籍文件（保持官方文件名，学习机据此请求）
 * </pre>
 * 导入时按 fileName 去重入库，filePath 重新指向本机 books 目录。</p>
 */
public final class ResourcePack {

    public static final String FORMAT = "tuwa-resource-pack";
    public static final int FORMAT_VERSION = 1;
    private static final String MANIFEST = "manifest.json";
    private static final String FILES_DIR = "files/";
    private static final int BUF = 64 * 1024;

    private ResourcePack() { }

    /** 进度回调：msg=当前项描述，pct=百分比(0-100)。 */
    public interface Progress {
        void update(String msg, int pct);
    }

    /**
     * 导出资源包。
     * @return 实际打包的书籍数
     */
    public static int export(File booksDir, File outZip, String appVersion, Progress cb) throws IOException {
        File filesRoot = new File(booksDir, "book/v1");
        List<Book> books = Database.get().getAllBooks();

        // 只导出文件真实存在的书（以 fileName 为准，兼容 filePath 指向旧机器）
        List<Book> toExport = new ArrayList<>();
        for (Book b : books) {
            if (b.fileName == null || b.fileName.isEmpty()) continue;
            File f = new File(filesRoot, b.fileName);
            if (f.exists() && f.length() > 0) toExport.add(b);
        }
        if (toExport.isEmpty()) return 0;

        File parent = outZip.getParentFile();
        if (parent != null) parent.mkdirs();

        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(outZip)))) {
            zos.setLevel(1); // 媒体文件多为已压缩二进制，低压缩级别显著加快打包

            // 1) manifest.json
            JSONArray arr = new JSONArray();
            for (Book b : toExport) arr.put(bookToJson(b));
            JSONObject manifest = new JSONObject();
            manifest.put("format", FORMAT);
            manifest.put("formatVersion", FORMAT_VERSION);
            manifest.put("appVersion", appVersion == null ? "" : appVersion);
            manifest.put("exportedAt", System.currentTimeMillis());
            manifest.put("count", toExport.size());
            manifest.put("books", arr);
            byte[] mb = manifest.toString(2).getBytes("UTF-8");
            ZipEntry me = new ZipEntry(MANIFEST);
            me.setTime(System.currentTimeMillis());
            zos.putNextEntry(me);
            zos.write(mb);
            zos.closeEntry();

            // 2) 书籍文件
            byte[] buf = new byte[BUF];
            int i = 0;
            for (Book b : toExport) {
                File f = new File(filesRoot, b.fileName);
                ZipEntry ze = new ZipEntry(FILES_DIR + b.fileName);
                ze.setTime(f.lastModified());
                zos.putNextEntry(ze);
                try (FileInputStream fis = new FileInputStream(f)) {
                    int n;
                    while ((n = fis.read(buf)) > 0) zos.write(buf, 0, n);
                }
                zos.closeEntry();
                i++;
                if (cb != null) cb.update(b.name + " (" + i + "/" + toExport.size() + ")",
                        (i * 100) / toExport.size());
            }
        }
        return toExport.size();
    }

    /**
     * 导入资源包。
     * @return int[]{新增入库数, 已存在跳过数}
     */
    public static int[] importPack(File booksDir, File inZip, Progress cb) throws IOException {
        // 1) 先读 manifest
        List<Book> manifests = new ArrayList<>();
        byte[] buf = new byte[BUF];
        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(inZip)))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                if (MANIFEST.equals(e.getName())) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    int n;
                    while ((n = zis.read(buf)) > 0) bos.write(buf, 0, n);
                    JSONObject manifest = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
                    String fmt = manifest.optString("format", "");
                    if (!FORMAT.equals(fmt)) {
                        throw new IOException("不是有效的途蛙资源包（format=" + fmt + "）");
                    }
                    JSONArray arr = manifest.optJSONArray("books");
                    if (arr == null) throw new IOException("资源包缺少 books 列表");
                    for (int i = 0; i < arr.length(); i++) {
                        manifests.add(jsonToBook(arr.getJSONObject(i)));
                    }
                    zis.closeEntry();
                    break;
                }
            }
        }
        if (manifests.isEmpty()) throw new IOException("资源包为空或缺少 manifest.json");

        // 2) 解压文件 + 入库
        File filesRoot = new File(booksDir, "book/v1");
        filesRoot.mkdirs();
        String rootCanon = filesRoot.getCanonicalPath() + File.separator;
        Database db = Database.get();
        int added = 0, skipped = 0;

        try (ZipInputStream zis = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(inZip)))) {
            ZipEntry e;
            int idx = 0;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                if (!e.isDirectory() && name.startsWith(FILES_DIR)) {
                    String fn = name.substring(FILES_DIR.length());
                    // fileName 是纯文件名，防路径穿越
                    if (fn.isEmpty() || fn.contains("/") || fn.contains("\\")) {
                        zis.closeEntry();
                        continue;
                    }
                    File dest = new File(filesRoot, fn);
                    if (!dest.getCanonicalPath().startsWith(rootCanon)) {
                        zis.closeEntry();
                        continue;
                    }
                    try (FileOutputStream fos = new FileOutputStream(dest)) {
                        int n;
                        while ((n = zis.read(buf)) > 0) fos.write(buf, 0, n);
                    }

                    Book meta = findByFileName(manifests, fn);
                    if (db.getBookByFileName(fn) == null) {
                        Book b = meta != null ? meta : new Book();
                        b.fileName = fn;
                        b.filePath = dest.getAbsolutePath();
                        b.fileSize = dest.length();
                        b.isDownloaded = true;
                        if (b.pushId <= 0) b.pushId = db.nextPushId();
                        db.insertBook(b);
                        added++;
                    } else {
                        skipped++;
                    }
                    idx++;
                    if (cb != null) cb.update(fn + " (" + idx + "/" + manifests.size() + ")",
                            (idx * 100) / manifests.size());
                }
                zis.closeEntry();
            }
        }
        return new int[]{added, skipped};
    }

    private static Book findByFileName(List<Book> books, String fn) {
        for (Book b : books) if (fn.equals(b.fileName)) return b;
        return null;
    }

    // ------------------------------------------------------------------
    // Book <-> JSON
    // ------------------------------------------------------------------

    private static String s(String v) { return v == null ? "" : v; }

    private static JSONObject bookToJson(Book b) {
        JSONObject o = new JSONObject();
        o.put("bookId", b.bookId);
        o.put("pushId", b.pushId);
        o.put("name", s(b.name));
        o.put("fileName", s(b.fileName));
        o.put("fileSize", b.fileSize);
        o.put("fileExt", s(b.fileExt));
        o.put("categoryId", b.categoryId);
        o.put("category", s(b.category));
        o.put("pressId", b.pressId);
        o.put("press", s(b.press));
        o.put("planId", b.planId);
        if (b.study != null) o.put("study", b.study);
        if (b.review != null) o.put("review", b.review);
        o.put("updateTime", b.updateTime);
        o.put("count", b.count);
        o.put("studyMode", b.studyMode);
        o.put("timestamp", b.timestamp);
        o.put("isDownloaded", b.isDownloaded);
        o.put("pushedToDevice", b.pushedToDevice);
        o.put("totalTime", b.totalTime);
        o.put("totalStudy", b.totalStudy);
        o.put("todayStudy", b.todayStudy);
        o.put("todayReview", b.todayReview);
        o.put("cover", s(b.cover));
        o.put("status", b.status);
        o.put("type", b.type);
        o.put("md5", s(b.md5));
        o.put("grade", s(b.grade));
        o.put("url", s(b.url));
        return o;
    }

    private static Book jsonToBook(JSONObject o) {
        Book b = new Book();
        b.bookId = o.optInt("bookId");
        b.pushId = o.optInt("pushId");
        b.name = o.optString("name", "");
        b.fileName = o.optString("fileName", "");
        b.fileSize = o.optLong("fileSize");
        b.fileExt = o.optString("fileExt", "hd");
        b.categoryId = o.optInt("categoryId", 1);
        b.category = o.optString("category", "");
        b.pressId = o.optInt("pressId");
        b.press = o.optString("press", "");
        b.planId = o.optInt("planId");
        if (o.has("study")) b.study = o.optInt("study");
        if (o.has("review")) b.review = o.optInt("review");
        b.updateTime = o.optLong("updateTime");
        b.count = o.optInt("count");
        b.studyMode = o.optInt("studyMode");
        b.timestamp = o.optLong("timestamp");
        b.isDownloaded = o.optBoolean("isDownloaded", true);
        b.pushedToDevice = o.optBoolean("pushedToDevice");
        b.totalTime = o.optInt("totalTime");
        b.totalStudy = o.optInt("totalStudy");
        b.todayStudy = o.optInt("todayStudy");
        b.todayReview = o.optInt("todayReview");
        b.cover = o.optString("cover", "");
        b.status = o.optInt("status");
        b.type = o.optInt("type", 2);
        b.md5 = o.optString("md5", "");
        b.grade = o.optString("grade", "");
        b.url = o.optString("url", "");
        return b;
    }
}
