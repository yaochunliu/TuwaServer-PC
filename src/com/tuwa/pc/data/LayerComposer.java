package com.tuwa.pc.data;

import javafx.geometry.VPos;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.image.Image;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 分层编辑器的合成工具：把 {@link LayerItem} 画到 232×344 画布，
 * 按安卓端同口径输出 1bpp 位图（0=黑 1=白，MSB 左，共 9976 B）。
 */
public final class LayerComposer {

    public static final int CANVAS_W = 232;
    public static final int CANVAS_H = 344;

    private LayerComposer() {
    }

    private static Color layerColor(int argb) {
        return Color.rgb((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF,
                ((argb >>> 24) & 0xFF) / 255.0);
    }

    /** 把单个图层渲染为透明背景的 ARGB 像素数组。 */
    public static int[] renderLayer(LayerItem item, int w, int h) {
        Canvas canvas = new Canvas(w, h);
        GraphicsContext g = canvas.getGraphicsContext2D();
        g.clearRect(0, 0, w, h);
        g.save();
        g.translate(item.cx, item.cy);
        g.rotate(item.rotation);
        g.scale(item.flipH ? -1 : 1, item.flipV ? -1 : 1);
        g.scale(item.scale, item.scale);
        if (item.type == LayerItem.TYPE_BITMAP && item.bitmap != null) {
            double bw = item.bitmap.getWidth();
            double bh = item.bitmap.getHeight();
            g.drawImage(item.bitmap, -bw / 2, -bh / 2, bw, bh);
        } else {
            FontWeight weight = item.bold ? FontWeight.BOLD : FontWeight.NORMAL;
            Font font = Font.font("sans-serif", weight, item.fontSize);
            g.setFont(font);
            g.setFill(layerColor(item.color));
            g.setTextBaseline(VPos.CENTER);
            Text helper = new Text(item.text);
            helper.setFont(font);
            double tw = helper.getLayoutBounds().getWidth();
            g.fillText(item.text, -tw / 2, 0);
        }
        g.restore();

        WritableImage img = new WritableImage(w, h);
        canvas.snapshot(null, img);
        PixelReader pr = img.getPixelReader();
        int[] px = new int[w * h];
        pr.getPixels(0, 0, w, h, PixelFormat.getIntArgbInstance(), px, 0, w);
        return px;
    }

    /** 按 zIndex 从低到高合成到白底画布，返回 ARGB 像素。 */
    public static int[] compose(List<LayerItem> layers, int w, int h) {
        int[] out = new int[w * h];
        java.util.Arrays.fill(out, 0xFFFFFFFF);
        if (layers == null || layers.isEmpty()) return out;
        List<LayerItem> sorted = new ArrayList<LayerItem>(layers);
        Collections.sort(sorted, new Comparator<LayerItem>() {
            @Override public int compare(LayerItem a, LayerItem b) {
                return Integer.compare(a.zIndex, b.zIndex);
            }
        });
        for (LayerItem item : sorted) {
            int[] px = renderLayer(item, w, h);
            for (int i = 0; i < out.length; i++) {
                int a = (px[i] >>> 24) & 0xFF;
                if (a == 0) continue;
                if (a == 255) {
                    out[i] = px[i];
                } else {
                    out[i] = blend(out[i], px[i], a);
                }
            }
        }
        return out;
    }

    private static int blend(int dst, int src, int alpha) {
        int da = 255 - alpha;
        int dr = (dst >> 16) & 0xFF, dg = (dst >> 8) & 0xFF, db = dst & 0xFF;
        int sr = (src >> 16) & 0xFF, sg = (src >> 8) & 0xFF, sb = src & 0xFF;
        int r = (dr * da + sr * alpha) / 255;
        int g = (dg * da + sg * alpha) / 255;
        int b = (db * da + sb * alpha) / 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    /** 合成并抖动为 1bpp 位图块（8B 头 + 像素）。 */
    public static byte[] composeToBitmapBlock(List<LayerItem> layers, int mode) {
        int[] px = compose(layers, CANVAS_W, CANVAS_H);
        byte[] packed = TcFileGenerator.INSTANCE.ditherAndPack(px, CANVAS_W, CANVAS_H, mode);
        return TcFileGenerator.packBitmap1bpp(packed);
    }

    /** 合成 232×344 预览图（未抖动）。 */
    public static WritableImage composePreview(List<LayerItem> layers) {
        return toImage(compose(layers, CANVAS_W, CANVAS_H), CANVAS_W, CANVAS_H);
    }

    /** 单个图层的预览图（用于布尔运算结果）。 */
    public static WritableImage layerPreview(LayerItem item) {
        return toImage(renderLayer(item, CANVAS_W, CANVAS_H), CANVAS_W, CANVAS_H);
    }

    /** 由 1bpp 位图块生成放大预览图。 */
    public static WritableImage bitmapPreview(byte[] block, int scale) {
        BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(block);
        if (b == null) return null;
        WritableImage img = new WritableImage(b.getWidth() * scale, b.getHeight() * scale);
        javafx.scene.image.PixelWriter pw = img.getPixelWriter();
        int[] argb = b.getArgb();
        for (int y = 0; y < b.getHeight(); y++) {
            for (int x = 0; x < b.getWidth(); x++) {
                int c = argb[y * b.getWidth() + x];
                for (int dy = 0; dy < scale; dy++) {
                    for (int dx = 0; dx < scale; dx++) {
                        pw.setArgb(x * scale + dx, y * scale + dy, c);
                    }
                }
            }
        }
        return img;
    }

    /** 由 1bpp 像素（无头，232×344）生成放大预览图。 */
    public static WritableImage packedPreview(byte[] packed, int scale) {
        return bitmapPreview(TcFileGenerator.packBitmap1bpp(packed), scale);
    }

    /** 多选布尔运算：0=交集 A∩B，1=差集 A-B，2=差集 B-A。 */
    public static LayerItem booleanOp(LayerItem a, LayerItem b, int mode) {
        if (a == null || b == null) return null;
        int[] pa = renderLayer(a, CANVAS_W, CANVAS_H);
        int[] pb = renderLayer(b, CANVAS_W, CANVAS_H);
        int[] out = new int[pa.length];
        for (int i = 0; i < pa.length; i++) {
            boolean inkA = isInk(pa[i]);
            boolean inkB = isInk(pb[i]);
            boolean ink = mode == 0 ? (inkA && inkB)
                    : (mode == 1 ? (inkA && !inkB) : (inkB && !inkA));
            out[i] = ink ? 0xFF000000 : 0xFFFFFFFF;
        }
        LayerItem res = new LayerItem(toImage(out, CANVAS_W, CANVAS_H));
        res.name = "布尔结果";
        res.scale = 1;
        return res;
    }

    private static boolean isInk(int argb) {
        int a = (argb >>> 24) & 0xFF;
        if (a == 0) return false;
        return (argb & 0xFFFFFF) != 0xFFFFFF;
    }

    /** 命中测试：把画布坐标反变换回图层局部坐标。 */
    public static boolean hitTest(LayerItem item, double x, double y) {
        double dx = x - item.cx;
        double dy = y - item.cy;
        double rad = -Math.toRadians(item.rotation);
        double rx = dx * Math.cos(rad) - dy * Math.sin(rad);
        double ry = dx * Math.sin(rad) + dy * Math.cos(rad);
        double sx = item.flipH ? -rx : rx;
        double sy = item.flipV ? -ry : ry;
        double lx = sx / Math.max(0.01, item.scale);
        double ly = sy / Math.max(0.01, item.scale);
        return Math.abs(lx) <= item.contentW() / 2 + 2 && Math.abs(ly) <= item.contentH() / 2 + 2;
    }

    public static WritableImage toImage(int[] argb, int w, int h) {
        WritableImage img = new WritableImage(w, h);
        img.getPixelWriter().setPixels(0, 0, w, h, PixelFormat.getIntArgbInstance(), argb, 0, w);
        return img;
    }
}
