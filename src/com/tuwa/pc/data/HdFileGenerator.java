package com.tuwa.pc.data;

import java.io.ByteArrayOutputStream;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import javax.imageio.ImageIO;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 途蛙 .hd 生成器 —— 产出真实 TLV 格式。
 * 从 Android 版 (com.tuwa.server.data.HdFileGenerator) 移植。
 *
 * 文件结构：
 *   0x00  主头 40 B
 *   0x28  元数据 TLV 表 (meta_count × 12)
 *         组偏移数组 (group_count × 4)
 *         组表区 (每组 4 + count×12)
 *         数据区（字符串 / 音频，按块加密）
 */
public final class HdFileGenerator {

    public static final HdFileGenerator INSTANCE = new HdFileGenerator();

    /** 主头固定 40 字节。 */
    private static final int MAIN_HEADER_SIZE = 40;
    /** 单条 TLV 表项 12 字节。 */
    private static final int TLV_SIZE = 12;

    private HdFileGenerator() {
    }

    /** 一条作品。 */
    public static class PoemItem {
        /** 条目类型：诗文。 */
        public static final int KIND_POEM = 0;
        /** 条目类型：单词。 */
        public static final int KIND_WORD = 1;
        /** 条目类型：句子。 */
        public static final int KIND_SENTENCE = 2;

        private final int kind;
        private final String title;
        private final String author;
        private final String dynasty;
        private final String content;
        /** 单词类：单词本身 / 音标 / 释义 / 例句(英) / 例句(中)。 */
        private final String word, phonetic, meaning, exampleEn, exampleCn;
        /** 可选：8B 头 + 1bpp 像素的插图块。 */
        private final byte[] imageBlock;
        /** 可选：MP3 音频（明文 ID3/帧同步）。诗文类存为朗读音频，单词类存为单词发音。 */
        private final byte[] audio;
        /** 可选：单词类的例句发音。 */
        private final byte[] exampleAudio;

        public PoemItem(String title, String author, String dynasty, String content) {
            this(KIND_POEM, title, author, dynasty, content, null, null, null, null, null, null, null, null);
        }

        public PoemItem(String title, String author, String dynasty, String content,
                        byte[] imageBlock, byte[] audio) {
            this(KIND_POEM, title, author, dynasty, content, null, null, null, null, null, imageBlock, audio, null);
        }

        private PoemItem(int kind, String title, String author, String dynasty, String content,
                         String word, String phonetic, String meaning, String exampleEn, String exampleCn,
                         byte[] imageBlock, byte[] audio, byte[] exampleAudio) {
            this.kind = kind;
            this.title = title == null ? "" : title;
            this.author = author == null ? "" : author;
            this.dynasty = dynasty == null ? "" : dynasty;
            this.content = content == null ? "" : content;
            this.word = word == null ? "" : word;
            this.phonetic = phonetic == null ? "" : phonetic;
            this.meaning = meaning == null ? "" : meaning;
            this.exampleEn = exampleEn == null ? "" : exampleEn;
            this.exampleCn = exampleCn == null ? "" : exampleCn;
            this.imageBlock = imageBlock;
            this.audio = audio;
            this.exampleAudio = exampleAudio;
        }

        /** 构造单词类条目（对齐官方单词书结构：word/phonetic/meaning/例句 + 发音 + 插图）。 */
        public static PoemItem word(String word, String phonetic, String meaning,
                                    String exampleEn, String exampleCn,
                                    byte[] imageBlock, byte[] wordAudio, byte[] exampleAudio) {
            return new PoemItem(KIND_WORD, word, "", "", "",
                    word, phonetic, meaning, exampleEn, exampleCn,
                    imageBlock, wordAudio, exampleAudio);
        }

        /** 构造句子类条目。 */
        public static PoemItem sentence(String sentenceId, String content, byte[] audio) {
            return new PoemItem(KIND_SENTENCE, sentenceId, "", "", content,
                    null, null, null, null, null, null, audio, null);
        }

        public int getKind() { return kind; }
        public String getTitle() { return title; }
        public String getAuthor() { return author; }
        public String getDynasty() { return dynasty; }
        public String getContent() { return content; }
        public String getWord() { return word; }
        public String getPhonetic() { return phonetic; }
        public String getMeaning() { return meaning; }
        public String getExampleEn() { return exampleEn; }
        public String getExampleCn() { return exampleCn; }
        public byte[] getImageBlock() { return imageBlock; }
        public byte[] getAudio() { return audio; }
        public byte[] getExampleAudio() { return exampleAudio; }
    }

    /**
     * 生成 .hd 文件。
     * @return 生成的书号（fileId）；失败返回 -1
     */
    public int generate(File outputFile, String bookName, List<PoemItem> poems) {
        if (outputFile == null || bookName == null || poems == null) {
            return -1;
        }
        try {
            int fileId = ((int) (System.currentTimeMillis() % 9000L)) * 10 + ((int) (Math.random() * 1000.0d));
            if (fileId < 1) {
                fileId = 1;
            }
            byte[] data = buildHdData(bookName, fileId, poems);
            File parent = outputFile.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            Files.write(outputFile.toPath(), data);
            return fileId;
        } catch (Exception e) {
            e.printStackTrace();
            return -1;
        }
    }

    /** 构建 .hd 字节数据（不落盘，供服务器直接返回）。 */
    public byte[] buildHdData(String bookName, int bookId, List<PoemItem> poems) throws IOException {
        byte[] key = HdCrypto.INSTANCE.keyDerive(bookId);

        DataArea area = new DataArea();

        // 元数据 8 条
        List<int[]> metaTable = new ArrayList<>();
        metaTable.add(metaInt(area, 1, bookId));
        metaTable.add(metaInt(area, 0, 1));
        metaTable.add(metaInt(area, 0, 1));
        metaTable.add(metaString(area, key, 2, bookName));
        metaTable.add(metaString(area, key, 2, "自定义"));
        metaTable.add(metaString(area, key, 2, ""));
        metaTable.add(metaInt(area, 0, poems.size()));
        metaTable.add(metaString(area, key, 2, "听书"));
        int metaCount = metaTable.size();

        // 组表
        int groupCount = poems.size();
        List<int[][]> groupEntries = new ArrayList<>();

        for (PoemItem poem : poems) {
            List<int[]> entries = new ArrayList<>();
            if (poem.getKind() == PoemItem.KIND_WORD) {
                // 单词类：word/phonetic/meaning/例句 + 单词发音 + 例句发音 + 插图
                addStringEntry(entries, area, key, 0, poem.getWord());
                addStringEntry(entries, area, key, 1, poem.getPhonetic());
                addStringEntry(entries, area, key, 2, poem.getMeaning());
                addStringEntry(entries, area, key, 4, poem.getExampleEn());
                addStringEntry(entries, area, key, 5, poem.getExampleCn());
                if (poem.getAudio() != null && poem.getAudio().length > 0) {
                    entries.add(binaryEntry(area, 4, 3, poem.getAudio()));
                }
                if (poem.getExampleAudio() != null && poem.getExampleAudio().length > 0) {
                    entries.add(binaryEntry(area, 4, 6, poem.getExampleAudio()));
                }
                if (poem.getImageBlock() != null && poem.getImageBlock().length > 8) {
                    entries.add(binaryEntry(area, 3, 11, poem.getImageBlock()));
                }
            } else if (poem.getKind() == PoemItem.KIND_SENTENCE) {
                // 句子类
                addStringEntry(entries, area, key, 400, poem.getTitle());
                addStringEntry(entries, area, key, 2000, poem.getContent());
                if (poem.getAudio() != null && poem.getAudio().length > 0) {
                    entries.add(binaryEntry(area, 4, 4, poem.getAudio()));
                }
            } else {
                // 诗文类
                addStringEntry(entries, area, key, 400, poem.getTitle());
                addStringEntry(entries, area, key, 401, poem.getAuthor());
                entries.add(intEntry(area, 402, poems.size()));
                addStringEntry(entries, area, key, 403, poem.getDynasty());
                entries.add(intEntry(area, 405, 1));
                addStringEntry(entries, area, key, 406, "");
                addStringEntry(entries, area, key, 2000, poem.getContent());
                // 可选插图（etype=4, eid=4，明文 1bpp 位图块）
                if (poem.getImageBlock() != null && poem.getImageBlock().length > 8) {
                    entries.add(binaryEntry(area, 4, 4, poem.getImageBlock()));
                }
                // 可选朗读音频（etype=4, eid=4，明文 MP3；解析器按块头区分图片/音频）
                if (poem.getAudio() != null && poem.getAudio().length > 0) {
                    entries.add(binaryEntry(area, 4, 4, poem.getAudio()));
                }
            }
            groupEntries.add(entries.toArray(new int[0][]));
        }

        // 计算各组在文件中的位置
        int metaTableOff = MAIN_HEADER_SIZE;
        int groupArrOff = metaTableOff + metaCount * TLV_SIZE;
        int groupTableOff = groupArrOff + groupCount * 4;

        int[] groupOffsets = new int[groupCount];
        int cursor = groupTableOff;
        for (int g = 0; g < groupCount; g++) {
            int cnt = groupEntries.get(g).length;
            groupOffsets[g] = cursor;
            cursor += 4 + cnt * TLV_SIZE;
        }
        int dataAreaOff = cursor;

        int totalSize = dataAreaOff + area.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream(totalSize);

        // 主头 40 B
        byte[] head = new byte[MAIN_HEADER_SIZE];
        putU32(head, 0, bookId);
        putU32(head, 4, 0);
        putU32(head, 16, metaCount);
        // flags：0x01020000 = 文本加密
        putU32(head, 20, 0x01020000L);
        putU32(head, 24, 0);
        putU32(head, 28, groupCount);
        putU32(head, 32, totalSize - MAIN_HEADER_SIZE);
        putU32(head, 8, 0);
        putU32(head, 12, 0);
        putU32(head, 36, 0);
        out.write(head, 0, head.length);

        // 元数据 TLV 表
        byte[] metaBytes = new byte[metaCount * TLV_SIZE];
        for (int i = 0; i < metaCount; i++) {
            int[] e = metaTable.get(i);
            int o = i * TLV_SIZE;
            putU16(metaBytes, o, e[0]);            // kind
            putU16(metaBytes, o + 2, i);           // id = 序号
            putU32(metaBytes, o + 4, e[1]);        // len
            putU32(metaBytes, o + 8, dataAreaOff + e[2]);  // 绝对偏移
        }
        out.write(metaBytes, 0, metaBytes.length);

        // 组偏移数组
        for (int g = 0; g < groupCount; g++) {
            byte[] b = new byte[4];
            putU32(b, 0, groupOffsets[g]);
            out.write(b, 0, 4);
        }

        // 组表区
        for (int g = 0; g < groupCount; g++) {
            int[][] entries = groupEntries.get(g);
            byte[] cnt = new byte[4];
            putU32(cnt, 0, entries.length);
            out.write(cnt, 0, 4);
            for (int j = 0; j < entries.length; j++) {
                int[] e = entries[j];
                byte[] tlv = new byte[TLV_SIZE];
                putU16(tlv, 0, (e[1] << 8) | (e[0] & 0xFF));
                putU16(tlv, 2, e[2]);
                putU32(tlv, 4, e[3]);
                putU32(tlv, 8, dataAreaOff + e[4]);
                out.write(tlv, 0, TLV_SIZE);
            }
        }

        // 数据区
        out.write(area.bytes(), 0, area.size());

        byte[] result = out.toByteArray();
        // 回填 total_size
        putU32(result, 32, result.length - MAIN_HEADER_SIZE);
        // 回填 MD5 后 8 字节
        long[] hashes = HdCrypto.INSTANCE.computeHeaderHashes(result);
        putU32(result, 8, hashes[0]);
        putU32(result, 12, hashes[1]);
        // 回填 CRC32（必须最后算，36 字节范围包含 0x08/0x0C）
        putU32(result, 36, HdCrypto.INSTANCE.headerCrc32(result));
        return result;
    }

    /** 构造一个整数型 entry（etype=1）。 */
    private static int[] intEntry(DataArea area, int eid, int value) {
        int off = area.addInt(value);
        return new int[]{1, 0, eid, value, off};
    }

    /** 构造一条元数据整数表项 {kind, id, len, 相对偏移}。 */
    private static int[] metaInt(DataArea area, int kind, int value) {
        int off = area.addInt(value);
        return new int[]{kind, 4, off};
    }

    /** 构造一条元数据字符串表项，长块自动加密。 */
    private static int[] metaString(DataArea area, byte[] key, int kind, String text) {
        byte[] raw = (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
        int storedLen = raw.length + 1;
        byte[] block = new byte[storedLen];
        System.arraycopy(raw, 0, block, 0, raw.length);
        block[storedLen - 1] = 0;
        boolean enc = storedLen > 15;
        if (enc) {
            block = HdCrypto.INSTANCE.encryptTextBlock(block, key, storedLen);
        }
        int off = area.add(block);
        return new int[]{kind | (enc ? 0x0200 : 0), storedLen, off};
    }

    /** 追加一个字符串型 entry，并把载荷写入数据区。 */
    private static void addStringEntry(List<int[]> entries, DataArea area,
                                       byte[] key, int eid, String text) {
        if (text == null) {
            text = "";
        }
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int storedLen = raw.length + 1;
        boolean enc = storedLen > 15;
        byte[] block = new byte[storedLen];
        System.arraycopy(raw, 0, block, 0, raw.length);
        block[storedLen - 1] = 0;
        if (enc) {
            block = HdCrypto.INSTANCE.encryptTextBlock(block, key, storedLen);
        }
        int off = area.add(block);
        int sub = enc ? 2 : 0;
        entries.add(new int[]{2, sub, eid, storedLen, off});
    }

    /** 追加一个二进制型 entry（etype=4），载荷原样写入数据区。 */
    private static int[] binaryEntry(DataArea area, int etype, int eid, byte[] data) {
        int off = area.add(data);
        return new int[]{etype, 0, eid, data.length, off};
    }

    // 小端写入工具
    static void putU32(byte[] b, int o, long v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
        b[o + 2] = (byte) ((v >>> 16) & 0xFF);
        b[o + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    static void putU16(byte[] b, int o, int v) {
        b[o] = (byte) (v & 0xFF);
        b[o + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    /** 数据区累加器。 */
    private static final class DataArea {
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        int add(byte[] block) {
            int off = buf.size();
            buf.write(block, 0, block.length);
            return off;
        }

        int addInt(int value) {
            byte[] b = new byte[4];
            putU32(b, 0, value);
            return add(b);
        }

        int size() {
            return buf.size();
        }

        byte[] bytes() {
            return buf.toByteArray();
        }
    }

    /** 读取图片并转成 232×344 1bpp 位图块（供 HD 条目插图使用）。 */
    private static byte[] readImageBlock(File f) {
        try {
            BufferedImage bi = ImageIO.read(f);
            if (bi == null || bi.getWidth() <= 0 || bi.getHeight() <= 0) return null;
            int w = bi.getWidth(), h = bi.getHeight();
            int[] argb = new int[w * h];
            bi.getRGB(0, 0, w, h, argb, 0, w);
            byte[] packed = TcFileGenerator.INSTANCE.scaleAndDither(argb, w, h);
            return TcFileGenerator.packBitmap1bpp(packed);
        } catch (Exception e) {
            return null;
        }
    }

    /** 对外提供图片转 1bpp 位图块的能力（供 UI 层选择插图时调用）。 */
    public byte[] readImageBlockPublic(File f) {
        return readImageBlock(f);
    }

    private static byte[] readFileQuiet(File f) {
        try {
            return f.isFile() ? Files.readAllBytes(f.toPath()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 从纯文本解析作品列表（诗文类）。
     * 格式：每行一条，标题|作者|朝代|正文[|图片路径[|音频路径]]，正文里的 \n 写成字面量 \n
     */
    public List<PoemItem> parsePoemsFromText(String text) {
        List<PoemItem> poems = new ArrayList<>();
        if (text == null) {
            return poems;
        }
        String[] lines = text.split("\r?\n");
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\|");
            String title = parts.length > 0 ? parts[0].trim() : "";
            if (title.isEmpty()) {
                continue;
            }
            String author = parts.length > 1 ? parts[1].trim() : "";
            String dynasty = parts.length > 2 ? parts[2].trim() : "";
            String content = parts.length > 3 ? parts[3].trim() : "";
            content = content.replace("\\n", "\n");
            byte[] imageBlock = null;
            byte[] audio = null;
            if (parts.length > 4 && !parts[4].trim().isEmpty()) {
                byte[] img = readImageBlock(new File(parts[4].trim()));
                if (img != null) imageBlock = img;
            }
            if (parts.length > 5 && !parts[5].trim().isEmpty()) {
                byte[] snd = readFileQuiet(new File(parts[5].trim()));
                if (snd != null && snd.length > 0) audio = snd;
            }
            poems.add(new PoemItem(title, author, dynasty, content, imageBlock, audio));
        }
        return poems;
    }

    /**
     * 从纯文本解析单词类条目。
     * 格式：每行一条，单词|音标|释义|例句英|例句中[|图片路径[|发音路径[|例句发音路径]]]
     */
    public List<PoemItem> parseWordsFromText(String text) {
        List<PoemItem> poems = new ArrayList<>();
        if (text == null) return poems;
        for (String line : text.split("\r?\n")) {
            if (line == null || line.trim().isEmpty()) continue;
            String[] parts = line.split("\\|");
            String word = parts.length > 0 ? parts[0].trim() : "";
            if (word.isEmpty()) continue;
            String phonetic = parts.length > 1 ? parts[1].trim() : "";
            String meaning = parts.length > 2 ? parts[2].trim() : "";
            String exEn = parts.length > 3 ? parts[3].trim() : "";
            String exCn = parts.length > 4 ? parts[4].trim() : "";
            byte[] imageBlock = parts.length > 5 && !parts[5].trim().isEmpty()
                    ? readImageBlock(new File(parts[5].trim())) : null;
            byte[] audio = parts.length > 6 && !parts[6].trim().isEmpty()
                    ? readFileQuiet(new File(parts[6].trim())) : null;
            byte[] exAudio = parts.length > 7 && !parts[7].trim().isEmpty()
                    ? readFileQuiet(new File(parts[7].trim())) : null;
            poems.add(PoemItem.word(word, phonetic, meaning, exEn, exCn, imageBlock, audio, exAudio));
        }
        return poems;
    }
}
