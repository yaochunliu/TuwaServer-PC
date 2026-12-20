package com.tuwa.pc.data;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 把纯文本电子书转换成学习机可识别的 .hd 资源。
 *
 * <p>支持三种文本形态：</p>
 * <ol>
 *   <li>每行 {@code 标题|作者|朝代|正文}（\n 表示换行）——直接按条目生成；</li>
 *   <li>带“第X章/第X回/Chapter N”等章节标题——按章节切分；</li>
 *   <li>普通连续文本——按空行分段，再按长度合并成若干条。</li>
 * </ol>
 * 编码优先 UTF-8，失败时回退 GBK。
 */
public final class TxtToHdConverter {

    private static final Pattern CHAPTER = Pattern.compile(
            "^(第[零〇一二三四五六七八九十百千万两\\d]+[章节回卷部篇集].*"
                    + "|Chapter\\s+\\d+.*|CHAPTER\\s+\\d+.*"
                    + "|\\d+[.、．].*)$");

    private static final int MAX_CHUNK_CHARS = 1800;

    private TxtToHdConverter() {
    }

    /** 转换 txt → hd，返回生成的 bookId；失败抛异常。 */
    public static int convert(File txt, File outHd) throws IOException {
        if (txt == null || !txt.isFile()) throw new IOException("源文件不存在");
        if (outHd == null) throw new IOException("输出路径为空");

        String text = decode(Files.readAllBytes(txt.toPath()));
        List<HdFileGenerator.PoemItem> poems = parseText(text);
        if (poems.isEmpty()) throw new IOException("txt 内容为空或无法识别章节");

        String bookName = txt.getName().replaceAll("\\.txt$", "");
        File parent = outHd.getParentFile();
        if (parent != null) Files.createDirectories(parent.toPath());
        int bookId = HdFileGenerator.INSTANCE.generate(outHd, bookName, poems);
        if (bookId < 0) throw new IOException("生成 .hd 失败");
        return bookId;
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

    /** 解析文本为条目列表。 */
    public static List<HdFileGenerator.PoemItem> parseText(String text) {
        List<HdFileGenerator.PoemItem> result = new ArrayList<HdFileGenerator.PoemItem>();
        if (text == null || text.trim().isEmpty()) return result;

        String[] lines = text.split("\\r?\\n", -1);

        // 1) 管道格式：标题|作者|朝代|正文
        int pipeLines = 0;
        for (String line : lines) {
            if (line.contains("|")) pipeLines++;
        }
        if (pipeLines >= 2) {
            result.addAll(HdFileGenerator.INSTANCE.parsePoemsFromText(text));
            if (!result.isEmpty()) return result;
        }

        // 2) 章节标题切分
        String chapterTitle = "";
        List<String> buffer = new ArrayList<String>();
        for (String line : lines) {
            String t = line.trim();
            if (CHAPTER.matcher(t).matches()) {
                flush(result, chapterTitle, buffer);
                chapterTitle = t;
            } else {
                buffer.add(line);
            }
        }
        flush(result, chapterTitle, buffer);
        if (!result.isEmpty()) return result;

        // 3) 普通文本：空行分段，按长度分组
        List<String> paragraphs = new ArrayList<String>();
        StringBuilder para = new StringBuilder();
        for (String line : lines) {
            if (line.trim().isEmpty()) {
                if (para.length() > 0) {
                    paragraphs.add(para.toString().trim());
                    para.setLength(0);
                }
            } else {
                if (para.length() > 0) para.append('\n');
                para.append(line.trim());
            }
        }
        if (para.length() > 0) paragraphs.add(para.toString().trim());
        if (paragraphs.isEmpty()) return result;

        StringBuilder chunk = new StringBuilder();
        int index = 1;
        for (String p : paragraphs) {
            if (chunk.length() > 0 && chunk.length() + p.length() + 1 > MAX_CHUNK_CHARS) {
                result.add(new HdFileGenerator.PoemItem("第" + index + "节", "", "", chunk.toString()));
                index++;
                chunk.setLength(0);
            }
            if (chunk.length() > 0) chunk.append('\n');
            chunk.append(p);
        }
        if (chunk.length() > 0) {
            result.add(new HdFileGenerator.PoemItem("第" + index + "节", "", "", chunk.toString()));
        }
        return result;
    }

    /** 把缓冲行写成一个条目；超长内容再按最大长度切分。 */
    private static void flush(List<HdFileGenerator.PoemItem> out, String title, List<String> buffer) {
        if (buffer.isEmpty()) return;
        String content = String.join("\n", buffer).trim();
        buffer.clear();
        if (content.isEmpty()) return;

        String itemTitle = title;
        if (itemTitle.isEmpty()) {
            String first = content.split("\\r?\\n", 2)[0].trim();
            itemTitle = first.isEmpty() ? "第" + (out.size() + 1) + "节"
                    : (first.length() > 30 ? first.substring(0, 30) : first);
        }

        if (content.length() <= MAX_CHUNK_CHARS) {
            out.add(new HdFileGenerator.PoemItem(itemTitle, "", "", content));
            return;
        }
        int part = 1;
        int start = 0;
        while (start < content.length()) {
            int end = Math.min(start + MAX_CHUNK_CHARS, content.length());
            if (end < content.length()) {
                int cut = content.lastIndexOf('\n', end);
                if (cut > start + MAX_CHUNK_CHARS / 2) end = cut;
            }
            String partTitle = part == 1 ? itemTitle : itemTitle + "（" + part + "）";
            out.add(new HdFileGenerator.PoemItem(partTitle, "", "", content.substring(start, end).trim()));
            start = end;
            part++;
        }
    }
}
