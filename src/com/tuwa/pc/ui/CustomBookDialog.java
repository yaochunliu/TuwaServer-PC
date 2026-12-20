package com.tuwa.pc.ui;

import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.HdFileGenerator;
import com.tuwa.pc.data.LayerComposer;
import com.tuwa.pc.data.TcFileGenerator;
import com.tuwa.pc.data.TxtToHdConverter;
import com.tuwa.pc.model.Book;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.Label;
import javafx.scene.control.Separator;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 新建自定义书籍（对齐安卓端 CustomBookActivity）：
 * - HD：文本条目可选附带图片路径与音频路径，生成 .hd；
 * - TC：每首歌的封面/背景用分层编辑器加入文字、图片、符号，并选择 MP3，生成 .tc。
 */
public final class CustomBookDialog {

    private static final String[] DITHERS = {"Floyd–Steinberg", "有序抖动 4×4", "有序抖动 8×8"};
    private static final String[] TYPES = {"HD（古诗文/单词）", "TC（音乐/知识卡片）"};

    private final Stage owner;
    private final File booksDir;
    private final Runnable onChanged;
    private final Stage stage;

    private final TextField nameField = new TextField();
    private final TextField pressField = new TextField();
    private final ChoiceBox<String> categoryBox = new ChoiceBox<String>();
    private final ChoiceBox<String> typeBox = new ChoiceBox<String>(FXCollections.observableArrayList(TYPES));
    private final ChoiceBox<String> ditherBox = new ChoiceBox<String>(FXCollections.observableArrayList(DITHERS));
    private final TextArea contentArea = new TextArea();
    private final Label status = new Label();
    private final VBox hdPane = new VBox(8);
    private final VBox tcPane = new VBox(8);
    private final VBox songRows = new VBox(8);
    private final ObservableList<SongDraft> drafts = FXCollections.observableArrayList();

    private CustomBookDialog(Stage owner, File booksDir, Runnable onChanged) {
        this.owner = owner;
        this.booksDir = booksDir;
        this.onChanged = onChanged;
        this.stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(Modality.APPLICATION_MODAL);
        stage.setTitle("新建自定义书籍");
        List<String> cats = new ArrayList<String>();
        for (Book.Category c : Book.CATEGORIES) cats.add(c.cId + " · " + c.name);
        categoryBox.setItems(FXCollections.observableArrayList(cats));
        categoryBox.getSelectionModel().select(0);
        typeBox.getSelectionModel().select(0);
        ditherBox.getSelectionModel().select(TcFileGenerator.getDitherMode());
        buildUI();
        addSong();
    }

    public static void show(Stage owner, File booksDir, Runnable onChanged) {
        new CustomBookDialog(owner, booksDir, onChanged).stage.showAndWait();
    }

    private void buildUI() {
        VBox root = new VBox(10);
        root.setPadding(new Insets(14));

        HBox top = new HBox(8,
                labeled("书名", nameField, 220),
                labeled("出版社/来源", pressField, 180),
                labeled("分类", categoryBox, 170),
                labeled("文件类型", typeBox, 210),
                labeled("抖动方式", ditherBox, 190));
        top.setAlignment(Pos.CENTER_LEFT);

        contentArea.setPrefRowCount(12);
        contentArea.setWrapText(true);
        contentArea.setPromptText("每行一条：标题|作者|朝代|正文[|图片路径[|音频路径]]\n正文里的换行写成 \\n");
        Button importBtn = new Button("导入 TXT…");
        importBtn.setOnAction(e -> importTxt());
        hdPane.getChildren().addAll(
                new Label("HD 内容（古诗文 / 单词 / 句子；可选插图与音频）："),
                contentArea,
                new HBox(8, importBtn,
                        new Label("提示：图片会自动转成 232×344 1bpp；音频填 .mp3 路径，设备联网后可读。")));

        Button addSongBtn = new Button("添加一首歌");
        addSongBtn.setOnAction(e -> addSong());
        tcPane.getChildren().addAll(
                new Label("TC 歌曲列表：封面/背景用图片编辑器叠加文字、图片、符号，再选 MP3。"),
                songRows, addSongBtn);

        typeBox.valueProperty().addListener((obs, o, n) -> {
            boolean hd = n != null && n.startsWith("HD");
            hdPane.setVisible(hd);
            hdPane.setManaged(hd);
            tcPane.setVisible(!hd);
            tcPane.setManaged(!hd);
        });
        hdPane.setVisible(true);
        tcPane.setVisible(false);
        tcPane.setManaged(false);

        Button createBtn = new Button("生成并加入书库");
        createBtn.setStyle("-fx-base: #1976D2; -fx-text-fill: white; -fx-font-weight: bold;");
        createBtn.setOnAction(e -> create());
        Button closeBtn = new Button("关闭");
        closeBtn.setOnAction(e -> stage.close());
        status.setStyle("-fx-text-fill: #666;");
        HBox bottom = new HBox(8, createBtn, closeBtn, status);
        bottom.setAlignment(Pos.CENTER_LEFT);

        VBox.setVgrow(hdPane, Priority.ALWAYS);
        VBox.setVgrow(tcPane, Priority.ALWAYS);
        root.getChildren().addAll(top, new Separator(), hdPane, tcPane, bottom);
        stage.setScene(new javafx.scene.Scene(root, 1100, 760));
    }

    private static HBox labeled(String label, javafx.scene.control.Control node, double width) {
        node.setPrefWidth(width);
        HBox box = new HBox(6, new Label(label), node);
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }

    private void importTxt() {
        FileChooser fc = new FileChooser();
        fc.setTitle("导入 TXT 内容");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("文本", "*.txt"));
        File f = fc.showOpenDialog(stage);
        if (f == null) return;
        try {
            contentArea.setText(TxtToHdConverter.readPlainText(f));
            status.setText("已导入 " + f.getName());
        } catch (Exception e) {
            alert("读取失败", e.getMessage());
        }
    }

    private void addSong() {
        SongDraft d = new SongDraft();
        d.index = drafts.size() + 1;
        d.title = new TextField(); d.title.setPromptText("歌曲名");
        d.artist = new TextField(); d.artist.setPromptText("作者/演唱");
        d.lyrics = new TextArea(); d.lyrics.setPromptText("歌词，每行一句"); d.lyrics.setPrefRowCount(4);
        d.coverPreview = new ImageView(); d.coverPreview.setFitWidth(116); d.coverPreview.setFitHeight(172);
        d.frontPreview = new ImageView(); d.frontPreview.setFitWidth(116); d.frontPreview.setFitHeight(172);
        d.coverBtn = new Button("编辑封面…");
        d.frontBtn = new Button("编辑背景…");
        d.audioBtn = new Button("选择 MP3…");
        d.info = new Label("封面/背景/音频未选择");

        d.coverBtn.setOnAction(e -> {
            byte[] r = LayerEditorDialog.edit(stage, d.coverBlock, ditherBox.getSelectionModel().getSelectedIndex());
            if (r != null) {
                d.coverBlock = r;
                d.coverPreview.setImage(LayerComposer.bitmapPreview(r, 1));
                updateSongInfo(d);
            }
        });
        d.frontBtn.setOnAction(e -> {
            byte[] r = LayerEditorDialog.edit(stage, d.frontBlock, ditherBox.getSelectionModel().getSelectedIndex());
            if (r != null) {
                d.frontBlock = r;
                d.frontPreview.setImage(LayerComposer.bitmapPreview(r, 1));
                updateSongInfo(d);
            }
        });
        d.audioBtn.setOnAction(e -> {
            FileChooser fc = new FileChooser();
            fc.setTitle("选择 MP3");
            fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("MP3", "*.mp3"));
            File f = fc.showOpenDialog(stage);
            if (f == null) return;
            try {
                d.audio = Files.readAllBytes(f.toPath());
                d.audioName = f.getName();
                updateSongInfo(d);
            } catch (Exception ex) {
                alert("读取失败", ex.getMessage());
            }
        });
        Button remove = new Button("移除");
        remove.setOnAction(e -> {
            songRows.getChildren().remove(d.row);
            drafts.remove(d);
            reindex();
        });

        VBox left = new VBox(4, new Label("歌曲 " + d.index), d.title, d.artist, d.lyrics,
                new HBox(6, d.coverBtn, d.frontBtn, d.audioBtn, remove), d.info);
        VBox right = new VBox(4, new Label("封面"), d.coverPreview, new Label("背景"), d.frontPreview);
        HBox row = new HBox(12, left, right);
        row.setPadding(new Insets(8));
        row.setStyle("-fx-border-color: #DDD; -fx-border-radius: 4;");
        d.row = row;
        drafts.add(d);
        songRows.getChildren().add(row);
    }

    private void reindex() {
        for (int i = 0; i < drafts.size(); i++) {
            drafts.get(i).index = i + 1;
            ((Label) ((VBox) drafts.get(i).row.getChildren().get(0)).getChildren().get(0))
                    .setText("歌曲 " + (i + 1));
        }
    }

    private void updateSongInfo(SongDraft d) {
        d.info.setText("封面: " + (d.coverBlock != null ? "已编辑" : "未选择")
                + " · 背景: " + (d.frontBlock != null ? "已编辑" : "未选择")
                + " · 音频: " + (d.audioName == null ? "未选择" : d.audioName));
    }

    private void create() {
        String name = nameField.getText().trim();
        if (name.isEmpty()) { status.setText("请输入书名"); return; }
        int cId = parseCategory();
        int mode = ditherBox.getSelectionModel().getSelectedIndex();
        TcFileGenerator.setDitherMode(mode);
        boolean hd = typeBox.getValue().startsWith("HD");
        try {
            if (hd) createHd(name, cId);
            else createTc(name, cId);
        } catch (Exception e) {
            e.printStackTrace();
            status.setText("生成失败：" + e.getMessage());
            alert("失败", e.getMessage());
        }
    }

    private int parseCategory() {
        String v = categoryBox.getValue();
        if (v == null) return 1;
        try { return Integer.parseInt(v.substring(0, v.indexOf(' '))); }
        catch (Exception e) { return 1; }
    }

    private void createHd(String name, int cId) throws Exception {
        List<HdFileGenerator.PoemItem> poems =
                HdFileGenerator.INSTANCE.parsePoemsFromText(contentArea.getText());
        if (poems.isEmpty()) { status.setText("请至少输入一条内容"); return; }
        long ts = System.currentTimeMillis();
        int bookId = (int) (ts % 90000) + 10000;
        File v1 = new File(booksDir, "book/v1");
        v1.mkdirs();
        File out = new File(v1, bookId + "_" + ts + ".hd");
        int genId = HdFileGenerator.INSTANCE.generate(out, name, poems);
        if (genId <= 0) throw new IllegalStateException("HD 生成失败");
        registerBook(out, "hd", genId, cId, name, poems.size());
        status.setText("已生成 HD：" + out.getName());
        info("完成", "已生成并加入书库：\n" + out.getAbsolutePath()
                + "\n条目=" + poems.size() + " · 书号=" + genId);
        if (onChanged != null) onChanged.run();
    }

    private void createTc(String name, int cId) throws Exception {
        if (drafts.isEmpty()) { status.setText("请至少添加一首歌"); return; }
        List<TcFileGenerator.SongItem> items = new ArrayList<TcFileGenerator.SongItem>();
        int lineCount = 0;
        for (int i = 0; i < drafts.size(); i++) {
            SongDraft d = drafts.get(i);
            if (d.coverBlock == null) { status.setText("第 " + (i + 1) + " 首：请编辑封面"); return; }
            if (d.frontBlock == null) { status.setText("第 " + (i + 1) + " 首：请编辑背景"); return; }
            if (d.audio == null || d.audio.length == 0) { status.setText("第 " + (i + 1) + " 首：请选择 MP3"); return; }
            List<String> lyrics = wrapLines(d.lyrics.getText());
            if (lyrics.isEmpty()) { status.setText("第 " + (i + 1) + " 首：请填写歌词"); return; }
            String title = d.title.getText().trim();
            if (title.isEmpty()) title = "歌曲" + (i + 1);
            byte[] coverPixels = stripHeader(d.coverBlock);
            byte[] frontPixels = stripHeader(d.frontBlock);
            items.add(new TcFileGenerator.SongItem(title, d.artist.getText().trim(),
                    lyrics, coverPixels, frontPixels, d.audio));
            lineCount += lyrics.size();
        }
        long ts = System.currentTimeMillis();
        int bookId = (int) (ts % 90000) + 50000;
        File v1 = new File(booksDir, "book/v1");
        v1.mkdirs();
        File out = new File(v1, bookId + "_" + ts + ".tc");
        long total = TcFileGenerator.INSTANCE.buildTc(items, bookId, out);
        if (total <= 0) throw new IllegalStateException("TC 生成失败");
        registerBook(out, "tc", bookId, cId, name, lineCount);
        status.setText("已生成 TC：" + out.getName() + "（" + total + " B）");
        info("完成", "已生成并加入书库：\n" + out.getAbsolutePath()
                + "\n歌曲=" + items.size() + " · 歌词行=" + lineCount);
        if (onChanged != null) onChanged.run();
    }

    private static byte[] stripHeader(byte[] block) {
        if (block == null || block.length < 8) return TcFileGenerator.blankPixels();
        return java.util.Arrays.copyOfRange(block, 8, block.length);
    }

    private static List<String> wrapLines(String text) {
        List<String> out = new ArrayList<String>();
        if (text == null) return out;
        for (String raw : text.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            while (line.length() > 11) {
                out.add(line.substring(0, 11));
                line = line.substring(11);
            }
            if (!line.isEmpty()) out.add(line);
        }
        return out;
    }

    private void registerBook(File out, String ext, int bookId, int cId, String name, int count) throws Exception {
        Database db = Database.get();
        Book b = new Book();
        b.name = name;
        b.fileName = out.getName();
        b.filePath = out.getAbsolutePath();
        b.fileSize = out.length();
        b.fileExt = ext;
        b.bookId = bookId;
        b.pushId = db.nextPushId();
        b.categoryId = cId;
        b.category = Book.categoryIdToName(cId);
        b.l1CategoryId = cId;
        b.l1CategoryName = b.category;
        b.press = pressField.getText().trim();
        b.l4PressName = b.press;
        b.count = count;
        b.md5 = md5Hex(out);
        b.isDownloaded = true;
        b.updateTime = System.currentTimeMillis() / 1000;
        b.timestamp = System.currentTimeMillis();
        db.insertBook(b);
    }

    private static String md5Hex(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] d = md.digest(Files.readAllBytes(f.toPath()));
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private void info(String title, String msg) {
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

    private static final class SongDraft {
        int index;
        TextField title, artist;
        TextArea lyrics;
        ImageView coverPreview, frontPreview;
        Button coverBtn, frontBtn, audioBtn;
        Label info;
        HBox row;
        byte[] coverBlock, frontBlock, audio;
        String audioName;
    }
}
