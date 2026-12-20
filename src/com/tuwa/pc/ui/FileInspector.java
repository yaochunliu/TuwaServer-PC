package com.tuwa.pc.ui;

import com.tuwa.pc.data.BinTcFileParser;
import com.tuwa.pc.data.HdCrypto;
import com.tuwa.pc.data.HdFileEditor;
import com.tuwa.pc.data.HdFileGenerator;
import com.tuwa.pc.data.HdFileParser;
import com.tuwa.pc.data.LayerComposer;
import com.tuwa.pc.data.Mp3Extractor;
import com.tuwa.pc.data.TcFileGenerator;
import com.tuwa.pc.data.TxtToHdConverter;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.TitledPane;
import javafx.scene.image.WritableImage;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelWriter;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.Text;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import javax.imageio.ImageIO;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 资源文件解析 / 墨水屏模拟预览 / 编辑 / 再生成 窗口（PC 版，对齐安卓端体验）。
 *
 * <p>从书目列表双击某本资源进入本界面：
 * <ul>
 *   <li>左侧：解析出的条目（.hd 的每首诗/单词/句子，或 .tc/.bin 的每一页）；</li>
 *   <li>中间：按设备 232×344 画布等比缩放的「墨水屏」预览（TC 含 1bpp 背景 + 文字层叠加）；</li>
 *   <li>右侧：解析详情与可编辑文本块（改完另存为新 .hd，自动重算 MD5/CRC）；</li>
 *   <li>底部：音频播放/导出、生成新文件。</li>
 * </ul>
 */
public final class FileInspector {

    private static final int CANVAS_W = 232;
    private static final int CANVAS_H = 344;
    private static final double SCALE = 2.0;
    private static final double EINK_FONT = 16 * SCALE;
    private static final int EINK_MAX_LINES = 13;
    private static final Pattern IMG_SRC = Pattern.compile("<img[^>]*src=\"entry://([^\"]+)\"");
    private static final Pattern IMG_NODE = Pattern.compile("<img\\s+([^>]*)src=\"entry://([^\"]+)\"");
    private static final Pattern TEXT_NODE = Pattern.compile("<text\\s+([^>]*)>([^<]*)</text>");

    private final Stage stage;
    private final File file;
    private final String ext;
    private final Runnable onChanged;
    private final Stage owner;
    private final File booksDir;

    private HdFileParser.HdFile hd;
    private BinTcFileParser.BinTcFile bin;
    private HdFileEditor editor;

    /** 官方电子书 .hd 是 UTF-8/GBK 纯文本，不是 TLV 容器，单独走分页预览。 */
    private String plainText = "";
    private final List<List<String>> plainPages = new ArrayList<List<String>>();
    private TextArea plainEditor;

    private final ListView<String> itemList = new ListView<String>();
    private final VBox previewBox = new VBox(8);
    private final VBox detailBox = new VBox(8);
    private final Label status = new Label();
    private final List<TextField> metaFields = new ArrayList<TextField>();
    private final List<TextField> poemFields = new ArrayList<TextField>();

    public FileInspector(Stage owner, File file, File booksDir, Runnable onChanged) {
        this.owner = owner;
        this.file = file;
        this.booksDir = booksDir;
        this.onChanged = onChanged;
        this.ext = file.getName().contains(".")
                ? file.getName().substring(file.getName().lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)
                : "hd";
        this.stage = new Stage();
        this.stage.setTitle("文件解析 · " + file.getName());
        this.stage.initOwner(owner);
    }

    public void show() {
        buildUI();
        parse();
        stage.show();
    }

    // ------------------------------------------------------------------ UI
    private void buildUI() {
        BorderPane root = new BorderPane();
        root.setPadding(new Insets(10));

        // 顶部信息 + 工具栏
        String kind = "TC 音乐/知识卡片";
        if (ext.equalsIgnoreCase("hd")) {
            kind = TxtToHdConverter.isPlainTextHd(file) ? "电子书（纯文本）" : "古诗文/单词容器";
        }
        Label title = new Label("📄 " + file.getName() + " · " + kind);
        title.setStyle("-fx-font-size: 15px; -fx-font-weight: bold; -fx-text-fill: #2C5F8A;");
        Button refreshBtn = new Button("重新解析");
        refreshBtn.setOnAction(e -> parse());
        Button genBtn = new Button("生成新文件…");
        genBtn.setOnAction(e -> CustomBookDialog.show(stage, booksDir, onChanged));
        Button closeBtn = new Button("关闭");
        closeBtn.setOnAction(e -> stage.close());
        HBox top = new HBox(10, title, refreshBtn, genBtn, closeBtn);
        top.setAlignment(Pos.CENTER_LEFT);
        root.setTop(top);

        // 左：条目列表
        VBox left = new VBox(6);
        left.setPrefWidth(230);
        left.getChildren().add(new Label("解析条目："));
        itemList.getSelectionModel().setSelectionMode(SelectionMode.SINGLE);
        VBox.setVgrow(itemList, Priority.ALWAYS);
        itemList.getSelectionModel().selectedIndexProperty().addListener((obs, o, n) -> {
            if (n != null && n.intValue() >= 0) renderItem(n.intValue());
        });
        left.getChildren().add(itemList);

        // 中：墨水屏预览
        previewBox.setAlignment(Pos.TOP_CENTER);
        previewBox.setPadding(new Insets(8));
        ScrollPane previewScroll = new ScrollPane(previewBox);
        previewScroll.setFitToWidth(true);
        previewScroll.setStyle("-fx-background: #EFEDE4;");

        // 右：详情/编辑
        detailBox.setPadding(new Insets(8));
        ScrollPane detailScroll = new ScrollPane(detailBox);
        detailScroll.setFitToWidth(true);

        SplitPane split = new SplitPane();
        split.getItems().addAll(left, previewScroll, detailScroll);
        split.setDividerPositions(0.20, 0.58);
        VBox.setVgrow(split, Priority.ALWAYS);
        root.setCenter(split);

        // 底：状态
        status.setStyle("-fx-text-fill: #666; -fx-font-size: 12px;");
        root.setBottom(status);

        javafx.scene.Scene scene = new javafx.scene.Scene(root, 1180, 760);
        if (owner.getScene() != null) {
            scene.getStylesheets().addAll(owner.getScene().getStylesheets());
        }
        stage.setScene(scene);
    }

    // ------------------------------------------------------------------ 解析
    private void parse() {
        metaFields.clear();
        poemFields.clear();
        plainText = "";
        plainPages.clear();
        hd = null;
        bin = null;
        editor = null;

        if (ext.equals("hd")) {
            if (TxtToHdConverter.isPlainTextHd(file)) {
                parsePlainEbook();
                return;
            }
            hd = HdFileParser.parse(file);
            if (hd == null) {
                alert("HD 解析失败", HdFileParser.getLastError());
                status.setText("解析失败：" + HdFileParser.getLastError());
                return;
            }
            editor = new HdFileEditor(hd);
            List<String> items = new ArrayList<String>();
            for (HdFileParser.HdPoem p : hd.getPoems()) {
                String type = p.getContentType();
                items.add("[" + type + "] " + p.toString());
            }
            itemList.getItems().setAll(items);
            int audioCount = 0;
            for (HdFileParser.HdPoem p : hd.getPoems()) {
                if (!p.audioRefs().isEmpty()) audioCount++;
            }
            status.setText(String.format(Locale.ROOT,
                    "书号=%d · 版本 %d.%d.%d.%d · 分组=%d · 元数据=%d · 图片=%d · 音频=%d · 文件=%d B · 密钥=%s",
                    hd.getHeader().getFileId(), hd.getHeader().getVersionMajor(), hd.getHeader().getVersionMinor(),
                    hd.getHeader().getVersionBuild(), hd.getHeader().getVersionRev(), hd.getTotalPoems(),
                    hd.getMetadata().size(), hd.getImages().size(), audioCount, hd.getFileSize(), keyText(hd.getCryptoKey())));
            renderMetaPanel();
            if (!items.isEmpty()) itemList.getSelectionModel().select(0);
            else renderEmpty();
        } else if (ext.equals("bin") || ext.equals("tc")) {
            bin = BinTcFileParser.parse(file);
            if (bin == null) {
                alert("TC/BIN 解析失败", BinTcFileParser.getLastError());
                status.setText("解析失败：" + BinTcFileParser.getLastError());
                return;
            }
            List<String> items = new ArrayList<String>();
            for (BinTcFileParser.Page p : bin.getPages()) {
                String preview = p.getTexts().isEmpty() ? "（无文字）" : p.getTexts().get(0);
                if (preview.length() > 18) preview = preview.substring(0, 18) + "…";
                items.add("第 " + (p.getIndex() + 1) + " 页 · " + preview);
            }
            itemList.getItems().setAll(items);
            status.setText(String.format(Locale.ROOT,
                    "文件=%d B · 段=%d · 页=%d · 图片块=%d（卡片 %d） · 音频块=%d · 资源=%d B",
                    bin.getFileSize(), bin.getSegments().size(), bin.getPages().size(),
                    bin.getImageBlocks().size(), bin.getCardBlocks().size(),
                    bin.getAudioList().size(), bin.getResourceSize()));
            detailBox.getChildren().setAll(new Label("TC/BIN 为二进制容器：预览模拟设备显示，文字不可直接回写。"));
            if (!items.isEmpty()) itemList.getSelectionModel().select(0);
            else renderEmpty();
        } else {
            itemList.getItems().clear();
            status.setText("暂不支持的格式：." + ext);
            renderEmpty();
        }
    }

    // ------------------------------------------------------------------ 纯文本电子书
    /** 官方电子书 .hd：UTF-8 纯文本，按墨水屏一屏行数分页显示。 */
    private void parsePlainEbook() {
        plainText = "";
        plainPages.clear();
        try {
            plainText = TxtToHdConverter.readPlainText(file);
        } catch (Exception e) {
            alert("读取失败", e.getMessage());
            status.setText("读取失败：" + e.getMessage());
            renderEmpty();
            return;
        }
        plainPages.addAll(paginatePlainText(plainText));
        List<String> items = new ArrayList<String>();
        for (int i = 0; i < plainPages.size(); i++) {
            List<String> lines = plainPages.get(i);
            String first = lines.isEmpty() ? "" : lines.get(0);
            items.add("第 " + (i + 1) + " 页 · " + abbreviate(first, 14));
        }
        itemList.getItems().setAll(items);
        status.setText(String.format(Locale.ROOT,
                "电子书（纯文本） · %d 字符 · %d 页 · %d 字节 · UTF-8",
                plainText.length(), plainPages.size(), file.length()));
        renderPlainDetail();
        if (!items.isEmpty()) itemList.getSelectionModel().select(0);
        else renderEmpty();
    }

    /** 按画布宽度折行，每 EINK_MAX_LINES 行一页。 */
    private List<List<String>> paginatePlainText(String text) {
        List<List<String>> pages = new ArrayList<List<String>>();
        List<String> cur = new ArrayList<String>();
        Text helper = new Text();
        helper.setFont(Font.font(EINK_FONT));
        double maxW = CANVAS_W * SCALE - 48;
        String[] logical = text.split("\\n", -1);
        for (String raw : logical) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isEmpty()) {
                cur.add("");
                if (cur.size() >= EINK_MAX_LINES) { pages.add(cur); cur = new ArrayList<String>(); }
                continue;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i);
                helper.setText(sb.toString() + ch);
                if (helper.getLayoutBounds().getWidth() > maxW && sb.length() > 0) {
                    cur.add(sb.toString());
                    if (cur.size() >= EINK_MAX_LINES) { pages.add(cur); cur = new ArrayList<String>(); }
                    sb.setLength(0);
                }
                sb.append(ch);
            }
            if (sb.length() > 0) {
                cur.add(sb.toString());
                if (cur.size() >= EINK_MAX_LINES) { pages.add(cur); cur = new ArrayList<String>(); }
            }
        }
        if (!cur.isEmpty() || pages.isEmpty()) pages.add(cur);
        return pages;
    }

    private void renderPlainPage(int index) {
        if (index < 0 || index >= plainPages.size()) return;
        Canvas canvas = deviceCanvas();
        GraphicsContext g = canvas.getGraphicsContext2D();
        drawPaper(g);
        g.setFill(Color.BLACK);
        g.setFont(Font.font(EINK_FONT));
        int y = 44;
        int step = (int) Math.round(EINK_FONT * 1.42);
        for (String line : plainPages.get(index)) {
            if (y > CANVAS_H * SCALE - 28) break;
            g.fillText(line, 24, y);
            y += step;
        }
        previewBox.getChildren().setAll(deviceFrame(canvas,
                "墨水屏模拟 · 电子书 第 " + (index + 1) + "/" + plainPages.size() + " 页"));
    }

    private void renderPlainDetail() {
        VBox box = new VBox(8);
        box.getChildren().add(sectionHeader("电子书正文（纯文本 .hd）"));
        plainEditor = new TextArea(plainText);
        plainEditor.setPrefRowCount(16);
        plainEditor.setWrapText(true);
        box.getChildren().add(plainEditor);
        Button saveBtn = new Button("应用修改并另存新 .hd");
        saveBtn.setOnAction(e -> savePlainEbook());
        box.getChildren().add(saveBtn);
        box.getChildren().add(new Label("说明：官方电子书 .hd 是 UTF-8 纯文本，不是二进制 TLV 容器。"
                + "改完另存后可直接重新传书。"));
        detailBox.getChildren().setAll(box);
    }

    private void savePlainEbook() {
        if (plainEditor == null) return;
        FileChooser fc = new FileChooser();
        fc.setTitle("另存为新的电子书 .hd 文件");
        fc.setInitialDirectory(file.getParentFile());
        fc.setInitialFileName(file.getName().replaceAll("\\.hd$", "") + "_edited.hd");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("电子书 HD（纯文本）", "*.hd"));
        File out = fc.showSaveDialog(stage);
        if (out == null) return;
        try {
            TxtToHdConverter.writePlainText(out, plainEditor.getText());
            status.setText("已另存：" + out.getAbsolutePath() + "（UTF-8 纯文本，无 BOM）");
            if (onChanged != null) onChanged.run();
            showInfo("完成", "已生成新电子书：\n" + out.getAbsolutePath());
        } catch (Exception e) {
            alert("保存失败", e.getMessage());
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private void renderEmpty() {
        previewBox.getChildren().setAll(new Label("（无内容）"));
    }

    private void renderItem(int index) {
        if (!plainPages.isEmpty()) {
            renderPlainPage(index);
        } else if (hd != null) {
            renderHdItem(index);
        } else if (bin != null) {
            renderTcItem(index);
        }
    }

    // ------------------------------------------------------------------ HD 渲染
    private void renderHdItem(int index) {
        if (index < 0 || index >= hd.getPoems().size()) return;
        HdFileParser.HdPoem poem = hd.getPoems().get(index);

        // 墨水屏预览：白底黑字，模拟设备 232×344 排版
        Canvas canvas = deviceCanvas();
        GraphicsContext g = canvas.getGraphicsContext2D();
        drawPaper(g);
        drawImages(g, poem.getImages());
        String type = poem.getContentType();
        if ("word".equals(type)) {
            // 单词插图铺底，文字叠在上方
            boolean hasImage = !poem.getImages().isEmpty();
            drawWordImages(g, poem.getImages());
            if (hasImage) {
                drawCentered(g, poem.getWord(), 44, 40 * SCALE, FontWeight.BOLD);
                if (!poem.getPhonetic().isEmpty()) {
                    drawCentered(g, "/" + poem.getPhonetic() + "/", 16 * SCALE, 96 * SCALE, FontWeight.NORMAL);
                }
                drawWrapped(g, poem.getMeaning(), 22, 130, 240, 26);
                if (!poem.getExampleEn().isEmpty()) {
                    drawWrapped(g, poem.getExampleEn(), 16, 210, 240, 24);
                    drawWrapped(g, poem.getExampleCn(), 14, 268, 240, 22);
                }
            } else {
                drawCentered(g, poem.getWord(), 44, 26 * SCALE, FontWeight.BOLD);
                if (!poem.getPhonetic().isEmpty()) {
                    drawCentered(g, "/" + poem.getPhonetic() + "/", 16 * SCALE, 78 * SCALE, FontWeight.NORMAL);
                }
                drawWrapped(g, poem.getMeaning(), 22, 110, 240, 26);
                if (!poem.getExampleEn().isEmpty()) {
                    drawWrapped(g, poem.getExampleEn(), 16, 190, 240, 24);
                    drawWrapped(g, poem.getExampleCn(), 14, 250, 240, 22);
                }
            }
        } else {
            String title = poem.getTitle().isEmpty() ? "第" + poem.getIndex() + "首" : poem.getTitle();
            drawCentered(g, title, 24 * SCALE, 46 * SCALE, FontWeight.BOLD);
            String by = poem.getDynasty() + " · " + (poem.getAuthor().isEmpty() ? "佚名" : poem.getAuthor());
            drawCentered(g, by, 13 * SCALE, 74 * SCALE, FontWeight.NORMAL);
            int y = 108;
            for (String line : poem.getPoemText()) {
                y = drawWrapped(g, line, 18, y, 216, 30);
            }
            if (!poem.getTranslations().isEmpty()) {
                y += 10;
                g.setFill(Color.GRAY);
                for (String line : poem.getTranslations()) {
                    y = drawWrapped(g, line, 13, y, 216, 22);
                }
                g.setFill(Color.BLACK);
            }
        }
        previewBox.getChildren().setAll(deviceFrame(canvas,
                "墨水屏模拟 · " + CANVAS_W + "×" + CANVAS_H + " · " + type));

        // 右侧详情 + 编辑
        VBox box = new VBox(8);
        box.getChildren().add(sectionHeader("条目 " + (index + 1) + "/" + hd.getPoems().size()
                + " · 类型 " + type + " · 块 @0x" + Integer.toHexString(poem.getBlockOffset())));

        HdFileEditor.TextSlot titleSlot = findSlot(editor.getPoemSlots(index), "标题");
        HdFileEditor.TextSlot wordSlot = findSlot(editor.getPoemSlots(index), "单词");
        String primary = titleSlot != null ? titleSlot.getText()
                : (wordSlot != null ? wordSlot.getText() : poem.toString());
        box.getChildren().add(info("主标题", primary));
        box.getChildren().add(info("作者/朝代", poem.getAuthor() + " / " + poem.getDynasty()));
        box.getChildren().add(info("段数 stanzas", String.valueOf(poem.getStanzas())));

        // 音频：单词类有「单词发音 / 例句发音」，诗文类有「朗读音频」
        List<HdFileParser.HdPoem.AudioRef> refs = poem.audioRefs();
        if (refs.isEmpty()) {
            box.getChildren().add(info("音频", "（本条目无音频）"));
        } else {
            for (HdFileParser.HdPoem.AudioRef ref : refs) {
                box.getChildren().add(info(ref.getKind() + " 偏移/长度",
                        ref.getOffset() + " / " + ref.getSize()));
                box.getChildren().add(audioButtons(
                        hd.audioBlock(ref.getOffset(), ref.getSize()),
                        "hd_" + (index + 1) + "_" + ref.getKind()));
            }
        }
        box.getChildren().add(imageSection(poem.getImages(), "hd_" + (index + 1)));

        // 全书音频批量导出
        Button exportAll = new Button("导出全书音频为 MP3…");
        exportAll.setOnAction(e -> exportHdAllAudio());
        box.getChildren().add(exportAll);

        // 可编辑文本块
        box.getChildren().add(new Label("可编辑文本块（改完点「应用并另存新 .hd」）："));
        poemFields.clear();
        for (HdFileEditor.TextSlot slot : editor.getPoemSlots(index)) {
            TextField tf = new TextField(slot.getText());
            tf.setPrefWidth(320);
            final HdFileEditor.TextSlot target = slot;
            tf.textProperty().addListener((obs, o, n) -> target.setText(n));
            poemFields.add(tf);
            HBox row = new HBox(6, new Label(slot.getLabel()), tf);
            row.setAlignment(Pos.CENTER_LEFT);
            box.getChildren().add(row);
            box.getChildren().add(new Label("    长度上限 " + (slot.getDeclaredLen() - 1)
                    + " 字节 · " + slot.getLocation()));
        }

        Button saveBtn = new Button("应用修改并另存新 .hd");
        saveBtn.setOnAction(e -> saveEditedHd());
        box.getChildren().add(saveBtn);

        detailBox.getChildren().setAll(box);
    }

    private void renderMetaPanel() {
        // 元数据编辑放在详情顶部一个可折叠区
        VBox metaBox = new VBox(6);
        metaFields.clear();
        for (HdFileEditor.TextSlot slot : editor.getMetaSlots()) {
            TextField tf = new TextField(slot.getText());
            final HdFileEditor.TextSlot target = slot;
            tf.textProperty().addListener((obs, o, n) -> target.setText(n));
            metaFields.add(tf);
            metaBox.getChildren().add(new HBox(6, new Label(slot.getLabel()), tf));
        }
        TitledPane metaPane = new TitledPane("元数据（书名/分类/系列/标签）", metaBox);
        metaPane.setExpanded(false);
        detailBox.getChildren().setAll(metaPane);
    }

    private HdFileEditor.TextSlot findSlot(List<HdFileEditor.TextSlot> slots, String prefix) {
        for (HdFileEditor.TextSlot s : slots) {
            if (s.getLabel().startsWith(prefix)) return s;
        }
        return null;
    }

    private void saveEditedHd() {
        if (editor == null) return;
        FileChooser fc = new FileChooser();
        fc.setTitle("另存为新的 .hd 文件");
        fc.setInitialDirectory(file.getParentFile());
        fc.setInitialFileName(file.getName().replaceAll("\\.hd$", "") + "_ edited.hd");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("途蛙 HD", "*.hd"));
        File out = fc.showSaveDialog(stage);
        if (out == null) return;
        editor.applyAll();
        if (editor.saveAs(out)) {
            status.setText("已另存：" + out.getAbsolutePath() + "（MD5/CRC 已重算，音频与偏移保持不变）");
            if (onChanged != null) onChanged.run();
            showInfo("完成", "已生成新文件：\n" + out.getAbsolutePath()
                    + "\n\n书号、图片与音频偏移保持不变，MD5/CRC 已按新内容重算。");
        } else {
            alert("保存失败", "无法写入文件：" + out.getAbsolutePath());
        }
    }

    // ------------------------------------------------------------------ TC 渲染
    private void renderTcItem(int index) {
        if (index < 0 || index >= bin.getPages().size()) return;
        BinTcFileParser.Page page = bin.getPages().get(index);

        Canvas canvas = deviceCanvas();
        GraphicsContext g = canvas.getGraphicsContext2D();
        drawPaper(g);

        // 图片层：按页面 XML 的 <img x/y/w/h src> 逐张叠加 1bpp 位图
        BinTcFileParser.Bitmap bitmap = drawTcImages(g, page);

        // 文字层：按 XML 的 x/y/fontSize 等比叠加（与安卓 showBinContent 一致）
        Matcher tm = TEXT_NODE.matcher(page.getXml() == null ? "" : page.getXml());
        while (tm.find()) {
            String attrs = tm.group(1);
            String content = tm.group(2).trim();
            if (content.isEmpty()) continue;
            int tx = BinTcFileParser.attrInt(attrs, "x", 0);
            int ty = BinTcFileParser.attrInt(attrs, "y", 60);
            int fs = BinTcFileParser.attrInt(attrs, "fontSize", 20);
            g.setFill(Color.BLACK);
            g.setFont(Font.font(fs * SCALE));
            g.fillText(content, tx * SCALE, ty * SCALE + fs * SCALE);
        }

        previewBox.getChildren().setAll(deviceFrame(canvas,
                "墨水屏模拟 · 第 " + (index + 1) + " 页 · "
                        + (bitmap == null ? "无背景图" : bitmap.getWidth() + "×" + bitmap.getHeight())));

        VBox box = new VBox(8);
        box.getChildren().add(sectionHeader("第 " + (index + 1) + "/" + bin.getPages().size() + " 页"));
        box.getChildren().add(info("图片引用", page.getImages().toString()));
        box.getChildren().add(info("文字行", String.valueOf(page.getTexts().size())));
        TextArea xml = new TextArea(page.getXml() == null ? "" : page.getXml());
        xml.setEditable(false);
        xml.setPrefRowCount(14);
        xml.setWrapText(true);
        box.getChildren().add(new Label("页面 XML："));
        box.getChildren().add(xml);

        byte[] audio = page.getAudioData();
        if (audio == null && bin.getAudioList().size() > index) audio = bin.getAudioList().get(index);
        box.getChildren().add(audioButtons(audio, "tc_page_" + (index + 1)));
        box.getChildren().add(imageSection(pageImageBlocks(page), "tc_" + (index + 1)));
        box.getChildren().add(new Label("提示：TC/BIN 的文字写在页面 XML 中，请用「生成新文件」重建容器来修改内容。"));

        Button playAll = new Button("导出全部音频为 MP3…");
        playAll.setOnAction(e -> exportAllAudio());
        box.getChildren().add(playAll);

        detailBox.getChildren().setAll(box);
    }

    /** 收集页面 XML 引用的全部图片块（去重）。 */
    private List<byte[]> pageImageBlocks(BinTcFileParser.Page page) {
        List<byte[]> out = new ArrayList<byte[]>();
        String xml = page.getXml() == null ? "" : page.getXml();
        Matcher m = IMG_NODE.matcher(xml);
        while (m.find()) {
            String src = m.group(2);
            byte[] block = bin.getImageMap().get(src);
            if (block == null) {
                if ("front.png".equals(src)) block = page.getFrontImage();
                else if ("back.png".equals(src)) block = page.getBackImage();
            }
            if (block != null && BinTcFileParser.isBitmapBlock(block) && !out.contains(block)) out.add(block);
        }
        if (out.isEmpty()) {
            if (page.getFrontImage() != null) out.add(page.getFrontImage());
            if (page.getBackImage() != null) out.add(page.getBackImage());
        }
        return out;
    }

    /** 按 XML 位置属性绘制页面中的全部图片，返回第一张用于状态说明。 */
    private BinTcFileParser.Bitmap drawTcImages(GraphicsContext g, BinTcFileParser.Page page) {
        BinTcFileParser.Bitmap first = null;
        String xml = page.getXml() == null ? "" : page.getXml();
        Matcher m = IMG_NODE.matcher(xml);
        while (m.find()) {
            String attrs = m.group(1);
            String src = m.group(2);
            byte[] block = bin.getImageMap().get(src);
            if (block == null) {
                if ("front.png".equals(src)) block = page.getFrontImage();
                else if ("back.png".equals(src)) block = page.getBackImage();
            }
            BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(block);
            if (b == null) continue;
            if (first == null) first = b;
            int x = BinTcFileParser.attrInt(attrs, "x", 4);
            int y = BinTcFileParser.attrInt(attrs, "y", 0);
            int w = BinTcFileParser.attrInt(attrs, "w", b.getWidth());
            int h = BinTcFileParser.attrInt(attrs, "h", b.getHeight());
            g.drawImage(toImage(b), x * SCALE, y * SCALE, w * SCALE, h * SCALE);
        }
        return first;
    }

    private byte[] chooseTcBackground(BinTcFileParser.Page page) {
        String xml = page.getXml();
        if (xml != null) {
            Matcher m = IMG_SRC.matcher(xml);
            if (m.find()) {
                String src = m.group(1);
                byte[] block = bin.getImageMap().get(src);
                if (block != null) return block;
                if ("front.png".equals(src)) return page.getFrontImage();
                if ("back.png".equals(src)) return page.getBackImage();
            }
        }
        return page.getIndex() == 0 ? page.getFrontImage() : page.getBackImage();
    }

    private void exportHdAllAudio() {
        if (hd == null) return;
        File dir = chooseDirectory("选择导出目录");
        if (dir == null) return;
        int ok = 0;
        for (HdFileParser.HdPoem p : hd.getPoems()) {
            for (HdFileParser.HdPoem.AudioRef ref : p.audioRefs()) {
                byte[] raw = hd.audioBlock(ref.getOffset(), ref.getSize());
                if (raw == null || raw.length == 0) continue;
                Mp3Extractor.Mp3Result r = Mp3Extractor.INSTANCE.extract(raw);
                byte[] out = r != null ? r.getMp3() : raw;
                String base = String.format(Locale.ROOT, "%04d_%s", p.getIndex(), ref.getKind());
                try {
                    Files.write(new File(dir, base + ".mp3").toPath(), out);
                    ok++;
                } catch (Exception ignored) { }
            }
        }
        showInfo("完成", "已导出 " + ok + " 个音频文件到：\n" + dir.getAbsolutePath());
    }

    private void exportAllAudio() {
        if (bin == null || bin.getAudioList().isEmpty()) {
            showInfo("提示", "该容器没有可导出的音频块");
            return;
        }        File dir = chooseDirectory("选择导出目录");
        if (dir == null) return;
        int ok = 0;
        for (int i = 0; i < bin.getAudioList().size(); i++) {
            byte[] raw = bin.getAudioList().get(i);
            Mp3Extractor.Mp3Result r = Mp3Extractor.INSTANCE.extract(raw);
            byte[] out = r != null ? r.getMp3() : raw;
            try {
                Files.write(new File(dir, "audio_" + (i + 1) + ".mp3").toPath(), out);
                ok++;
            } catch (Exception ignored) { }
        }
        showInfo("完成", "已导出 " + ok + " 个音频到：\n" + dir.getAbsolutePath());
    }

    // ------------------------------------------------------------------ 画布工具
    private Canvas deviceCanvas() {
        return new Canvas(CANVAS_W * SCALE, CANVAS_H * SCALE);
    }

    private Node deviceFrame(Canvas canvas, String caption) {
        StackPane paper = new StackPane(canvas);
        paper.setStyle("-fx-padding: 14; -fx-background-color: #FFFFFF; "
                + "-fx-border-color: #C8C4B4; -fx-border-width: 2; -fx-border-radius: 6;");
        Label cap = new Label(caption);
        cap.setStyle("-fx-text-fill: #8A8574; -fx-font-size: 11px;");
        VBox box = new VBox(6, cap, paper);
        box.setAlignment(Pos.CENTER);
        return box;
    }

    private void drawPaper(GraphicsContext g) {
        g.setFill(Color.web("#FFFDF6"));
        g.fillRect(0, 0, CANVAS_W * SCALE, CANVAS_H * SCALE);
    }

    private void drawCentered(GraphicsContext g, String text, double size, double y, FontWeight weight) {
        if (text == null || text.isEmpty()) return;
        g.setFill(Color.BLACK);
        g.setFont(Font.font("sans-serif", weight, size));
        Text helper = new Text(text);
        helper.setFont(g.getFont());
        double w = helper.getLayoutBounds().getWidth();
        g.fillText(text, (CANVAS_W * SCALE - w) / 2, y);
    }

    /** 按画布宽度折行绘制，返回下一个 y。 */
    private int drawWrapped(GraphicsContext g, String text, double size, int y, double maxW, int lineH) {
        if (text == null || text.isEmpty()) return y;
        g.setFont(Font.font(size));
        StringBuilder line = new StringBuilder();
        Text helper = new Text();
        helper.setFont(g.getFont());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                g.fillText(line.toString(), 20 * SCALE, y * SCALE);
                y += lineH;
                line.setLength(0);
                continue;
            }
            line.append(c);
            helper.setText(line.toString());
            if (helper.getLayoutBounds().getWidth() > maxW * SCALE) {
                String s = line.substring(0, line.length() - 1);
                g.fillText(s, 20 * SCALE, y * SCALE);
                y += lineH;
                line.setLength(0);
                line.append(c);
            }
        }
        if (line.length() > 0) {
            g.fillText(line.toString(), 20 * SCALE, y * SCALE);
            y += lineH;
        }
        return y;
    }

    private static void saveBitmapPng(byte[] block, File out) throws Exception {
        BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(block);
        if (b == null) throw new IllegalArgumentException("不是有效的 1bpp 位图块");
        java.awt.image.BufferedImage bi = new java.awt.image.BufferedImage(
                b.getWidth(), b.getHeight(), java.awt.image.BufferedImage.TYPE_INT_ARGB);
        int[] px = b.getArgb();
        for (int y = 0; y < b.getHeight(); y++) {
            for (int x = 0; x < b.getWidth(); x++) bi.setRGB(x, y, px[y * b.getWidth() + x]);
        }
        ImageIO.write(bi, "png", out);
    }

    /** 把内嵌 1bpp 位图铺到墨水屏画布底层（按画布等比缩放）。 */
    private void drawImages(GraphicsContext g, List<byte[]> blocks) {
        if (blocks == null || blocks.isEmpty()) return;
        for (byte[] block : blocks) {
            BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(block);
            if (b == null) continue;
            double fit = Math.min((CANVAS_W * SCALE) / b.getWidth(), (CANVAS_H * SCALE) / b.getHeight());
            double x = (CANVAS_W * SCALE - b.getWidth() * fit) / 2;
            g.drawImage(toImage(b), x, 0, b.getWidth() * fit, b.getHeight() * fit);
        }
    }

    /**
     * 单词类条目的插图：官方单词书的插图是一整幅 232×344 背景图，
     * 单词/音标/释义等文字叠在其上。这里按「左侧插图 + 右侧文字」布局，
     * 保证文字不被图片盖住；若图片本身就是整屏则铺满底层。
     */
    private void drawWordImages(GraphicsContext g, List<byte[]> blocks) {
        if (blocks == null || blocks.isEmpty()) return;
        for (byte[] block : blocks) {
            BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(block);
            if (b == null) continue;
            double cw = CANVAS_W * SCALE;
            double ch = CANVAS_H * SCALE;
            if (b.getWidth() >= CANVAS_W && b.getHeight() >= CANVAS_H) {
                // 整屏背景：铺满画布，文字以白底衬托
                g.drawImage(toImage(b), 0, 0, cw, ch);
                g.setFill(Color.color(1, 1, 1, 0.82));
                g.fillRect(0, 0, cw, ch);
                g.setFill(Color.BLACK);
            } else {
                // 小图：等比缩放后置于左上，留出文字区
                double fit = Math.min(cw * 0.42 / b.getWidth(), ch * 0.42 / b.getHeight());
                double w = b.getWidth() * fit;
                double h = b.getHeight() * fit;
                g.drawImage(toImage(b), 8, 8, w, h);
                g.setStroke(Color.color(0.15, 0.15, 0.15, 0.6));
                g.setLineWidth(1);
                g.strokeRect(8, 8, w, h);
            }
        }
    }

    /** 详情页的图片缩略图与导出按钮。 */
    private Node imageSection(List<byte[]> blocks, String base) {
        VBox box = new VBox(6);
        if (blocks == null || blocks.isEmpty()) return box;
        box.getChildren().add(new Label("内嵌图片（" + blocks.size() + " 张）："));
        HBox row = new HBox(8);
        for (int i = 0; i < blocks.size(); i++) {
            final int idx = i;
            final byte[] block = blocks.get(i);
            BinTcFileParser.Bitmap b = BinTcFileParser.decodeBitmap(block);
            if (b == null) continue;
            ImageView iv = new ImageView(toImage(b));
            iv.setFitWidth(58);
            iv.setFitHeight(86);
            iv.setPreserveRatio(true);
            iv.setStyle("-fx-border-color: #C8C4B4;");
            Button save = new Button("导出");
            save.setOnAction(e -> exportImage(block, base + "_" + (idx + 1) + ".png"));
            VBox cell = new VBox(4, iv, save);
            cell.setAlignment(Pos.CENTER);
            row.getChildren().add(cell);
        }
        box.getChildren().add(row);
        return box;
    }

    private void exportImage(byte[] block, String suggested) {
        FileChooser fc = new FileChooser();
        fc.setTitle("导出图片为 PNG");
        fc.setInitialDirectory(file.getParentFile());
        fc.setInitialFileName(suggested);
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("PNG", "*.png"));
        File out = fc.showSaveDialog(stage);
        if (out == null) return;
        try {
            saveBitmapPng(block, out);
            status.setText("已导出图片：" + out.getAbsolutePath());
        } catch (Exception e) {
            alert("导出失败", e.getMessage());
        }
    }

    private WritableImage toImage(BinTcFileParser.Bitmap b) {
        WritableImage img = new WritableImage(b.getWidth(), b.getHeight());
        PixelWriter pw = img.getPixelWriter();
        int[] argb = b.getArgb();
        for (int y = 0; y < b.getHeight(); y++) {
            for (int x = 0; x < b.getWidth(); x++) {
                pw.setArgb(x, y, argb[y * b.getWidth() + x]);
            }
        }
        return img;
    }

    private String keyText(byte[] key) {
        if (key == null) return "null";
        StringBuilder sb = new StringBuilder();
        for (byte b : key) sb.append((char) b);
        return "\"" + sb.toString() + "\"";
    }

    // ------------------------------------------------------------------ 音频
    private Node audioButtons(byte[] raw, String base) {
        HBox box = new HBox(8);
        if (raw == null || raw.length == 0) {
            box.getChildren().add(new Label("（无音频）"));
            return box;
        }
        Label infoL = new Label("音频 " + raw.length + " B"
                + (raw.length >= 3 && raw[0] == 'I' && raw[1] == 'D' && raw[2] == '3' ? " · ID3 明文" : " · 加密块已解密"));
        Button play = new Button("播放 / 导出 MP3");
        play.setOnAction(e -> exportMp3(raw, base));
        box.getChildren().addAll(infoL, play);
        return box;
    }

    private void exportMp3(byte[] raw, String base) {
        Mp3Extractor.Mp3Result r = Mp3Extractor.INSTANCE.extract(raw);
        byte[] out = r != null ? r.getMp3() : raw;
        FileChooser fc = new FileChooser();
        fc.setTitle("导出 MP3");
        fc.setInitialDirectory(file.getParentFile());
        fc.setInitialFileName(base + ".mp3");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("MP3", "*.mp3"));
        File f = fc.showSaveDialog(stage);
        if (f == null) return;
        try {
            Files.write(f.toPath(), out);
            String msg = "已导出：" + f.getAbsolutePath();
            if (r != null) {
                msg += "\n采样率 " + r.getHeader().getSampleRate() + " Hz · "
                        + String.format(Locale.ROOT, "%.1f", r.getDurationSec()) + " 秒 · "
                        + r.getRealFrames() + " 帧";
            }
            showInfo("导出完成", msg);
            // 交给系统默认播放器
            try {
                java.awt.Desktop.getDesktop().open(f);
            } catch (Throwable ignored) { }
        } catch (Exception ex) {
            alert("导出失败", ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ 生成新文件
    private void showGenerateDialog() {
        Stage dlg = new Stage();
        dlg.initOwner(stage);
        dlg.setTitle("生成新资源文件");

        TextField nameField = new TextField();
        nameField.setPromptText("书名 / 歌单名");
        TextArea contentArea = new TextArea();
        contentArea.setPromptText("每行一条：标题|作者|朝代|正文（\\n 表示换行）");
        contentArea.setPrefRowCount(8);

        Button hdBtn = new Button("生成 .hd 古诗文");
        hdBtn.setOnAction(e -> {
            String name = nameField.getText().trim();
            if (name.isEmpty()) { alert("提示", "请输入名称"); return; }
            List<HdFileGenerator.PoemItem> poems =
                    HdFileGenerator.INSTANCE.parsePoemsFromText(contentArea.getText());
            if (poems.isEmpty()) { alert("提示", "没有解析到条目"); return; }
            FileChooser fc = new FileChooser();
            fc.setInitialDirectory(file.getParentFile());
            fc.setInitialFileName(name.replaceAll("[\\\\/:*?\"<>|]", "_") + ".hd");
            fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("HD", "*.hd"));
            File out = fc.showSaveDialog(dlg);
            if (out == null) return;
            int id = HdFileGenerator.INSTANCE.generate(out, name, poems);
            if (id >= 0) {
                showInfo("完成", "已生成 .hd：\n" + out.getAbsolutePath() + "\n书号=" + id + "，条目=" + poems.size());
                dlg.close();
                if (onChanged != null) onChanged.run();
            } else alert("失败", "生成失败");
        });

        Button tcBtn = new Button("生成 .tc 听书（选图片/MP3）…");
        tcBtn.setOnAction(e -> showTcGenerateDialog(dlg));

        VBox root = new VBox(10, new Label("名称："), nameField,
                new Label("内容："), contentArea, hdBtn, tcBtn);
        root.setPadding(new Insets(14));
        dlg.setScene(new javafx.scene.Scene(root, 520, 360));
        dlg.show();
    }

    private void showTcGenerateDialog(Stage parent) {
        Stage dlg = new Stage();
        dlg.initOwner(parent);
        dlg.setTitle("生成 .tc 音乐合集");

        TextField titleField = new TextField();
        titleField.setPromptText("歌曲名");
        TextField artistField = new TextField();
        artistField.setPromptText("作者/演唱");
        TextArea lyricArea = new TextArea();
        lyricArea.setPromptText("歌词，每行一句");
        lyricArea.setPrefRowCount(6);

        final File[] cover = new File[1];
        final File[] front = new File[1];
        final File[] mp3 = new File[1];
        Button coverBtn = new Button("选择封面图…");
        coverBtn.setOnAction(e -> cover[0] = chooseFile("选择封面图", "*.png", "*.jpg", "*.jpeg", "*.bmp"));
        Button frontBtn = new Button("选择背景图…");
        frontBtn.setOnAction(e -> front[0] = chooseFile("选择背景图", "*.png", "*.jpg", "*.jpeg", "*.bmp"));
        Button mp3Btn = new Button("选择 MP3…");
        mp3Btn.setOnAction(e -> mp3[0] = chooseFile("选择 MP3", "*.mp3"));

        Label statusL = new Label("歌曲 1 · 封面/背景/MP3 未选择");
        Button genBtn = new Button("生成 .tc");
        genBtn.setOnAction(e -> {
            if (mp3[0] == null || !mp3[0].exists()) { alert("提示", "请选择 MP3"); return; }
            byte[] coverPx = loadPixels(cover[0]);
            byte[] frontPx = loadPixels(front[0]);
            List<String> lyrics = new ArrayList<String>();
            for (String line : lyricArea.getText().split("\\r?\\n")) {
                if (!line.trim().isEmpty()) lyrics.add(line.trim());
            }
            TcFileGenerator.SongItem item = new TcFileGenerator.SongItem(
                    titleField.getText().trim(), artistField.getText().trim(), lyrics,
                    coverPx, frontPx, readFile(mp3[0]));

            FileChooser fc = new FileChooser();
            fc.setInitialDirectory(file.getParentFile());
            String nm = titleField.getText().trim().isEmpty() ? "music" : titleField.getText().trim();
            fc.setInitialFileName(nm.replaceAll("[\\\\/:*?\"<>|]", "_") + ".tc");
            fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("TC", "*.tc"));
            File out = fc.showSaveDialog(dlg);
            if (out == null) return;
            long total = TcFileGenerator.INSTANCE.buildTc(
                    Arrays.asList(item), System.currentTimeMillis() % 100000 + 50000, out);
            if (total > 0) {
                showInfo("完成", "已生成 .tc：\n" + out.getAbsolutePath() + "\n大小=" + total + " B");
                dlg.close();
                if (onChanged != null) onChanged.run();
            } else alert("失败", "生成失败，请查看日志");
        });

        VBox root = new VBox(10,
                new Label("歌曲名："), titleField,
                new Label("作者："), artistField,
                new Label("歌词："), lyricArea,
                new HBox(8, coverBtn, frontBtn, mp3Btn), statusL, genBtn);
        root.setPadding(new Insets(14));
        dlg.setScene(new javafx.scene.Scene(root, 520, 480));
        dlg.show();
    }

    private File chooseFile(String title, String... exts) {
        FileChooser fc = new FileChooser();
        fc.setTitle(title);
        fc.setInitialDirectory(file.getParentFile());
        for (String e : exts) fc.getExtensionFilters().add(new FileChooser.ExtensionFilter(e, e));
        return fc.showOpenDialog(stage);
    }

    private File chooseDirectory(String title) {
        javafx.stage.DirectoryChooser dc = new javafx.stage.DirectoryChooser();
        dc.setTitle(title);
        dc.setInitialDirectory(file.getParentFile());
        return dc.showDialog(stage);
    }

    private byte[] loadPixels(File f) {
        if (f == null || !f.exists()) return TcFileGenerator.blankPixels();
        try {
            javafx.scene.image.Image img = new javafx.scene.image.Image(f.toURI().toString());
            int w = (int) img.getWidth();
            int h = (int) img.getHeight();
            int[] argb = new int[w * h];
            img.getPixelReader().getPixels(0, 0, w, h,
                    javafx.scene.image.PixelFormat.getIntArgbInstance(), argb, 0, w);
            return TcFileGenerator.scaleAndDither(argb, w, h);
        } catch (Exception e) {
            return TcFileGenerator.blankPixels();
        }
    }

    private byte[] readFile(File f) {
        try { return Files.readAllBytes(f.toPath()); } catch (Exception e) { return new byte[0]; }
    }

    // ------------------------------------------------------------------ 小工具
    private Node sectionHeader(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-font-weight: bold; -fx-text-fill: #2C5F8A;");
        return l;
    }

    private Node info(String key, String value) {
        Label l = new Label(key + "：" + value);
        l.setWrapText(true);
        return l;
    }

    private void showInfo(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.initOwner(stage);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg);
        a.showAndWait();
    }

    private void alert(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.initOwner(stage);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg == null ? "" : msg);
        a.showAndWait();
    }
}
