package com.tuwa.pc.data;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * .tc 音乐合集容器生成器（从安卓端 TuwaServer 4.9.46 移植，去掉 Android Bitmap 依赖）。
 *
 * <p>一首歌 = 封面页（1bpp 封面图 + 歌名/作者 + 播放按钮）+ N 页歌词页。
 * 段结构：datrie / key / index / piece / page / rdatrie / resource。
 * 图片为 232×344 1bpp（0=黑 1=白，MSB 左），带 8B 头 {u16 w, u16 h, u32 stride}。
 */
public final class TcFileGenerator {

    public static final TcFileGenerator INSTANCE = new TcFileGenerator();

    private static final int CAP = 65535;
    private static final int BITMAP_W = 232;
    private static final int BITMAP_H = 344;
    private static final int BITMAP_STRIDE = (BITMAP_W + 7) / 8; // 29

    public static final int DITHER_FS = 0;
    public static final int DITHER_BAYER4 = 1;
    public static final int DITHER_BAYER8 = 2;
    private static final int[] BAYER4 = {0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5};
    private static final int[] BAYER8 = {
            0, 32, 8, 40, 2, 34, 10, 42, 48, 16, 56, 24, 50, 18, 58, 26,
            12, 44, 4, 36, 14, 46, 6, 38, 60, 28, 52, 20, 62, 30, 54, 22,
            3, 35, 11, 43, 1, 33, 9, 41, 51, 19, 59, 27, 49, 17, 57, 25,
            15, 47, 7, 39, 13, 45, 5, 37, 63, 31, 55, 23, 61, 29, 53, 21};
    private static int sDitherMode = DITHER_BAYER4;

    public static void setDitherMode(int m) {
        if (m == DITHER_FS || m == DITHER_BAYER4 || m == DITHER_BAYER8) sDitherMode = m;
    }
    public static int getDitherMode() { return sDitherMode; }

    private static final byte[] TRUMPET = new byte[]{
            0x13, 0x00, 0x11, 0x00, 0x03, 0x00, 0x00, 0x00,
            (byte) 0xff, (byte) 0x9f, (byte) 0xe0, (byte) 0xfe, 0x1e, (byte) 0xe0, (byte) 0xfc, 0x1f,
            0x60, (byte) 0xc0, 0x1f, 0x60, (byte) 0x80, 0x1b, (byte) 0xa0, 0x00,
            0x1d, (byte) 0xa0, 0x00, 0x1d, (byte) 0xc0, 0x00, 0x1e, (byte) 0xc0,
            0x00, 0x1e, (byte) 0xc0, 0x00, 0x1e, (byte) 0xc0, 0x00, 0x1d,
            (byte) 0xc0, 0x00, 0x1d, (byte) 0xa0, (byte) 0x80, 0x1b, (byte) 0xa0,
            (byte) 0xc0, 0x1f, 0x60, (byte) 0xfc, 0x1f, 0x60, (byte) 0xfe, 0x1e,
            (byte) 0xe0, (byte) 0xff, (byte) 0x9f, (byte) 0xe0};

    /** 一首歌的素材与元信息。coverPixels/frontPixels 为 232×344 的 1bpp 像素（无 8B 头）。 */
    public static final class SongItem {
        public final String title;
        public final String artist;
        public final List<String> lyrics;
        public final byte[] coverPixels;
        public final byte[] frontPixels;
        public final byte[] mp3;

        public SongItem(String title, String artist, List<String> lyrics,
                        byte[] coverPixels, byte[] frontPixels, byte[] mp3) {
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.lyrics = lyrics;
            this.coverPixels = coverPixels;
            this.frontPixels = frontPixels;
            this.mp3 = mp3;
        }
    }

    private TcFileGenerator() {}

    // ---------------------------------------------------------------- 位图
    /** 全白 232×344 1bpp 像素（无头）。 */
    public static byte[] blankPixels() {
        return new byte[BITMAP_H * BITMAP_STRIDE];
    }

    /** ARGB 像素 → 1bpp（调用方保证已缩放至 w×h）。极性 0=黑 1=白，MSB 左。 */
    public static byte[] ditherAndPack(int[] pixels, int w, int h) {
        return ditherAndPack(pixels, w, h, sDitherMode);
    }

    public static byte[] ditherAndPack(int[] pixels, int w, int h, int mode) {
        if (pixels == null || w <= 0 || h <= 0) return blankPixels();
        double[] gray = new double[w * h];
        for (int i = 0; i < gray.length && i < pixels.length; i++) {
            int p = pixels[i];
            gray[i] = 0.299 * ((p >> 16) & 255) + 0.587 * ((p >> 8) & 255) + 0.114 * (p & 255);
        }
        double mean = 0;
        for (double v : gray) mean += v;
        mean /= gray.length;
        if (mean < 100.0) {
            double gam = Math.log(145.0 / 255.0) / Math.log(Math.max(mean, 1.0) / 255.0);
            if (gam < 0.35) gam = 0.35;
            if (gam > 1.0) gam = 1.0;
            for (int i = 0; i < gray.length; i++) {
                gray[i] = 255.0 * Math.pow(gray[i] / 255.0, gam);
            }
        }
        int stride = (w + 7) / 8;
        byte[] out = new byte[h * stride];
        if (mode == DITHER_FS) {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int idx = y * w + x;
                    double old = gray[idx];
                    int bit = old > 128 ? 1 : 0;
                    double err = old - (bit == 1 ? 255.0 : 0.0);
                    if (x + 1 < w) gray[idx + 1] += err * 7.0 / 16.0;
                    if (y + 1 < h) {
                        if (x - 1 >= 0) gray[idx + w - 1] += err * 3.0 / 16.0;
                        gray[idx + w] += err * 5.0 / 16.0;
                        if (x + 1 < w) gray[idx + w + 1] += err * 1.0 / 16.0;
                    }
                    if (bit == 1) out[y * stride + (x / 8)] |= (byte) (1 << (7 - (x % 8)));
                }
            }
        } else {
            int[] mat = (mode == DITHER_BAYER8) ? BAYER8 : BAYER4;
            int n = (mode == DITHER_BAYER8) ? 8 : 4;
            double[] thr = new double[n * n];
            for (int i = 0; i < thr.length; i++) thr[i] = (mat[i] + 0.5) * 255.0 / (n * n);
            for (int y = 0; y < h; y++) {
                int rowBase = (y % n) * n;
                for (int x = 0; x < w; x++) {
                    if (gray[y * w + x] >= thr[rowBase + (x % n)]) {
                        out[y * stride + (x / 8)] |= (byte) (1 << (7 - (x % 8)));
                    }
                }
            }
        }
        return out;
    }

    /** 缩放任意 ARGB 像素到 232×344 并抖动（最近邻采样）。 */
    public static byte[] scaleAndDither(int[] src, int sw, int sh) {
        if (src == null || sw <= 0 || sh <= 0) return blankPixels();
        int[] scaled = new int[BITMAP_W * BITMAP_H];
        for (int y = 0; y < BITMAP_H; y++) {
            int sy = Math.min(sh - 1, y * sh / BITMAP_H);
            for (int x = 0; x < BITMAP_W; x++) {
                int sx = Math.min(sw - 1, x * sw / BITMAP_W);
                scaled[y * BITMAP_W + x] = src[sy * sw + sx];
            }
        }
        return ditherAndPack(scaled, BITMAP_W, BITMAP_H);
    }

    /** 给 232×344 的 1bpp 像素加 8B 头，生成 TC/HD 内嵌位图块。 */
    public static byte[] packBitmap1bpp(byte[] pixels) {
        ByteBuffer h = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        h.putShort((short) BITMAP_W);
        h.putShort((short) BITMAP_H);
        h.putInt(BITMAP_STRIDE);
        int len = (pixels == null) ? BITMAP_H * BITMAP_STRIDE : pixels.length;
        byte[] out = new byte[8 + len];
        System.arraycopy(h.array(), 0, out, 0, 8);
        if (pixels != null) System.arraycopy(pixels, 0, out, 8, len);
        return out;
    }

    // ---------------------------------------------------------------- XML 页面
    private static String escapeXml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    static int textW(String s, int fs) {
        double w = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            w += (c > 0x2E80) ? fs : fs * 0.55;
        }
        return Math.max(1, (int) (w * 1.06) + 3);
    }

    static int fitFs(String s, int fs, int maxw) {
        while (fs > 10 && textW(s, fs) > maxw) fs--;
        return fs;
    }

    static int centerX(int w) { return (240 - w) / 2; }

    static String pageXml(List<String> elems) {
        StringBuilder sb = new StringBuilder();
        sb.append("<canvas orientation=\"portrait\" x=\"0\" y=\"60\" w=\"240\" h=\"344\">\n");
        for (String e : elems) sb.append("  ").append(e).append("\n");
        sb.append("</canvas>");
        return sb.toString();
    }

    static String text(int x, int y, int w, int h, int fs, String s) {
        return "<text x=\"" + x + "\" y=\"" + y + "\" w=\"" + w + "\" h=\"" + h
                + "\" fontSize=\"" + fs + "\">" + escapeXml(s) + "</text>";
    }

    static String img(int x, int y, int w, int h, String src) {
        return "<img x=\"" + x + "\" y=\"" + y + "\" w=\"" + w + "\" h=\"" + h
                + "\" src=\"entry://" + src + "\"/>";
    }

    static String script(String name) {
        return "<script>\n\nplay entry://" + name + ";\n\n</script>";
    }

    static List<String> playBtn(String name, int x, int y) {
        List<String> r = new ArrayList<String>();
        r.add("<div x=\"" + x + "\" y=\"" + y + "\" w=\"39\" h=\"39\" href=\"entry://" + name + "\"/>");
        r.add("<img x=\"" + (x + 10) + "\" y=\"" + (y + 11) + "\" w=\"19\" h=\"17\" src=\"entry://trumpet.png\"/>");
        return r;
    }

    // ---------------------------------------------------------------- 双数组 trie
    private static final class TrieResult {
        final int[] val, chk;
        TrieResult(int[] val, int[] chk) { this.val = val; this.chk = chk; }
    }

    private static int findFree(boolean[] used, List<Integer> codes) {
        int mx = 0;
        for (int c : codes) mx = Math.max(mx, c);
        for (int s = 2; s < CAP - mx - 1; s++) {
            if (used[s]) continue;
            boolean ok = true;
            for (int c : codes) if (used[s + c]) { ok = false; break; }
            if (ok) return s;
        }
        throw new RuntimeException("trie 空间不足");
    }

    @SuppressWarnings("unchecked")
    private static TrieResult buildTrie(Map<String, Integer> kv) {
        int[] val = new int[CAP];
        int[] chk = new int[CAP];
        boolean[] used = new boolean[CAP];
        used[0] = true; val[0] = 1; chk[0] = 0; used[1] = true;

        Map<String, Object> root = new HashMap<String, Object>();
        for (Map.Entry<String, Integer> e : kv.entrySet()) {
            String k = e.getKey();
            if (k.isEmpty()) continue;
            Map<String, Object> node = root;
            for (int i = 0; i < k.length(); i++) {
                String c = String.valueOf(k.charAt(i));
                Object nxt = node.get(c);
                if (nxt == null) { nxt = new HashMap<String, Object>(); node.put(c, nxt); }
                node = (Map<String, Object>) nxt;
            }
            node.put("#", e.getValue());
        }
        for (String ch : root.keySet()) {
            if ("#".equals(ch)) continue;
            int code = ch.charAt(0) + 1;
            if (used[1 + code]) continue;
            used[1 + code] = true;
        }
        ArrayDeque<Object[]> queue = new ArrayDeque<Object[]>();
        queue.add(new Object[]{1, root});
        while (!queue.isEmpty()) {
            Object[] cur = queue.poll();
            int s = (Integer) cur[0];
            @SuppressWarnings("unchecked")
            Map<String, Object> node = (Map<String, Object>) cur[1];
            List<String> ks = new ArrayList<String>(node.keySet());
            Collections.sort(ks);
            for (String ch : ks) {
                if ("#".equals(ch)) continue;
                int c = ch.charAt(0) + 1;
                @SuppressWarnings("unchecked")
                Map<String, Object> child = (Map<String, Object>) node.get(ch);
                List<Integer> codes = new ArrayList<Integer>();
                for (String k : child.keySet()) {
                    if (!"#".equals(k)) codes.add(k.charAt(0) + 1);
                }
                int sc = findFree(used, codes);
                used[sc] = true;
                for (int cc : codes) used[sc + cc] = true;
                val[s + c] = sc;
                chk[s + c] = s;
                queue.add(new Object[]{sc, child});
            }
            if (node.containsKey("#")) {
                int data = (Integer) node.get("#");
                val[s] = ~data;
                chk[s] = s;
            }
        }
        return new TrieResult(val, chk);
    }

    private static byte[] packTrie(TrieResult t) {
        ByteBuffer bb = ByteBuffer.allocate(4 + CAP * 8).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(CAP);
        for (int i = 0; i < CAP; i++) {
            bb.putInt(t.val[i]);
            bb.putInt(t.chk[i]);
        }
        return bb.array();
    }

    // ---------------------------------------------------------------- 主流程
    /** 生成 TC 音乐合集容器，返回文件总字节数；失败返回 -1。 */
    public long buildTc(List<SongItem> items, long bookId, File outPath) {
        try {
            int count = items == null ? 0 : items.size();
            if (count == 0) return -1;
            int perPage = (344 - 40 - 24) / 20; // 14

            List<byte[]> pages = new ArrayList<byte[]>();
            List<String> resNames = new ArrayList<String>();
            List<Integer> resTags = new ArrayList<Integer>();
            List<byte[]> resBlobs = new ArrayList<byte[]>();

            for (int i = 0; i < count; i++) {
                SongItem it = items.get(i);
                String songNo = String.valueOf(i + 1);
                String mp3name = songNo + ".mp3";
                resNames.add(mp3name);
                resTags.add(0x00020000);
                resBlobs.add(it.mp3 == null ? new byte[0] : it.mp3);
                resNames.add("cover" + songNo + ".png");
                resTags.add(0x00010000);
                resBlobs.add(packBitmap1bpp(it.coverPixels));
                resNames.add("front" + songNo + ".png");
                resTags.add(0x00010000);
                resBlobs.add(packBitmap1bpp(it.frontPixels));

                // 封面页
                List<String> e = new ArrayList<String>();
                e.add(script(mp3name));
                e.add(img(4, 0, BITMAP_W, BITMAP_H, "cover" + songNo + ".png"));
                int tfs = fitFs(it.title, 20, 210);
                int tw = textW(it.title, tfs);
                e.add(text(centerX(tw), 240, tw, tfs + 3, tfs, it.title));
                if (!it.artist.isEmpty()) {
                    int afs = fitFs(it.artist, 15, 210);
                    int aw = textW(it.artist, afs);
                    e.add(text(centerX(aw), 270, aw, afs + 3, afs, it.artist));
                }
                e.addAll(playBtn(mp3name, 101, 290));
                pages.add(pageXml(e).getBytes("UTF-8"));

                // 歌词页
                List<String> lyrics = it.lyrics == null ? new ArrayList<String>() : it.lyrics;
                for (int st = 0; st < lyrics.size(); st += perPage) {
                    List<String> e2 = new ArrayList<String>();
                    e2.add(img(4, 0, BITMAP_W, BITMAP_H, "front" + songNo + ".png"));
                    int end = Math.min(st + perPage, lyrics.size());
                    for (int j = st; j < end; j++) {
                        String line = lyrics.get(j);
                        int yy = 40 + (j - st) * 20;
                        int fs = fitFs(line, 15, 200);
                        e2.add(text(20, yy, textW(line, fs), fs + 3, fs, line));
                    }
                    pages.add(pageXml(e2).getBytes("UTF-8"));
                }
            }
            resNames.add("trumpet.png");
            resTags.add(0x00010000);
            resBlobs.add(TRUMPET);

            // page 段
            int m = pages.size();
            ByteArrayOutputStream pageSeg = new ByteArrayOutputStream();
            writeInt(pageSeg, m);
            int pageOff = 4 + 12 * m;
            for (byte[] b : pages) {
                writeInt(pageSeg, 0);
                writeInt(pageSeg, pageOff);
                writeInt(pageSeg, b.length);
                pageOff += b.length;
            }
            for (byte[] b : pages) pageSeg.write(b, 0, b.length);

            // key 段
            List<String> keys = new ArrayList<String>();
            for (int i = 0; i < count; i++) keys.add(String.format("%05d", i + 1));
            ByteArrayOutputStream kstr = new ByteArrayOutputStream();
            List<Integer> koffs = new ArrayList<Integer>();
            int kbase = 4 + 4 * (count + 1);
            for (String k : keys) {
                koffs.add(kbase + kstr.size());
                byte[] kb = k.getBytes("UTF-8");
                kstr.write(kb, 0, kb.length);
                kstr.write(0);
            }
            koffs.add(kbase + kstr.size());
            ByteArrayOutputStream keySeg = new ByteArrayOutputStream();
            writeInt(keySeg, count);
            for (int v : koffs) writeInt(keySeg, v);
            keySeg.write(kstr.toByteArray(), 0, kstr.size());

            // index / piece
            List<Integer> idxEntries = new ArrayList<Integer>();
            List<Integer> pieceVals = new ArrayList<Integer>();
            pieceVals.add(0);
            int cum = 0;
            for (int i = 0; i < count; i++) {
                int lineCount = items.get(i).lyrics == null ? 0 : items.get(i).lyrics.size();
                int npg = 1 + (lineCount + perPage - 1) / perPage;
                idxEntries.add(2 * i);
                idxEntries.add(npg);
                cum += npg;
                pieceVals.add(cum);
                pieceVals.add(cum);
            }
            while (pieceVals.size() > 2 * count + 1) pieceVals.remove(pieceVals.size() - 1);
            ByteArrayOutputStream indexSeg = new ByteArrayOutputStream();
            writeInt(indexSeg, count);
            for (int v : idxEntries) writeInt(indexSeg, v);
            writeInt(indexSeg, 2 * count);
            writeInt(indexSeg, 0);
            ByteArrayOutputStream pieceSeg = new ByteArrayOutputStream();
            writeInt(pieceSeg, 2 * count);
            for (int v : pieceVals) writeInt(pieceSeg, v);

            // datrie / rdatrie
            Map<String, Integer> keyMap = new HashMap<String, Integer>();
            for (int i = 0; i < keys.size(); i++) keyMap.put(keys.get(i), i);
            byte[] datrie = packTrie(buildTrie(keyMap));
            Map<String, Integer> resMap = new HashMap<String, Integer>();
            for (int i = 0; i < resNames.size(); i++) resMap.put(resNames.get(i), i);
            byte[] rdatrie = packTrie(buildTrie(resMap));

            // resource 段
            int rCount = resBlobs.size();
            ByteArrayOutputStream resourceSeg = new ByteArrayOutputStream();
            writeInt(resourceSeg, rCount);
            int rPos = 4 + 12 * rCount;
            for (int i = 0; i < rCount; i++) {
                writeInt(resourceSeg, resTags.get(i));
                writeInt(resourceSeg, rPos);
                writeInt(resourceSeg, resBlobs.get(i).length);
                rPos += resBlobs.get(i).length;
            }
            for (byte[] blob : resBlobs) resourceSeg.write(blob, 0, blob.length);

            // 段数据拼装
            byte[] segPage = pad8(pageSeg.toByteArray());
            byte[] segKey = pad8(keySeg.toByteArray());
            byte[] segIndex = pad8(indexSeg.toByteArray());
            byte[] segPiece = pad8(pieceSeg.toByteArray());
            byte[] segResource = pad8(resourceSeg.toByteArray());

            String[] names = {"datrie", "key", "index", "piece", "page", "rdatrie", "resource"};
            byte[][] blobs = {datrie, segKey, segIndex, segPiece, segPage, rdatrie, segResource};
            int cur = 0xC0;
            int[] segOffs = new int[7];
            int[] segSizes = new int[7];
            for (int i = 0; i < 7; i++) {
                segOffs[i] = cur;
                segSizes[i] = blobs[i].length;
                cur += blobs[i].length;
            }
            int total = cur;
            byte[] buf = new byte[total];

            // 自由区 40B (0x98..0xC0)
            byte[] meta = "<meta></meta>".getBytes("UTF-8");
            byte[] desc = "<desc></desc>".getBytes("UTF-8");
            System.arraycopy(meta, 0, buf, 0x98, meta.length);
            System.arraycopy(desc, 0, buf, 0x98 + 16, desc.length);
            writeInt(buf, 0x98 + 32, (int) (bookId ^ 0x9135B5D1L));

            // 主头
            writeInt(buf, 0x10, 0x01020000);
            writeInt(buf, 0x14, total);
            writeInt(buf, 0x1C, 0x00020001);
            buf[0x20] = 7;
            buf[0x21] = 0;
            buf[0x22] = 0x28;
            buf[0x23] = 0;
            writeShort(buf, 0x24, 14);
            writeShort(buf, 0x26, 14);

            // 段表 @0x28
            for (int i = 0; i < 7; i++) {
                putSeg(buf, 0x28 + i * 16, names[i], segOffs[i], segSizes[i]);
            }
            // 段数据
            for (int i = 0; i < 7; i++) {
                System.arraycopy(blobs[i], 0, buf, segOffs[i], blobs[i].length);
            }
            // MD5(file[0xC0:])[8:16]
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(Arrays.copyOfRange(buf, 0xC0, total));
            System.arraycopy(digest, 8, buf, 0x08, 8);

            FileOutputStream fos = new FileOutputStream(outPath);
            fos.write(buf, 0, buf.length);
            fos.close();
            return total;
        } catch (Exception e) {
            System.err.println("TC 生成失败: " + e.getMessage());
            e.printStackTrace();
            return -1;
        }
    }

    private static byte[] pad8(byte[] b) {
        int pad = (8 - (b.length % 8)) % 8;
        if (pad == 0) return b;
        byte[] out = new byte[b.length + pad];
        System.arraycopy(b, 0, out, 0, b.length);
        return out;
    }

    private static void writeInt(ByteArrayOutputStream o, int v) {
        byte[] b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
        o.write(b, 0, 4);
    }

    private static void writeInt(byte[] b, int off, int v) {
        byte[] x = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array();
        System.arraycopy(x, 0, b, off, 4);
    }

    private static void writeShort(byte[] b, int off, int v) {
        byte[] x = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort((short) v).array();
        System.arraycopy(x, 0, b, off, 2);
    }

    private static void putSeg(byte[] buf, int off, String name, int segOff, int size) {
        byte[] nm = name.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 8; i++) buf[off + i] = i < nm.length ? nm[i] : 0;
        writeInt(buf, off + 8, segOff);
        writeInt(buf, off + 12, size);
    }
}
