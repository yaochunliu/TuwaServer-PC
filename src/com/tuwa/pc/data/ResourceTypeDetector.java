package com.tuwa.pc.data;

import com.tuwa.pc.model.Book;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 资源类型识别：把本地 .hd/.tc/.bin 映射到学习机待下载列表的 cId 分类。
 *
 * <p>.hd 内部可能是单词、句子或诗文，不应一律写成“电子书”。这里按解析出的
 * 条目类型投票给出建议；用户仍可在界面中手动覆盖。识别失败或非 .hd 文件
 * 默认归为“电子书”。</p>
 */
public final class ResourceTypeDetector {

    /** 界面选项中的“自动识别”哨兵值。 */
    public static final String AUTO = "自动识别";

    private ResourceTypeDetector() {
    }

    /** 供下拉框使用的选项：自动识别 + 全部已知分类。 */
    public static List<String> choices() {
        List<String> list = new ArrayList<String>();
        list.add(AUTO);
        for (Book.Category c : Book.CATEGORIES) {
            list.add(c.name);
        }
        return list;
    }

    /**
     * 按用户选择返回分类 id。选择“自动识别”或空值时，尝试从文件内容判断。
     */
    public static int resolveCategoryId(String choice, File file) {
        if (choice == null || choice.trim().isEmpty() || AUTO.equals(choice.trim())) {
            return detectCategoryId(file);
        }
        int cId = Book.nameToCategoryId(choice.trim());
        // nameToCategoryId 的兜底是“听力练习”；这里对未知选项改为“电子书”，
        // 避免用户看到的类型与写库结果不一致。
        for (Book.Category c : Book.CATEGORIES) {
            if (c.name.equals(choice.trim()) || c.path.equals(choice.trim())) return c.cId;
        }
        return cId > 0 ? cId : 6;
    }

    /**
     * 从 .hd 内容推断资源类型：
     *   word   -> 背单词 (cId=1)
     *   sentence -> 知识卡片 (cId=5)
     *   poem   -> 古诗文 (cId=4)
     * 无法识别、没有条目或 .tc/.bin 一律归为电子书 (cId=6)。
     */
    public static int detectCategoryId(File file) {
        if (file == null || !file.isFile()) return 6;
        String name = file.getName().toLowerCase();
        if (!name.endsWith(".hd")) return 6;

        HdFileParser.HdFile hd = HdFileParser.parse(file);
        if (hd == null || hd.getPoems().isEmpty()) return 6;

        int words = 0, sentences = 0, poems = 0;
        for (HdFileParser.HdPoem p : hd.getPoems()) {
            String type = p.getContentType();
            if ("word".equals(type)) words++;
            else if ("sentence".equals(type)) sentences++;
            else if ("poem".equals(type)) poems++;
        }
        if (words > 0 && words >= sentences && words >= poems) return 1;
        if (sentences > 0 && sentences >= poems) return 5;
        if (poems > 0) return 4;
        return 6;
    }

    /** 分类 id 对应的界面名称。 */
    public static String categoryName(int cId) {
        return Book.categoryIdToName(cId);
    }
}
