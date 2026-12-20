package com.tuwa.pc.data;

import javafx.scene.image.Image;

/**
 * 自定义资源分层编辑的图层数据（对齐安卓端 LayerItem）。
 *
 * <p>画布逻辑尺寸固定 232×344，所有坐标/尺寸均按画布坐标；
 * 类型：0=位图 1=文字 2=Emoji/符号 3=图标。
 */
public final class LayerItem {

    public static final int TYPE_BITMAP = 0;
    public static final int TYPE_TEXT = 1;
    public static final int TYPE_EMOJI = 2;
    public static final int TYPE_ICON = 3;

    public int type = TYPE_TEXT;
    public Image bitmap;
    public String text = "";
    public double fontSize = 18;
    public int color = 0xFF000000;
    public boolean bold = false;

    public double cx = 116;
    public double cy = 172;
    public double scale = 1;
    public double rotation = 0;
    public boolean flipH = false;
    public boolean flipV = false;
    public int zIndex = 0;

    public String name = "图层";

    public LayerItem() {
    }

    public LayerItem(int type, String text) {
        this.type = type;
        this.text = text == null ? "" : text;
        this.name = type == TYPE_ICON ? "图标" : (type == TYPE_EMOJI ? "符号" : "文字");
        this.fontSize = 28;
    }

    public LayerItem(Image bitmap) {
        this.type = TYPE_BITMAP;
        this.bitmap = bitmap;
        this.name = "图片";
        if (bitmap != null) {
            this.scale = 232.0 / Math.max(1, bitmap.getWidth());
            this.cx = 116;
            this.cy = 172;
        }
    }

    /** 内容逻辑宽度（画布坐标，用于命中测试包围盒）。 */
    public double contentW() {
        if (type == TYPE_BITMAP && bitmap != null) return bitmap.getWidth();
        double w = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            w += ch > 0x2E80 ? fontSize : fontSize * 0.55;
        }
        return Math.max(w, fontSize);
    }

    public double contentH() {
        if (type == TYPE_BITMAP && bitmap != null) return bitmap.getHeight();
        return fontSize * 1.2;
    }

    public String typeName() {
        switch (type) {
            case TYPE_BITMAP: return "图片";
            case TYPE_TEXT: return "文字";
            case TYPE_EMOJI: return "符号";
            case TYPE_ICON: return "图标";
            default: return "图层";
        }
    }
}
