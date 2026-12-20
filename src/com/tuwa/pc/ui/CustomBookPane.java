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
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import java.io.File;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 自定义书籍生成面板（对齐安卓端 CustomBookActivity）。
 *
 * <p>提供：
 * <ul>
 *   <li>生成格式选择：HD（古诗文 / 单词 / 句子）、TC（音乐/知识卡片）、BIN（暂未支持）；</li>
 *   <li>资源分类选择：背单词 / 听力练习 / 口语通关 / 古诗文 / 知识卡片 / 电子书 / 听书馆；</li>
 *   <li>逐条填写：标题、文本、音频文件、图片文件；</li>
 *   <li>HD 支持「诗文 / 单词」两种条目模板，TC 支持逐首填歌名、作者、歌词、封面、背景、MP3。</li>
 * </ul>
 *
 * <p>生成后自动写入 data/books/book/v1/、登记到 SQLite 书库并刷新书目管理。
 */
public final class CustomBookPane {

    private static final String[] DITHERS = {"Floyd–Steinberg", "有序抖动 4×4", "有序抖动 8×8"};
    private static final String[] FORMATS = {
            "HD · 古诗文（标题/作者/正文/插图/朗读）",
            "HD · 单词（单词/音标/释义/例句/发音/插图）",
            "HD · 句子（句子ID/正文/朗读）",
            "TC · 音乐/知识卡片（歌名/歌词/封面/背景/MP3）",
            "BIN · 二进制容器（暂未支持）"};

    private final Stage owner;
    private final File booksDir;
    private final Runnable onChanged;

    private final TextField nameField = new TextField();
    private final TextField pressField = new TextField();
    private final ChoiceBox<String> categoryBox = new ChoiceBox<String>();
    private final ChoiceBox<String> formatBox = new ChoiceBox<String>(FXCollections.observableArrayList(FORMATS));
    private final ChoiceBox<String> ditherBox = new ChoiceBox<String>(FXCollections.observableArrayList(DITHERS));
    private final Label status = new Label();

    /** HD 条目草稿（逐条填写）。 */
    private final VBox hdRows = new VBox(8);
    private final ObservableList<HdDraft> hdDrafts = FXCollections.observableArrayList();
    /** TC 歌曲草稿。 */
    private final VBox songRows = new VBox(8);
    private final ObservableList<SongDraft> songDrafts = FXCollections.observableArrayList();

    private final VBox formatHint = new VBox(4);
    /** 内容容器（格式切换时重建其中的子节点）。 */
    private VBox body;

    public CustomBookPane(Stage owner, File booksDir, Runnable onChanged) {
        this.owner = owner;
        this.booksDir = booksDir;
        this.onChanged = onChanged;
        List<String> cats = new ArrayList<String>();
        for (Book.Category c : Book.CATEGORIES) cats.add(c.cId + " · " + c.name);
        categoryBox.setItems(FXCollections.observableArrayList(cats));
        categoryBox.getSelectionModel().select(0);
        formatBox.getSelectionModel().select(0);
        ditherBox.getSelectionModel().select(TcFileGenerator.getDitherMode());
    }

    /** 构建并返回面板根节点。 */
    public VBox build() {
        VBox root = new VBox(10);
        root.setPadding(new Insets(12));

        HBox top = new HBox(8,
                labeled("书名", nameField, 200),
                labeled("出版社", pressField, 140),
                labeled("分类", categoryBox, 160),
                labeled("生成格式", formatBox, 300),
                labeled("抖动方式", ditherBox, 170));
        top.setAlignment(Pos.CENTER_LEFT);

        formatHint.setStyle("-fx-text-fill: #666;");
        formatBox.valueProperty().addListener((obs, o, n) -> {
            updateFormatHint();
            refreshBody();
        });

        ScrollPane scroll = new ScrollPane();
        body = new VBox(8);
        scroll.setContent(body);
        scroll.setFitToWidth(true);
        VBox.setVgrow(scroll, Priority.ALWAYS);

        Button createBtn = new Button("生成并加入书库");
        createBtn.setStyle("-fx-base: #1976D2; -fx-text-fill: white; -fx-font-weight: bold;");
        createBtn.setOnAction(e -> create());
        status.setStyle("-fx-text-fill: #666;");
        HBox bottom = new HBox(8, createBtn, status);
        bottom.setAlignment(Pos.CENTER_LEFT);

        root.getChildren().addAll(top, new Separator(), formatHint, scroll, bottom);
        updateFormatHint();
        addHdEntry();
        addSong();
        refreshBody();
        return root;
    }

    // ------------------------------------------------------------------ 格式切换
    private void updateFormatHint() {
        String f = formatBox.getValue();
        formatHint.getChildren().clear();
        if (f == null) return;
        if (f.startsWith("TC")) {
            formatHint.getChildren().add(new Label(
                    "TC 格式：逐首填写歌名、作者、歌词、封面图、背景图与 MP3；封面/背景可用分层编辑器叠加文字、图片、符号。"));
        } else if (f.startsWith("BIN")) {
            formatHint.getChildren().add(new Label(
                    "BIN 格式与安卓端一致仍为「待开发」，请选择 HD 或 TC。"));
        } else if (f.contains("单词")) {
            formatHint.getChildren().add(new Label(
                    "单词格式：每条填写单词、音标、释义、例句（英/中）、发音 MP3 与插图；插图自动转 1bpp。"));
        } else if (f.contains("句子")) {
            formatHint.getChildren().add(new Label(
                    "句子格式：每条填写句子 ID、正文与朗读 MP3。"));
        } else {
            formatHint.getChildren().add(new Label(
                    "诗文格式：每条填写标题、作者、朝代、正文，可选插图与朗读 MP3。"));
        }
    }

    /** 根据当前格式重建内容区。 */
    private void refreshBody() {
        String f = formatBox.getValue();
        boolean tc = f != null && f.startsWith("TC");
        boolean bin = f != null && f.startsWith("BIN");
        if (body == null) return;
        body.getChildren().clear();
        if (tc) {
            body.getChildren().addAll(new Label("歌曲列表："), songRows, addSongButton());
        } else if (bin) {
            body.getChildren().add(new Label("BIN 格式暂未支持，请选择 HD 或 TC。"));
        } else {
            body.getChildren().addAll(new Label("条目列表："), hdRows, addHdButton());
        }
    }

    private Button addHdButton() {
        Button b = new Button("添加一条");
        b.setOnAction(e -> addHdEntry());
        return b;
    }

    private Button addSongButton() {
        Button b = new Button("添加一首歌");
        b.setOnAction(e -> addSong());
        return b;
    }

    // ------------------------------------------------------------------ HD 条目
    private void addHdEntry() {
        HdDraft d = new HdDraft();
        d.word = new TextField(); d.word.setPromptText("单词 / 标题");
        d.word.setPrefWidth(150);
        d.phonetic = new TextField(); d.phonetic.setPromptText("音标"); d.phonetic.setPrefWidth(110);
        d.meaning = new TextField(); d.meaning.setPromptText("释义 / 作者·朝代"); d.meaning.setPrefWidth(200);
        d.example = new TextArea(); d.example.setPromptText("例句 / 正文（可多行）"); d.example.setPrefRowCount(3);
        d.example.setPrefWidth(320);
        d.imageBtn = new Button("插图…");
        d.audioBtn = new Button("发音…");
        d.exAudioBtn = new Button("例句发音…");
        d.info = new Label("未选择插图/音频");

        d.imageBtn.setOnAction(e -> {
            File f = pickFile("选择插图", new String[]{"*.png", "*.jpg", "*.jpeg", "*.bmp"});
            if (f == null) return;
            d.imageFile = f;
            updateHdInfo(d);
        });
        d.audioBtn.setOnAction(e -> {
            File f = pickFile("选择音频（MP3）", new String[]{"*.mp3"});
            if (f == null) return;
            d.audioFile = f;
            updateHdInfo(d);
        });
        d.exAudioBtn.setOnAction(e -> {
            File f = pickFile("选择例句发音（MP3）", new String[]{"*.mp3"});
            if (f == null) return;
            d.exAudioFile = f;
            updateHdInfo(d);
        });
        Button remove = new Button("移除");
        remove.setOnAction(e -> {
            hdRows.getChildren().remove(d.row);
            hdDrafts.remove(d);
        });

        HBox line1 = new HBox(6, new Label("主字段"), d.word, d.phonetic, d.meaning);
        HBox line2 = new HBox(6, d.imageBtn, d.audioBtn, d.exAudioBtn, remove, d.info);
        VBox row = new VBox(4, line1, new Label("正文 / 例句："), d.example, line2);
        row.setPadding(new Insets(8));
        row.setStyle("-fx-border-color: #DDD; -fx-border-radius: 4;");
        d.row = row;
        hdDrafts.add(d);
        hdRows.getChildren().add(row);
        updateHdInfo(d);
    }

    private void updateHdInfo(HdDraft d) {
        d.info.setText("插图: " + (d.imageFile == null ? "无" : d.imageFile.getName())
                + " · 发音: " + (d.audioFile == null ? "无" : d.audioFile.getName())
                + " · 例句发音: " + (d.exAudioFile == null ? "无" : d.exAudioFile.getName()));
    }

    // ------------------------------------------------------------------ TC 歌曲
    private void addSong() {
        SongDraft d = new SongDraft();
        d.title = new TextField(); d.title.setPromptText("歌曲名"); d.title.setPrefWidth(200);
        d.artist = new TextField(); d.artist.setPromptText("作者/演唱"); d.artist.setPrefWidth(160);
        d.lyrics = new TextArea(); d.lyrics.setPromptText("歌词，每行一句"); d.lyrics.setPrefRowCount(4);
        d.lyrics.setPrefWidth(320);
        d.coverPreview = new ImageView(); d.coverPreview.setFitWidth(116); d.coverPreview.setFitHeight(172);
        d.frontPreview = new ImageView(); d.frontPreview.setFitWidth(116); d.frontPreview.setFitHeight(172);
        d.coverBtn = new Button("编辑封面…");
        d.frontBtn = new Button("编辑背景…");
        d.audioBtn = new Button("选择 MP3…");
        d.info = new Label("封面/背景/音频未选择");

        d.coverBtn.setOnAction(e -> {
            byte[] r = LayerEditorDialog.edit(owner, d.coverBlock, ditherBox.getSelectionModel().getSelectedIndex());
            if (r != null) {
                d.coverBlock = r;
                d.coverPreview.setImage(LayerComposer.bitmapPreview(r, 1));
                updateSongInfo(d);
            }
        });
        d.frontBtn.setOnAction(e -> {
            byte[] r = LayerEditorDialog.edit(owner, d.frontBlock, ditherBox.getSelectionModel().getSelectedIndex());
            if (r != null) {
                d.frontBlock = r;
                d.frontPreview.setImage(LayerComposer.bitmapPreview(r, 1));
                updateSongInfo(d);
            }
        });
        d.audioBtn.setOnAction(e -> {
            File f = pickFile("选择 MP3", new String[]{"*.mp3"});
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
            songDrafts.remove(d);
        });

        VBox left = new VBox(4, d.title, d.artist, d.lyrics,
                new HBox(6, d.coverBtn, d.frontBtn, d.audioBtn, remove), d.info);
        VBox right = new VBox(4, new Label("封面"), d.coverPreview, new Label("背景"), d.frontPreview);
        HBox row = new HBox(12, left, right);
        row.setPadding(new Insets(8));
        row.setStyle("-fx-border-color: #DDD; -fx-border-radius: 4;");
        d.row = row;
        songDrafts.add(d);
        songRows.getChildren().add(row);
        updateSongInfo(d);
    }

    private void updateSongInfo(SongDraft d) {
        d.info.setText("封面: " + (d.coverBlock != null ? "已编辑" : "未选择")
                + " · 背景: " + (d.frontBlock != null ? "已编辑" : "未选择")
                + " · 音频: " + (d.audioName == null ? "未选择" : d.audioName));
    }

    // ------------------------------------------------------------------ 生成
    private void create() {
        String name = nameField.getText().trim();
        if (name.isEmpty()) { status.setText("请输入书名"); return; }
        String fmt = formatBox.getValue();
        if (fmt == null) return;
        if (fmt.startsWith("BIN")) {
            status.setText("BIN 格式暂未支持（与安卓端一致）");
            alert("暂未支持", "BIN 格式与安卓端一致仍为「待开发」，请选择 HD 或 TC。");
            return;
        }
        int cId = parseCategory();
        int mode = ditherBox.getSelectionModel().getSelectedIndex();
        TcFileGenerator.setDitherMode(mode);
        try {
            if (fmt.startsWith("TC")) createTc(name, cId);
            else createHd(name, cId, fmt);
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

    private void createHd(String name, int cId, String fmt) throws Exception {
        boolean isWord = fmt.contains("单词");
        boolean isSentence = fmt.contains("句子");
        List<HdFileGenerator.PoemItem> poems = new ArrayList<HdFileGenerator.PoemItem>();
        for (HdDraft d : hdDrafts) {
            String main = d.word.getText().trim();
            if (main.isEmpty()) continue;
            byte[] img = d.imageFile == null ? null : HdFileGenerator.INSTANCE.readImageBlockPublic(d.imageFile);
            byte[] audio = d.audioFile == null ? null : readQuiet(d.audioFile);
            byte[] exAudio = d.exAudioFile == null ? null : readQuiet(d.exAudioFile);
            String example = d.example.getText() == null ? "" : d.example.getText().trim();
            if (isWord) {
                String[] ex = example.isEmpty() ? new String[]{"", ""} : example.split("\\|", 2);
                poems.add(HdFileGenerator.PoemItem.word(main, d.phonetic.getText().trim(),
                        d.meaning.getText().trim(),
                        ex.length > 0 ? ex[0] : "", ex.length > 1 ? ex[1] : "",
                        img, audio, exAudio));
            } else if (isSentence) {
                poems.add(HdFileGenerator.PoemItem.sentence(main, example, audio));
            } else {
                poems.add(new HdFileGenerator.PoemItem(main,
                        d.phonetic.getText().trim(), d.meaning.getText().trim(),
                        example, img, audio));
            }
        }
        if (poems.isEmpty()) { status.setText("请至少填写一条内容"); return; }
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
                + "\n条目=" + poems.size() + " · 书号=" + genId + " · 分类=" + categoryBox.getValue());
        if (onChanged != null) onChanged.run();
    }

    private void createTc(String name, int cId) throws Exception {
        if (songDrafts.isEmpty()) { status.setText("请至少添加一首歌"); return; }
        List<TcFileGenerator.SongItem> items = new ArrayList<TcFileGenerator.SongItem>();
        int lineCount = 0;
        for (int i = 0; i < songDrafts.size(); i++) {
            SongDraft d = songDrafts.get(i);
            if (d.coverBlock == null) { status.setText("第 " + (i + 1) + " 首：请编辑封面"); return; }
            if (d.frontBlock == null) { status.setText("第 " + (i + 1) + " 首：请编辑背景"); return; }
            if (d.audio == null || d.audio.length == 0) { status.setText("第 " + (i + 1) + " 首：请选择 MP3"); return; }
            List<String> lyrics = wrapLines(d.lyrics.getText());
            if (lyrics.isEmpty()) { status.setText("第 " + (i + 1) + " 首：请填写歌词"); return; }
            String title = d.title.getText().trim();
            if (title.isEmpty()) title = "歌曲" + (i + 1);
            items.add(new TcFileGenerator.SongItem(title, d.artist.getText().trim(),
                    lyrics, stripHeader(d.coverBlock), stripHeader(d.frontBlock), d.audio));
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

    // ------------------------------------------------------------------ 工具
    private static HBox labeled(String label, javafx.scene.control.Control node, double width) {
        node.setPrefWidth(width);
        HBox box = new HBox(6, new Label(label), node);
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }

    private File pickFile(String title, String[] exts) {
        FileChooser fc = new FileChooser();
        fc.setTitle(title);
        List<String> filters = new ArrayList<String>();
        for (String e : exts) filters.add(e);
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("支持的文件", filters.toArray(new String[0])));
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("所有文件", "*.*"));
        return fc.showOpenDialog(owner);
    }

    private static byte[] readQuiet(File f) {
        try {
            return f != null && f.isFile() ? Files.readAllBytes(f.toPath()) : null;
        } catch (Exception e) {
            return null;
        }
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
        a.initOwner(owner);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg);
        a.showAndWait();
    }

    private void alert(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.ERROR);
        a.initOwner(owner);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg == null ? "" : msg);
        a.showAndWait();
    }

    private static final class HdDraft {
        TextField word, phonetic, meaning;
        TextArea example;
        Button imageBtn, audioBtn, exAudioBtn;
        Label info;
        VBox row;
        File imageFile, audioFile, exAudioFile;
    }

    private static final class SongDraft {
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
