package com.tuwa.pc.data;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * .hd 资源文件解析器（从安卓端 TuwaServer 4.9.46 移植）。
 *
 * <p>文件格式要点（全部小端直接二进制，非 ASCII-HEX）：
 * <pre>
 *   主头 40B: 0x00 book_id | 0x04 保留 | 0x08/0x0C MD5后8字节 | 0x10 meta_count
 *             0x14 flags | 0x18 保留 | 0x1C group_count | 0x20 total_size | 0x24 crc32
 *   元数据 @0x28: {u16 kind, u16 id, u32 len, u32 ptr} × meta_count
 *   组偏移数组: u32 × group_count，指向组表 {u32 count + 12B TLV×count}
 *   TLV: {u8 etype, u8 esub, u16 eid, u32 param1, u32 param2}
 * </pre>
 * 文本块为 UTF-8 + 结尾 NUL（len 含 NUL）；kind&0x0200 或长度阈值触发 DES-CBC 首部解密。
 * 本类只负责读取，不修改文件；编辑请用 {@link HdFileEditor}。
 */
public final class HdFileParser {

    private static String lastError = "";

    private byte[] data;
    private int fileSize;
    private byte[] cryptoKey;

    /** 上一次解析失败原因。 */
    public static String getLastError() { return lastError; }

    public static HdFile parse(File file) {
        try {
            return parse(Files.readAllBytes(file.toPath()));
        } catch (Exception e) {
            lastError = "读取文件失败: " + e.getMessage();
            return null;
        }
    }

    public static HdFile parse(byte[] bytes) {
        try {
            HdFileParser p = new HdFileParser();
            return p.doParse(bytes);
        } catch (Exception e) {
            lastError = "解析错误: " + e.getMessage();
            return null;
        }
    }

    private HdFile doParse(byte[] bytes) {
        this.data = bytes;
        this.fileSize = bytes.length;
        HdHeader header = parseHeader();
        // 密钥派生：seed = 0x00 处书号，必须早于 parseMetadata/parsePoems（两者都要解密）
        this.cryptoKey = HdCrypto.INSTANCE.keyDerive((int) header.getFileId());
        List<HdMetadata> metadata = parseMetadata();
        List<HdPoem> poems = parsePoems(header.getPoemCount());
        return new HdFile(fileSize, header, metadata, poems, data, cryptoKey);
    }

    private HdHeader parseHeader() {
        long fileId = getU32(0);
        long field4 = getU32(4);
        long hash1 = getU32(8);
        long hash2 = getU32(12);
        long flags = getU32(20);
        int poemCount = (int) getU32(28);
        long dataSize = getU32(32);
        long crc = getU32(36);
        return new HdHeader(fileId, field4, hash1, hash2, 1, 0, 0, 0,
                flags, poemCount, dataSize, crc, 0);
    }

    private List<HdMetadata> parseMetadata() {
        int metaCount = (int) getU32(16);
        List<HdMetadata> list = new ArrayList<HdMetadata>();
        int offset = 40;
        for (int i = 0; i < metaCount; i++) {
            if (offset + 12 > fileSize) break;
            int kind = getU16(offset);
            int id = getU16(offset + 2);
            long size = getU32(offset + 4);
            long ptr = getU32(offset + 8);
            String text = "";
            if ((kind & 0xFF) == 2 && ptr > 0 && ptr < fileSize) {
                int maxLen = size > 0 ? (int) Math.min(size, fileSize - ptr) : 0;
                text = readMaybeEncryptedString((int) ptr, maxLen, kind);
            }
            list.add(new HdMetadata(offset, ptr, kind, id, size, text));
            offset += 12;
        }
        return list;
    }

    private List<HdPoem> parsePoems(int poemCount) {
        int metaCount = (int) getU32(16);
        int arrBase = 40 + metaCount * 12;
        List<Integer> offsets = new ArrayList<Integer>();
        for (int i = 0; i < poemCount; i++) {
            int off = (int) getU32(arrBase + i * 4);
            if (off >= 1 && off < fileSize) offsets.add(off);
        }
        List<HdPoem> poems = new ArrayList<HdPoem>();
        for (int i = 0; i < offsets.size(); i++) {
            try {
                poems.add(parsePoem(i, offsets));
            } catch (Exception ignored) {
                // 单组损坏不影响其余组
            }
        }
        return poems;
    }

    private HdPoem parsePoem(int index, List<Integer> offsets) {
        int blockOff = offsets.get(index);
        int entryCount = (int) getU32(blockOff);
        if (entryCount < 0 || entryCount > 10000) entryCount = 0;
        int nextBlock = (index < offsets.size() - 1)
                ? offsets.get(index + 1) : findStringPoolStart(offsets);

        HdPoem poem = new HdPoem();
        poem.setIndex(index + 1);
        poem.setBlockOffset(blockOff);
        poem.setBlockSize(nextBlock - blockOff);
        poem.setEntryCount(entryCount);

        for (int j = 0; j < entryCount; j++) {
            int off = blockOff + 4 + j * 12;
            if (off + 12 > fileSize) break;
            int etype = data[off] & 0xFF;
            int esub = data[off + 1] & 0xFF;
            int eid = getU16(off + 2);
            long param1 = getU32(off + 4);
            long param2 = getU32(off + 8);

            HdEntry entry = new HdEntry();
            entry.setType(etype);
            entry.setSub(esub);
            entry.setId(eid);
            entry.setParam1(param1);
            entry.setParam2(param2);

            switch (etype) {
                case 1: {
                    long value = param2 >= 0 && param2 + 4 <= fileSize ? getU32((int) param2) : param1;
                    entry.setValue(value);
                    if (eid == 402) poem.setStanzas((int) value);
                    break;
                }
                case 2: {
                    // param1 是块完整长度（含 NUL），不能减 1
                    String text = readEncryptedString((int) param2, (int) param1, esub);
                    entry.setText(text);
                    if (eid == 400) poem.setTitle(text);
                    else if (eid == 401) poem.setAuthor(text);
                    else if (eid == 403) poem.setDynasty(text);
                    else if (eid == 406 || eid == 407) poem.setDesc(text);
                    else if (eid == 404) poem.setSentenceId(text);
                    else if (eid == 2000) poem.getPoemText().add(text);
                    else if (eid == 2001) poem.getTranslations().add(text);
                    else if (eid == 2002) poem.getAnnotations().add(text);
                    else if (eid == 0) poem.setWord(text);
                    else if (eid == 1) poem.setPhonetic(text);
                    else if (eid == 2) poem.setMeaning(text);
                    else if (eid == 4) poem.setExampleEn(text);
                    else if (eid == 5) poem.setExampleCn(text);
                    else if (eid >= 2000 && eid < 4000) poem.getPoemText().add(text);
                    else if (eid >= 4000 && eid < 5000) poem.getTranslations().add(text);
                    else if (eid >= 5000 && eid < 65536) poem.getAnnotations().add(text);
                    break;
                }
                case 4: {
                    if (eid == 3) {
                        // 单词发音（音频）
                        poem.setWordAudioSize(param1);
                        poem.setWordAudioOffset(param2);
                    } else if (eid == 6) {
                        // 例句发音（音频）
                        poem.setExampleAudioSize(param1);
                        poem.setExampleAudioOffset(param2);
                    } else {
                        // etype=4 的非音频槽位：可能是朗读音频，也可能是 1bpp 图片块。
                        // 先按头判定图片，避免把图片当音频解密、也避免把音频误画成图。
                        byte[] raw = readRawBlock((int) param2, (int) param1);
                        if (isBitmapBlock(raw)) {
                            poem.getImages().add(raw);
                        } else {
                            poem.setImgSize(param1);
                            poem.setImgOffset(param2);
                        }
                    }
                    break;
                }
                case 3: {
                    // etype=3：条目级整体数据块。实测官方单词书此处存的是 1bpp 插图，
                    // 先按位图头判定；不是位图时再按音频处理。
                    byte[] raw = readRawBlock((int) param2, (int) param1);
                    if (isBitmapBlock(raw)) {
                        poem.getImages().add(raw);
                    } else if (param1 > 0) {
                        poem.setImgSize(param1);
                        poem.setImgOffset(param2);
                    }
                    break;
                }
                default:
                    break;
            }
            poem.getEntries().add(entry);
        }
        return poem;
    }

    private int findStringPoolStart(List<Integer> offsets) {
        if (!offsets.isEmpty()) {
            int last = offsets.get(offsets.size() - 1);
            int count = (int) getU32(last);
            return last + 4 + count * 12;
        }
        return 19776;
    }

    private String readMaybeEncryptedString(int offset, int maxLen, int kind) {
        byte[] raw = readRawBlock(offset, maxLen);
        if (raw.length == 0) return "";
        if ((kind & 0x0200) != 0 && cryptoKey != null) {
            raw = HdCrypto.INSTANCE.decryptTextBlock(raw, cryptoKey, maxLen);
        }
        return decodeCString(raw);
    }

    private String readEncryptedString(int offset, int declaredLen, int sub) {
        int len = declaredLen > 0 ? declaredLen : 0;
        byte[] raw = readRawBlock(offset, len);
        if (raw.length == 0) return "";
        if (cryptoKey != null) {
            raw = HdCrypto.INSTANCE.decryptTextBlock(raw, cryptoKey, len);
        }
        String s = decodeCString(raw);
        if (s.isEmpty()) return "";
        if (s.indexOf('\uFFFD') >= 0) {
            return new String(readRawBlock(offset, len), StandardCharsets.UTF_8);
        }
        return s;
    }

    private byte[] readRawBlock(int offset, int maxLen) {
        if (offset < 0 || offset >= fileSize) return new byte[0];
        int actualLen;
        if (maxLen > 0) {
            actualLen = Math.min(maxLen, fileSize - offset);
        } else {
            int end = offset;
            while (end < fileSize && data[end] != 0) end++;
            actualLen = end - offset;
        }
        if (actualLen <= 0) return new byte[0];
        return Arrays.copyOfRange(data, offset, offset + actualLen);
    }

    private static String decodeCString(byte[] raw) {
        int end = 0;
        while (end < raw.length && raw[end] != 0) end++;
        if (end == 0) return "";
        return new String(raw, 0, end, StandardCharsets.UTF_8);
    }

    /**
     * 判定一个二进制块是否为墨水屏 1bpp 位图：8B 头 {u16 w, u16 h, u32 stride}
     * + 行优先像素（MSB 左，0=黑 1=白）。与 TC/BIN 的位图格式一致。
     */
    public static boolean isBitmapBlock(byte[] raw) {
        if (raw == null || raw.length < 16) return false;
        int w = (raw[0] & 0xFF) | ((raw[1] & 0xFF) << 8);
        int h = (raw[2] & 0xFF) | ((raw[3] & 0xFF) << 8);
        if (w < 8 || h < 8 || w > 2048 || h > 2048) return false;
        int stride = (w + 7) / 8;
        long need = 8L + (long) stride * h;
        return need <= raw.length && need >= 16;
    }

    private long getU32(int offset) {
        if (offset < 0 || offset + 4 > fileSize) return 0L;
        return (data[offset] & 255L)
                | ((data[offset + 1] & 255L) << 8)
                | ((data[offset + 2] & 255L) << 16)
                | ((data[offset + 3] & 255L) << 24);
    }

    private int getU16(int offset) {
        if (offset < 0 || offset + 2 > fileSize) return 0;
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    // ------------------------------------------------------------------
    // 数据模型
    // ------------------------------------------------------------------

    public static final class HdHeader {
        private final long fileId, field4, hash1, hash2;
        private final int versionMajor, versionMinor, versionBuild, versionRev;
        private final long field18;
        private final int poemCount;
        private final long dataSize, field24, field28;

        public HdHeader(long fileId, long field4, long hash1, long hash2,
                        int versionMajor, int versionMinor, int versionBuild, int versionRev,
                        long field18, int poemCount, long dataSize, long field24, long field28) {
            this.fileId = fileId; this.field4 = field4; this.hash1 = hash1; this.hash2 = hash2;
            this.versionMajor = versionMajor; this.versionMinor = versionMinor;
            this.versionBuild = versionBuild; this.versionRev = versionRev;
            this.field18 = field18; this.poemCount = poemCount;
            this.dataSize = dataSize; this.field24 = field24; this.field28 = field28;
        }

        public long getFileId() { return fileId; }
        public long getField4() { return field4; }
        public long getHash1() { return hash1; }
        public long getHash2() { return hash2; }
        public int getVersionMajor() { return versionMajor; }
        public int getVersionMinor() { return versionMinor; }
        public int getVersionBuild() { return versionBuild; }
        public int getVersionRev() { return versionRev; }
        public long getField18() { return field18; }
        public int getPoemCount() { return poemCount; }
        public long getDataSize() { return dataSize; }
        public long getField24() { return field24; }
        public long getField28() { return field28; }

        @Override public String toString() {
            return "HdHeader(fileId=" + fileId + ", poemCount=" + poemCount
                    + ", dataSize=" + dataSize + ", flags=0x" + Long.toHexString(field18) + ")";
        }
    }

    public static final class HdMetadata {
        private final int offset;
        private final long ptr;
        private final int type;
        private final int seq;
        private final long size;
        private final String text;

        public HdMetadata(int offset, long ptr, int type, int seq, long size, String text) {
            this.offset = offset; this.ptr = ptr; this.type = type;
            this.seq = seq; this.size = size; this.text = text;
        }

        public int getOffset() { return offset; }
        public long getPtr() { return ptr; }
        public int getType() { return type; }
        public int getSeq() { return seq; }
        public long getSize() { return size; }
        public String getText() { return text; }
    }

    public static final class HdEntry {
        private int type, sub, id;
        private long param1, param2;
        private String text = "";
        private Long value;

        public int getType() { return type; }
        public void setType(int type) { this.type = type; }
        public int getSub() { return sub; }
        public void setSub(int sub) { this.sub = sub; }
        public int getId() { return id; }
        public void setId(int id) { this.id = id; }
        public long getParam1() { return param1; }
        public void setParam1(long param1) { this.param1 = param1; }
        public long getParam2() { return param2; }
        public void setParam2(long param2) { this.param2 = param2; }
        public String getText() { return text; }
        public void setText(String text) { this.text = text == null ? "" : text; }
        public Long getValue() { return value; }
        public void setValue(Long value) { this.value = value; }
    }

    public static final class HdPoem {
        private int index;
        private String title = "", author = "", dynasty = "", desc = "";
        private int stanzas;
        private long imgSize, imgOffset;
        private final List<String> poemText = new ArrayList<String>();
        private final List<String> translations = new ArrayList<String>();
        private final List<String> annotations = new ArrayList<String>();
        private final List<HdEntry> entries = new ArrayList<HdEntry>();
        /** 该条目内嵌的 1bpp 位图块（etype=4，已按头判定），可能是封面/正文插图。 */
        private final List<byte[]> images = new ArrayList<byte[]>();
        private int blockOffset, blockSize, entryCount;
        private String word = "", phonetic = "", meaning = "";
        private long wordAudioSize, wordAudioOffset;
        private String exampleEn = "", exampleCn = "";
        private long exampleAudioSize, exampleAudioOffset;
        private String sentenceId = "";

        /** 一条音频资源（槽位 + 偏移 + 长度）。 */
        public static final class AudioRef {
            private final String kind;
            private final long offset;
            private final long size;

            public AudioRef(String kind, long offset, long size) {
                this.kind = kind; this.offset = offset; this.size = size;
            }
            public String getKind() { return kind; }
            public long getOffset() { return offset; }
            public long getSize() { return size; }
        }

        /**
         * 本条目可用的全部音频槽位。
         * 单词类：单词发音(eid=3) / 例句发音(eid=6)；诗文类：朗读音频（etype=4 其他 id）。
         */
        public List<AudioRef> audioRefs() {
            List<AudioRef> list = new ArrayList<AudioRef>();
            if (wordAudioSize > 0) list.add(new AudioRef("单词发音", wordAudioOffset, wordAudioSize));
            if (exampleAudioSize > 0) list.add(new AudioRef("例句发音", exampleAudioOffset, exampleAudioSize));
            if (imgSize > 0) list.add(new AudioRef("朗读音频", imgOffset, imgSize));
            return list;
        }

        public String getContentType() {
            if (!word.isEmpty()) return "word";
            return (!sentenceId.isEmpty() && !poemText.isEmpty()) ? "sentence" : "poem";
        }

        public int getIndex() { return index; }
        public void setIndex(int index) { this.index = index; }
        public String getTitle() { return title; }
        public void setTitle(String title) { this.title = title == null ? "" : title; }
        public String getAuthor() { return author; }
        public void setAuthor(String author) { this.author = author == null ? "" : author; }
        public String getDynasty() { return dynasty; }
        public void setDynasty(String dynasty) { this.dynasty = dynasty == null ? "" : dynasty; }
        public String getDesc() { return desc; }
        public void setDesc(String desc) { this.desc = desc == null ? "" : desc; }
        public int getStanzas() { return stanzas; }
        public void setStanzas(int stanzas) { this.stanzas = stanzas; }
        public long getImgSize() { return imgSize; }
        public void setImgSize(long imgSize) { this.imgSize = imgSize; }
        public long getImgOffset() { return imgOffset; }
        public void setImgOffset(long imgOffset) { this.imgOffset = imgOffset; }
        public List<String> getPoemText() { return poemText; }
        public List<String> getTranslations() { return translations; }
        public List<String> getAnnotations() { return annotations; }
        public List<HdEntry> getEntries() { return entries; }
        public List<byte[]> getImages() { return images; }
        public int getBlockOffset() { return blockOffset; }
        public void setBlockOffset(int blockOffset) { this.blockOffset = blockOffset; }
        public int getBlockSize() { return blockSize; }
        public void setBlockSize(int blockSize) { this.blockSize = blockSize; }
        public int getEntryCount() { return entryCount; }
        public void setEntryCount(int entryCount) { this.entryCount = entryCount; }
        public String getWord() { return word; }
        public void setWord(String word) { this.word = word == null ? "" : word; }
        public String getPhonetic() { return phonetic; }
        public void setPhonetic(String phonetic) { this.phonetic = phonetic == null ? "" : phonetic; }
        public String getMeaning() { return meaning; }
        public void setMeaning(String meaning) { this.meaning = meaning == null ? "" : meaning; }
        public long getWordAudioSize() { return wordAudioSize; }
        public void setWordAudioSize(long v) { this.wordAudioSize = v; }
        public long getWordAudioOffset() { return wordAudioOffset; }
        public void setWordAudioOffset(long v) { this.wordAudioOffset = v; }
        public String getExampleEn() { return exampleEn; }
        public void setExampleEn(String v) { this.exampleEn = v == null ? "" : v; }
        public String getExampleCn() { return exampleCn; }
        public void setExampleCn(String v) { this.exampleCn = v == null ? "" : v; }
        public long getExampleAudioSize() { return exampleAudioSize; }
        public void setExampleAudioSize(long v) { this.exampleAudioSize = v; }
        public long getExampleAudioOffset() { return exampleAudioOffset; }
        public void setExampleAudioOffset(long v) { this.exampleAudioOffset = v; }
        public String getSentenceId() { return sentenceId; }
        public void setSentenceId(String v) { this.sentenceId = v == null ? "" : v; }

        @Override public String toString() {
            String t = title.isEmpty() ? (word.isEmpty() ? sentenceId : word) : title;
            return "[" + index + "] " + t;
        }
    }

    public static final class HdFile {
        private final int fileSize;
        private final HdHeader header;
        private final List<HdMetadata> metadata;
        private final List<HdPoem> poems;
        private final byte[] rawData;
        private final byte[] cryptoKey;

        public HdFile(int fileSize, HdHeader header, List<HdMetadata> metadata,
                      List<HdPoem> poems, byte[] rawData, byte[] cryptoKey) {
            this.fileSize = fileSize; this.header = header; this.metadata = metadata;
            this.poems = poems; this.rawData = rawData; this.cryptoKey = cryptoKey;
        }

        public int getFileSize() { return fileSize; }
        public HdHeader getHeader() { return header; }
        public List<HdMetadata> getMetadata() { return metadata; }
        public List<HdPoem> getPoems() { return poems; }
        public byte[] getRawData() { return rawData; }
        public byte[] getCryptoKey() { return cryptoKey; }
        public int getTotalPoems() { return poems.size(); }

        /** 全书内嵌位图块（按条目顺序）。 */
        public List<byte[]> getImages() {
            List<byte[]> all = new ArrayList<byte[]>();
            for (HdPoem p : poems) all.addAll(p.getImages());
            return all;
        }

        public String getAllText() {
            StringBuilder sb = new StringBuilder();
            for (HdPoem p : poems) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(p.toString());
            }
            return sb.toString();
        }

        /**
         * 按绝对偏移/长度取原始字节并按需解密。
         * 实测官方 HD 的音频均为明文（ID3 头或 MP3 帧同步），因此先做格式识别，
         * 识别为明文就直接返回，避免把明文 MP3 当密文 DES 解密成乱码。
         */
        public byte[] audioBlock(long offset, long size) {
            if (size <= 0 || offset <= 0) return null;
            int start = (int) offset;
            int end = start + (int) size;
            if (start < 0 || end > rawData.length || end <= start) return null;
            byte[] raw = Arrays.copyOfRange(rawData, start, end);
            if (cryptoKey == null) return raw;
            if (isPlainAudio(raw)) return raw;
            return HdCrypto.INSTANCE.decryptAudioBlock(raw, cryptoKey);
        }

        /** 明文音频判定：ID3 标签头，或 MP3 帧同步字。 */
        public static boolean isPlainAudio(byte[] raw) {
            if (raw == null || raw.length < 2) return false;
            if (raw.length >= 3 && raw[0] == 'I' && raw[1] == 'D' && raw[2] == '3') return true;
            return (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xE0) == 0xE0;
        }

        /** 该条目的主朗读音频（etype=4 且 eid 非 3/6，存于 imgOffset/imgSize）。 */
        public byte[] getAudioRawData(HdPoem poem) {
            return audioBlock(poem.getImgOffset(), poem.getImgSize());
        }
    }
}
