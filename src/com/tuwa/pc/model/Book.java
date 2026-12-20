package com.tuwa.pc.model;

import java.util.ArrayList;
import java.util.List;

/**
 * 书籍模型 —— 从 Android 版移植（精简掉大量未使用的 OSS 字段，
 * 保留 HTTP 响应真正用到的字段 + 列表管理需要的字段）。
 */
public class Book {

    public static final List<Category> CATEGORIES = new ArrayList<>();

    static {
        CATEGORIES.add(new Category(1, "背单词", "背单词"));
        CATEGORIES.add(new Category(2, "听力练习", "听力练习"));
        CATEGORIES.add(new Category(3, "口语通关", "口语通关"));
        CATEGORIES.add(new Category(4, "古诗文", "古诗文"));
        CATEGORIES.add(new Category(5, "知识卡片", "知识卡片"));
        CATEGORIES.add(new Category(6, "电子书", "电子书"));
        CATEGORIES.add(new Category(166, "听书馆", "听书馆"));
    }

    public long id;
    public int bookId;
    public int pushId;
    public String name = "";
    public String fileName = "";
    public String filePath = "";
    public long fileSize;
    public String fileExt = "hd";
    public int categoryId = 1;
    public String category = "自习室";
    public int pressId;
    public String press = "";
    public int planId;
    public Integer study;
    public Integer review;
    public long updateTime;
    public int count;
    public int studyMode;
    public long timestamp;
    public boolean isDownloaded;
    public boolean localDownloaded;
    public boolean pushedToDevice;
    public int totalTime;
    public int totalStudy;
    public int todayStudy;
    public int todayReview;
    public String cover = "";
    public int status;
    public int type = 2;
    public String md5 = "";
    public String grade = "";
    public String url = "";
    // 【v2.8】多级文件夹层级（对齐原版 Android 四级路径）
    public int l1CategoryId;
    public String l1CategoryName = "";
    public int l2StageId;
    public String l2StageName = "";
    public int l3GroupId;
    public String l3GroupName = "";
    public int l4PressId;
    public String l4PressName = "";

    public Book() {
    }

    /** 返回用于树形显示的层级路径数组（去掉空级）。 */
    public String[] folderPath() {
        java.util.List<String> parts = new java.util.ArrayList<>();
        if (l1CategoryName != null && !l1CategoryName.isEmpty()) parts.add(l1CategoryName);
        else if (category != null && !category.isEmpty()) parts.add(category);
        if (l2StageName != null && !l2StageName.isEmpty()) parts.add(l2StageName);
        if (l3GroupName != null && !l3GroupName.isEmpty()) parts.add(l3GroupName);
        if (l4PressName != null && !l4PressName.isEmpty()) parts.add(l4PressName);
        return parts.toArray(new String[0]);
    }

    /** 下载 URL：优先自定义 url，否则走 /book/v1/{fileName}。 */
    public String getDownloadUrl() {
        if (url != null && !url.trim().isEmpty()) {
            return url;
        }
        return "/book/v1/" + fileName;
    }

    public String getCategoryName() {
        if (category != null && !category.trim().isEmpty()) {
            return category;
        }
        return categoryIdToName(categoryId);
    }

    public static String categoryIdToName(int cId) {
        for (Category c : CATEGORIES) {
            if (c.cId == cId) {
                return c.name;
            }
        }
        return "自习室";
    }

    public static int nameToCategoryId(String name) {
        if (name == null) return 2;
        for (Category c : CATEGORIES) {
            if (c.name.equals(name) || c.path.equals(name)) {
                return c.cId;
            }
        }
        return 2;
    }

    public static class Category {
        public final int cId;
        public final String name;
        public final String path;

        public Category(int cId, String name, String path) {
            this.cId = cId;
            this.name = name;
            this.path = path;
        }
    }
}
