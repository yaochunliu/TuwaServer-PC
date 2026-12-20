package com.tuwa.pc.data;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * .tc / .bin 资源文件解析器（从安卓端 TuwaServer 4.9.46 移植）。
 *
 * <p>容器为「段表 + 段数据」结构：主头 40B，段表 @0x28 每 16B 一项
 * （8B ASCII 段名 + u32 offset + u32 size）。关键段：page（XML 页）、
 * resource（图片/音频 blob）、rdatrie（资源名双数组 trie）。
 * 图片为 232×344 的 1bpp 位图：8B 头 {u16 w, u16 h, u32 stride} + 行像素（MSB 左，0=黑 1=白）。
 */
public final class BinTcFileParser {

    private static String lastError = "";
    private static final Pattern ENTRY_REF = Pattern.compile("entry://([^\"\\s;]+)");
    private static final Pattern IMG_SRC = Pattern.compile("<img[^>]*src=\"entry://([^\"]+)\"");
    private static final Pattern TEXT_NODE = Pattern.compile("<text\\s+([^>]*)>([^<]*)</text>");
    private static final Pattern PLAY_REF = Pattern.compile("play entry://([^;\\s\"]+)");

    private byte[] data;
    private int fileSize;
    private List<Segment> segments;
    private Segment pageSeg, resourceSeg, rdatrie;
    private int resBase;
    private long hash1, hash2;
    private final List<byte[]> audioList = new ArrayList<byte[]>();
    private final List<byte[]> cardBlocks = new ArrayList<byte[]>();
    /** 所有识别为 1bpp 位图的资源块（含 front/back/trumpet 与自定义图片）。 */
    private final List<byte[]> imageBlocks = new ArrayList<byte[]>();
    private byte[] frontBlock, backBlock;

    public static String getLastError() { return lastError; }

    public static BinTcFile parse(File file) {
        try {
            return parse(Files.readAllBytes(file.toPath()), file.getName());
        } catch (Exception e) {
            lastError = "读取文件失败: " + e.getMessage();
            return null;
        }
    }

    public static BinTcFile parse(byte[] bytes) { return parse(bytes, ""); }

    public static BinTcFile parse(byte[] bytes, String name) {
        try {
            return new BinTcFileParser().doParse(bytes, name == null ? "" : name);
        } catch (Exception e) {
            lastError = "解析错误: " + e.getMessage();
            return null;
        }
    }

    private BinTcFile doParse(byte[] bytes, String name) {
        this.data = bytes;
        this.fileSize = bytes.length;
        if (fileSize < 192) throw new IllegalArgumentException("文件太小");
        if (bytes[0] != 0 || bytes[7] != 0) throw new IllegalArgumentException("不是 bin/tc 格式");
        hash1 = getU32At(8);
        hash2 = getU32At(12);
        parseSegmentTable();

        if (resourceSeg != null && resourceSeg.getSize() > 12000) {
            parseResources();
        }

        // 页内 entry:// 引用 → 资源字节
        Map<String, byte[]> imageMap = new HashMap<String, byte[]>();
        if (rdatrie != null && pageSeg != null && pageSeg.getSize() > 0 && resBase > 0) {
            String xmlArea = new String(data, pageSeg.getOffset(), pageSeg.getSize(), StandardCharsets.UTF_8);
            Matcher m = ENTRY_REF.matcher(xmlArea);
            List<String> names = new ArrayList<String>();
            while (m.find()) {
                String ref = m.group(1);
                if (!names.contains(ref)) names.add(ref);
            }
            for (String ref : names) {
                int idx = lookupRdatrie(ref, rdatrie.getOffset());
                if (idx < 0) continue;
                int eb = resBase + 4 + idx * 12;
                int rOff = (int) getU32At(eb + 4);
                int rSize = (int) getU32At(eb + 8);
                int abs = resBase + rOff;
                if (rSize > 0 && abs >= 0 && (long) abs + rSize <= fileSize) {
                    imageMap.put(ref, Arrays.copyOfRange(data, abs, abs + rSize));
                }
            }
        }

        if (frontBlock == null && !cardBlocks.isEmpty()) frontBlock = cardBlocks.get(0);
        if (backBlock == null && cardBlocks.size() > 1) backBlock = cardBlocks.get(1);

        List<Page> pages = pageSeg != null ? parsePages(pageSeg, imageMap) : new ArrayList<Page>();
        for (Page page : pages) {
            page.setFrontImage(frontBlock);
            page.setBackImage(backBlock);
        }

        return new BinTcFile(name, fileSize, hash1, hash2, segments, pages,
                frontBlock != null ? 2 : 0, resourceSeg != null ? resourceSeg.getSize() : 0,
                imageMap, audioList, cardBlocks, imageBlocks);
    }

    private void parseResources() {
        resBase = resourceSeg.getOffset();
        int numRes = (int) getU32At(resBase);
        if (numRes <= 0 || numRes > 5000) {
            resBase += 48;
            numRes = (int) getU32At(resBase);
        }
        if (numRes <= 0 || numRes > 5000
                || (long) resBase + 4 + (long) numRes * 12 > (long) resourceSeg.getOffset() + resourceSeg.getSize()) {
            return;
        }

        int frontIdx = 0, backIdx = 1;
        if (rdatrie != null) {
            int f = lookupRdatrie("front.png", rdatrie.getOffset());
            int b = lookupRdatrie("back.png", rdatrie.getOffset());
            if (f >= 0) frontIdx = f;
            if (b >= 0) backIdx = b;
        }

        for (int i = 0; i < numRes; i++) {
            int eb = resBase + 4 + i * 12;
            int rOff = (int) getU32At(eb + 4);
            int rSize = (int) getU32At(eb + 8);
            int abs = resBase + rOff;
            if (rSize <= 0 || abs < 0 || (long) abs + rSize > fileSize) continue;
            if (rSize >= 3 && data[abs] == 'I' && data[abs + 1] == 'D' && data[abs + 2] == '3') {
                audioList.add(Arrays.copyOfRange(data, abs, abs + rSize));
            } else {
                byte[] imgBlock = Arrays.copyOfRange(data, abs, abs + rSize);
                if (isBitmapBlock(imgBlock)) imageBlocks.add(imgBlock);
                if (rSize == 9984) {
                    cardBlocks.add(imgBlock);
                    if (i == frontIdx) frontBlock = imgBlock;
                    else if (i == backIdx) backBlock = imgBlock;
                }
            }
        }
    }

    private void parseSegmentTable() {
        segments = new ArrayList<Segment>();
        int off = 40;
        while (off + 16 <= fileSize && off < 512) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                int c = data[off + i] & 0xFF;
                if (c == 0) break;
                sb.append((char) c);
            }
            String segName = sb.toString();
            if (segName.isEmpty()) { off += 16; continue; }
            boolean valid = true;
            for (int i = 0; i < segName.length(); i++) {
                if (!Character.isLetterOrDigit(segName.charAt(i))) { valid = false; break; }
            }
            if (valid) {
                int segOff = (int) getU32At(off + 8);
                int segSize = (int) getU32At(off + 12);
                if (segOff > 0 && (long) segOff + segSize <= fileSize) {
                    segments.add(new Segment(segName, segOff, segSize));
                }
            }
            off += 16;
        }
        pageSeg = findSeg(segments, "page");
        resourceSeg = findSeg(segments, "resource");
        rdatrie = findSeg(segments, "rdatrie");
    }

    private List<Page> parsePages(Segment seg, Map<String, byte[]> imageMap) {
        List<Page> pages = new ArrayList<Page>();
        String xmlArea = new String(data, seg.getOffset(), seg.getSize(), StandardCharsets.UTF_8);
        int idx = 0;
        while (true) {
            int start = xmlArea.indexOf("<canvas", idx);
            if (start < 0) break;
            int end = xmlArea.indexOf("</canvas>", start);
            if (end < 0) break;
            String xml = xmlArea.substring(start, end + "</canvas>".length());
            idx = end + "</canvas>".length();

            List<String> texts = new ArrayList<String>();
            List<String> images = new ArrayList<String>();
            Matcher tm = TEXT_NODE.matcher(xml);
            while (tm.find()) {
                String t = tm.group(2).trim();
                if (!t.isEmpty()) texts.add(t);
            }
            Matcher im = IMG_SRC.matcher(xml);
            while (im.find()) images.add(im.group(1));

            byte[] audio = null;
            Matcher pm = PLAY_REF.matcher(xml);
            if (pm.find()) audio = imageMap.get(pm.group(1));

            pages.add(new Page(pages.size(), xml, texts, images, null, null, audio));
        }
        return pages;
    }

    /** 双数组 trie 查询资源序号。格式: u32 CAP + CAP×{i32 val, u32 chk}。 */
    private int lookupRdatrie(String name, int trieOffset) {
        if (trieOffset < 0 || trieOffset + 4 > fileSize) return -1;
        int cap = (int) getU32At(trieOffset);
        if (cap <= 0 || cap > 200000 || (long) trieOffset + 4 + (long) cap * 8 > fileSize) return -1;
        int state = 1;
        for (int i = 0; i < name.length(); i++) {
            int c = (name.charAt(i) & 0xFFFF) + 1;
            int cand = state + c;
            if (cand < 0 || cand >= cap) return -1;
            int chk = (int) getU32At(trieOffset + 4 + cand * 8 + 4);
            if (chk != state) return -1;
            state = (int) getU32At(trieOffset + 4 + cand * 8);
        }
        if (state < 0 || state >= cap) return -1;
        int chk = (int) getU32At(trieOffset + 4 + state * 8 + 4);
        int val = (int) getU32At(trieOffset + 4 + state * 8);
        return (chk == state && val < 0) ? ~val : -1;
    }

    private static Segment findSeg(List<Segment> segs, String name) {
        for (Segment s : segs) if (name.equals(s.getName())) return s;
        return null;
    }

    private long getU32At(int off) {
        if (off < 0 || off + 4 > fileSize) return 0L;
        return (data[off] & 255L) | ((data[off + 1] & 255L) << 8)
                | ((data[off + 2] & 255L) << 16) | ((data[off + 3] & 255L) << 24);
    }

    // ------------------------------------------------------------------
    // 位图工具：1bpp → ARGB int[]（0=黑 0xFF000000，1=白 0xFFFFFFFF）
    // ------------------------------------------------------------------

    public static final class Bitmap {
        private final int width, height;
        private final int[] argb;
        public Bitmap(int width, int height, int[] argb) {
            this.width = width; this.height = height; this.argb = argb;
        }
        public int getWidth() { return width; }
        public int getHeight() { return height; }
        public int[] getArgb() { return argb; }
    }

    /** 判定 8B 头 + 1bpp 像素块是否合法（与 HD 解析器同口径）。 */
    public static boolean isBitmapBlock(byte[] blk) {
        if (blk == null || blk.length < 16) return false;
        int w = (blk[0] & 255) | ((blk[1] & 255) << 8);
        int h = (blk[2] & 255) | ((blk[3] & 255) << 8);
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return false;
        int stride = (w + 7) / 8;
        return (long) 8 + (long) stride * h <= blk.length;
    }

    /** 解析 8B 头 + 1bpp 像素块。 */
    public static Bitmap decodeBitmap(byte[] blk) {
        if (!isBitmapBlock(blk)) return null;
        int w = (blk[0] & 255) | ((blk[1] & 255) << 8);
        int h = (blk[2] & 255) | ((blk[3] & 255) << 8);
        int stride = (w + 7) / 8;
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int bi = 8 + stride * y + (x / 8);
                int bit = (blk[bi] >> (7 - (x % 8))) & 1;
                px[y * w + x] = bit == 1 ? 0xFFFFFFFF : 0xFF000000;
            }
        }
        return new Bitmap(w, h, px);
    }

    /** 从页面 XML 的 text 属性串中读取整数。 */
    public static int attrInt(String attrs, String key, int def) {
        if (attrs == null) return def;
        Matcher m = Pattern.compile(key + "=\"(-?\\d+)\"").matcher(attrs);
        return m.find() ? Integer.parseInt(m.group(1)) : def;
    }

    // ------------------------------------------------------------------
    // 数据模型
    // ------------------------------------------------------------------

    public static final class Segment {
        private final String name;
        private final int offset;
        private final int size;
        public Segment(String name, int offset, int size) {
            this.name = name; this.offset = offset; this.size = size;
        }
        public String getName() { return name; }
        public int getOffset() { return offset; }
        public int getSize() { return size; }
    }

    public static final class Page {
        private final int index;
        private final String xml;
        private final List<String> texts;
        private final List<String> images;
        private byte[] frontImage, backImage, audioData;

        public Page(int index, String xml, List<String> texts, List<String> images,
                    byte[] frontImage, byte[] backImage, byte[] audioData) {
            this.index = index; this.xml = xml; this.texts = texts; this.images = images;
            this.frontImage = frontImage; this.backImage = backImage; this.audioData = audioData;
        }
        public int getIndex() { return index; }
        public String getXml() { return xml; }
        public List<String> getTexts() { return texts; }
        public List<String> getImages() { return images; }
        public byte[] getFrontImage() { return frontImage; }
        public void setFrontImage(byte[] b) { this.frontImage = b; }
        public byte[] getBackImage() { return backImage; }
        public void setBackImage(byte[] b) { this.backImage = b; }
        public byte[] getAudioData() { return audioData; }
        public void setAudioData(byte[] b) { this.audioData = b; }
    }

    public static final class BinTcFile {
        private final String fileName;
        private final int fileSize;
        private final long hash1, hash2;
        private final List<Segment> segments;
        private final List<Page> pages;
        private final int imageCount;
        private final int resourceSize;
        private final Map<String, byte[]> imageMap;
        private final List<byte[]> audioList;
        private final List<byte[]> cardBlocks;
        private final List<byte[]> imageBlocks;

        public BinTcFile(String fileName, int fileSize, long hash1, long hash2,
                         List<Segment> segments, List<Page> pages, int imageCount, int resourceSize,
                         Map<String, byte[]> imageMap, List<byte[]> audioList, List<byte[]> cardBlocks,
                         List<byte[]> imageBlocks) {
            this.fileName = fileName; this.fileSize = fileSize; this.hash1 = hash1; this.hash2 = hash2;
            this.segments = segments; this.pages = pages; this.imageCount = imageCount;
            this.resourceSize = resourceSize; this.imageMap = imageMap;
            this.audioList = audioList; this.cardBlocks = cardBlocks;
            this.imageBlocks = imageBlocks == null ? new ArrayList<byte[]>() : imageBlocks;
        }
        public String getFileName() { return fileName; }
        public int getFileSize() { return fileSize; }
        public long getHash1() { return hash1; }
        public long getHash2() { return hash2; }
        public List<Segment> getSegments() { return segments; }
        public List<Page> getPages() { return pages; }
        public int getImageCount() { return imageCount; }
        public int getResourceSize() { return resourceSize; }
        public Map<String, byte[]> getImageMap() { return imageMap; }
        public List<byte[]> getAudioList() { return audioList; }
        public List<byte[]> getCardBlocks() { return cardBlocks; }
        public List<byte[]> getImageBlocks() { return imageBlocks; }
    }
}
