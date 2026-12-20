package com.tuwa.pc.data;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * txt → 电子书 .hd 转换器。
 *
 * <p>抓包和官方文件实测确认：学习机“电子书”分类下的 .hd 不是
 * {@link HdFileParser} 处理的二进制 TLV 格式，而是 UTF-8 纯文本，仅扩展名为 .hd。
 * 因此这里只做编码转换（UTF-8 优先，失败回退 GBK）并原样写出文本，
 * 不再生成 TLV 头、组表或加密数据块。</p>
 */
public final class TxtToHdConverter {

    private static final Pattern DIGITS = Pattern.compile("(\\d+)");

    private TxtToHdConverter() {
    }

    /**
     * 把 txt 转成设备可识别的电子书 .hd（UTF-8 纯文本）。
     * @return 从文件名派生的 bookId，供写库使用
     */
    public static int convert(File txt, File outHd) throws IOException {
        if (txt == null || !txt.isFile()) throw new IOException("源文件不存在");
        if (outHd == null) throw new IOException("输出路径为空");

        String text = decode(Files.readAllBytes(txt.toPath()));
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace("\r", "\n");
        if (text.trim().isEmpty()) throw new IOException("txt 内容为空");

        File parent = outHd.getParentFile();
        if (parent != null) Files.createDirectories(parent.toPath());
        Files.write(outHd.toPath(), text.getBytes(StandardCharsets.UTF_8));
        return bookIdFromName(txt.getName());
    }

    /**
     * 判断 .hd 是否为官方“电子书”格式的 UTF-8/GBK 纯文本。
     * 二进制 TLV .hd（古诗文/单词容器）开头有 NUL 与大量控制字节，会被排除。
     */
    public static boolean isPlainTextHd(File file) {
        if (file == null || !file.isFile()) return false;
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file.toPath());
        } catch (Exception e) {
            return false;
        }
        if (bytes.length == 0) return false;
        int head = Math.min(40, bytes.length);
        for (int i = 0; i < head; i++) {
            if (bytes[i] == 0) return false;
        }
        String text;
        try {
            text = decode(bytes);
        } catch (Exception e) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 0 || (c < 0x20 && c != '\n' && c != '\r' && c != '\t')) return false;
        }
        return !text.trim().isEmpty();
    }

    /** 读取电子书 .hd 的纯文本（UTF-8 优先，GBK 回退，统一换行）。 */
    public static String readPlainText(File file) throws IOException {
        if (file == null || !file.isFile()) throw new IOException("源文件不存在");
        String text = decode(Files.readAllBytes(file.toPath()));
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        return text.replace("\r\n", "\n").replace("\r", "\n");
    }

    /** 把编辑后的纯文本写回电子书 .hd（UTF-8，无 BOM）。 */
    public static void writePlainText(File out, String text) throws IOException {
        if (out == null) throw new IOException("输出路径为空");
        if (text == null) text = "";
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        text = text.replace("\r\n", "\n").replace("\r", "\n");
        File parent = out.getParentFile();
        if (parent != null) Files.createDirectories(parent.toPath());
        Files.write(out.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    /** UTF-8 严格解码，失败回退 GBK。 */
    private static String decode(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("GBK"));
        }
    }

    /** 从文件名中的数字派生 bookId；与官方 ebook_&lt;时间戳&gt;.hd 命名习惯一致。 */
    private static int bookIdFromName(String name) {
        Matcher m = DIGITS.matcher(name == null ? "" : name);
        if (m.find()) {
            try {
                long v = Long.parseLong(m.group(1));
                if (v > 0 && v <= Integer.MAX_VALUE) return (int) v;
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.abs(name.hashCode()) % 90000 + 1000;
    }
}
