package com.tuwa.pc.data;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * .hd 文本就地编辑器。
 *
 * <p>思路：HdFileParser 解析时记录了每条 TLV 在数据区的绝对偏移 (param2) 与
 * 声明长度 (param1，含结尾 NUL)。编辑时只替换该定长块的内容并原样回写偏移，
 * 因此不会破坏图片/音频偏移、段布局等其它结构。改完重新计算 0x08/0x0C 的 MD5
 * 与 0x24 的 CRC32，再另存为新文件。文本块超长会被截断（受原块长度限制）。
 */
public final class HdFileEditor {

    /** 一个可编辑的定长文本块。 */
    public static final class TextSlot {
        private final String label;
        private final int offset;
        private final int declaredLen;
        private String text;

        public TextSlot(String label, int offset, int declaredLen, String text) {
            this.label = label;
            this.offset = offset;
            this.declaredLen = declaredLen;
            this.text = text == null ? "" : text;
        }

        public String getLabel() { return label; }
        public int getOffset() { return offset; }
        public int getDeclaredLen() { return declaredLen; }
        public String getText() { return text; }
        public void setText(String text) { this.text = text == null ? "" : text; }
        public String getLocation() { return "0x" + Integer.toHexString(offset) + " · " + declaredLen + "B"; }
    }

    private final HdFileParser.HdFile hd;
    private final byte[] work;
    private final byte[] key;
    private final List<TextSlot> metaSlots = new ArrayList<TextSlot>();
    private final List<List<TextSlot>> poemSlots = new ArrayList<List<TextSlot>>();

    public HdFileEditor(HdFileParser.HdFile hd) {
        if (hd == null) throw new IllegalArgumentException("hd 为空");
        this.hd = hd;
        this.work = Arrays.copyOf(hd.getRawData(), hd.getRawData().length);
        this.key = hd.getCryptoKey();

        // 元数据字符串（kind & 0xFF == 2）
        for (HdFileParser.HdMetadata m : hd.getMetadata()) {
            if ((m.getType() & 0xFF) != 2) continue;
            int off = (int) m.getPtr();
            int len = (int) m.getSize();
            if (off <= 0 || len <= 0 || off + len > work.length) continue;
            metaSlots.add(new TextSlot("meta[" + m.getSeq() + "]", off, len, m.getText()));
        }

        // 每组的字符串 TLV（etype == 2）
        for (HdFileParser.HdPoem poem : hd.getPoems()) {
            List<TextSlot> slots = new ArrayList<TextSlot>();
            for (HdFileParser.HdEntry e : poem.getEntries()) {
                if (e.getType() != 2) continue;
                int off = (int) e.getParam2();
                int len = (int) e.getParam1();
                if (off <= 0 || len <= 0 || off + len > work.length) continue;
                slots.add(new TextSlot(friendlyName(e.getId()) + " (eid " + e.getId() + ")",
                        off, len, e.getText()));
            }
            poemSlots.add(slots);
        }
    }

    public List<TextSlot> getMetaSlots() { return metaSlots; }

    public List<List<TextSlot>> getPoemSlots() { return poemSlots; }

    public List<TextSlot> getPoemSlots(int index) {
        return (index >= 0 && index < poemSlots.size()) ? poemSlots.get(index) : new ArrayList<TextSlot>();
    }

    /** 把某个槽位的新文本写回工作缓冲区（按声明长度截断，尾部补 0，必要时重新加密）。 */
    public void apply(TextSlot slot) {
        if (slot == null) return;
        int maxChars = slot.getDeclaredLen() - 1; // 预留结尾 NUL
        byte[] utf8 = slot.getText().getBytes(StandardCharsets.UTF_8);
        if (utf8.length > maxChars) {
            // 按字节安全截断，避免把 UTF-8 多字节字符切断
            int cut = maxChars;
            while (cut > 0 && (utf8[cut] & 0xC0) == 0x80) cut--;
            utf8 = Arrays.copyOf(utf8, Math.max(cut, 0));
        }
        byte[] block = new byte[slot.getDeclaredLen()];
        System.arraycopy(utf8, 0, block, 0, utf8.length);
        // block[utf8.length] 已是 0 (NUL)

        if (key != null) {
            block = HdCrypto.INSTANCE.encryptTextBlock(block, key, slot.getDeclaredLen());
        }
        System.arraycopy(block, 0, work, slot.getOffset(), block.length);
    }

    /** 应用全部槽位。 */
    public void applyAll() {
        for (TextSlot s : metaSlots) apply(s);
        for (List<TextSlot> slots : poemSlots) {
            for (TextSlot s : slots) apply(s);
        }
    }

    /** 重新计算头部 MD5 与 CRC32，并另存为新文件。返回 true=成功。 */
    public boolean saveAs(File out) {
        try {
            long[] hashes = HdCrypto.INSTANCE.computeHeaderHashes(work);
            putU32(work, 0x08, hashes[0]);
            putU32(work, 0x0C, hashes[1]);
            long crc = HdCrypto.INSTANCE.headerCrc32(Arrays.copyOfRange(work, 0, 0x24));
            putU32(work, 0x24, crc);

            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(work, 0, work.length);
            fos.close();
            return true;
        } catch (Exception e) {
            System.err.println("保存 HD 失败: " + e.getMessage());
            return false;
        }
    }

    public HdFileParser.HdFile getSource() { return hd; }
    public byte[] getWorkingBytes() { return work; }

    private static void putU32(byte[] b, int off, long v) {
        if (off + 4 > b.length) return;
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    /** 便于 UI 展示的字段中文名。 */
    public static String friendlyName(int eid) {
        switch (eid) {
            case 400: return "标题";
            case 401: return "作者";
            case 402: return "段数";
            case 403: return "朝代";
            case 404: return "句型ID";
            case 406:
            case 407: return "赏析/描述";
            case 0: return "单词";
            case 1: return "音标";
            case 2: return "释义";
            case 4: return "例句(英)";
            case 5: return "例句(中)";
            case 2000: return "正文/句1";
            case 2001: return "译文/句2";
            case 2002: return "注释/句3";
            default:
                if (eid >= 2000 && eid < 4000) return "正文行" + (eid - 2000 + 1);
                if (eid >= 4000 && eid < 5000) return "译文行" + (eid - 4000 + 1);
                if (eid >= 5000) return "注释行" + (eid - 5000 + 1);
                return "eid " + eid;
        }
    }
}
