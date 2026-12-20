package com.tuwa.pc.ui;

import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.Prefs;
import com.tuwa.pc.data.ResourceTypeDetector;
import com.tuwa.pc.data.TxtToHdConverter;
import com.tuwa.pc.model.Book;
import javafx.application.Platform;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.cell.ComboBoxTableCell;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 「传资源」标签页 —— 一站式把本地 .hd/.tc/.bin 文件导入书库并推送到学习机。
 *
 * 相比旧版"导入 .hd"+"推送"两步操作，这里把复制、入库、分配 pushId、分类、
 * 推送通知、进度反馈串成一条完整流程，并支持重复文件覆盖更新。
 * .hd 资源默认按内部内容自动识别类型（单词 / 句子 / 诗文），也可在表格中
 * 为每个文件单独指定资源类型。
 */
public class TransferPane {

    private final Stage stage;
    private final File booksDir;
    private final Consumer<String> mainLog;
    private final Runnable refreshBooks;

    private final ObservableList<TransferRow> rows = FXCollections.observableArrayList();
    private final ObservableList<String> typeOptions =
            FXCollections.observableArrayList(ResourceTypeDetector.choices());
    private final TableView<TransferRow> table = new TableView<>();
    private final ComboBox<String> deviceCombo = new ComboBox<>();
    private final ComboBox<String> categoryCombo = new ComboBox<>();
    private final CheckBox pushChk = new CheckBox("导入后推送到学习机");
    private final ProgressBar progress = new ProgressBar(0);
    private final Label progressLabel = new Label("");
    private final TextArea logArea = new TextArea();

    private final Button addBtn = new Button("选择资源文件…");
    private final Button removeBtn = new Button("移除选中");
    private final Button clearBtn = new Button("清空列表");
    private final Button refreshDevBtn = new Button("刷新设备");
    private final Button startBtn = new Button("导入并传新资源");
    private final HBox toolbar = new HBox(8);

    private static final Pattern DIGITS = Pattern.compile("(\\d+)");

    public TransferPane(Stage stage, File booksDir, Consumer<String> mainLog, Runnable refreshBooks) {
        this.stage = stage;
        this.booksDir = booksDir;
        this.mainLog = mainLog;
        this.refreshBooks = refreshBooks;
        refreshDevices();
    }

    public Node getNode() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        // 文件列表（资源类型可直接点击单元格修改）
        table.setItems(rows);
        table.setEditable(true);
        table.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        TableColumn<TransferRow, String> cName = new TableColumn<>("文件");
        cName.setCellValueFactory(new PropertyValueFactory<>("name"));
        cName.setPrefWidth(260);
        TableColumn<TransferRow, String> cSize = new TableColumn<>("大小");
        cSize.setCellValueFactory(new PropertyValueFactory<>("size"));
        cSize.setPrefWidth(80);
        TableColumn<TransferRow, String> cType = new TableColumn<>("资源类型");
        cType.setCellValueFactory(new PropertyValueFactory<>("type"));
        cType.setCellFactory(ComboBoxTableCell.forTableColumn(typeOptions));
        cType.setOnEditCommit(e -> {
            TransferRow row = e.getRowValue();
            if (row != null && e.getNewValue() != null) row.setType(e.getNewValue());
        });
        cType.setPrefWidth(120);
        TableColumn<TransferRow, String> cStatus = new TableColumn<>("状态");
        cStatus.setCellValueFactory(new PropertyValueFactory<>("status"));
        cStatus.setPrefWidth(90);
        TableColumn<TransferRow, String> cNote = new TableColumn<>("说明");
        cNote.setCellValueFactory(new PropertyValueFactory<>("note"));
        cNote.setPrefWidth(300);
        table.getColumns().addAll(cName, cSize, cType, cStatus, cNote);
        table.setPrefHeight(220);
        VBox.setVgrow(table, Priority.ALWAYS);

        // 设备 / 默认资源类型
        deviceCombo.setEditable(true);
        deviceCombo.setPrefWidth(230);
        categoryCombo.setItems(typeOptions);
        categoryCombo.setValue(ResourceTypeDetector.AUTO);
        categoryCombo.setPrefWidth(120);
        refreshDevBtn.setOnAction(e -> refreshDevices());

        HBox targetBar = new HBox(8);
        targetBar.getChildren().addAll(
                new Label("目标设备 SN:"), deviceCombo, refreshDevBtn,
                new Label("默认资源类型:"), categoryCombo, pushChk);

        // 开始按钮 / 进度
        startBtn.setStyle("-fx-base: #1976D2; -fx-text-fill: white; -fx-font-weight: bold;");
        startBtn.setOnAction(e -> startTransfer());
        progress.setPrefWidth(260);
        HBox progressBar = new HBox(8);
        progressBar.getChildren().addAll(startBtn, progress, progressLabel);

        logArea.setEditable(false);
        logArea.setStyle("-fx-font-family: monospace; -fx-font-size: 12px;");
        logArea.setPrefHeight(110);

        Label tip = new Label("说明：点上方「选择资源文件…」添加 .txt / .hd / .tc / .bin，再点「导入并传新资源」，"
                + "会自动转换/复制到 book/v1/、写入书库、分配 pushId，并按所选设备推送通知。重复文件会覆盖更新，不会重复入库。\n"
                + "txt 电子书会按官方格式转成 UTF-8 纯文本 .hd 并默认归为“电子书”；.hd 默认“自动识别”内部单词/句子/诗文，"
                + "可在表格的“资源类型”列逐项修改，或在上方选择本批默认类型。\n"
                + "目标设备 SN 可直接输入；学习机连过一次服务后点「刷新设备」即可从列表选择。"
                + "书库中的书用上方「推送选中书籍 / 一键推送全部」推送，共用同一目标设备 SN。\n"
                + "书籍目录: " + booksDir.getAbsolutePath());
        tip.setStyle("-fx-text-fill: #666;");
        tip.setWrapText(true);

        box.getChildren().addAll(table, targetBar, progressBar, logArea, tip);
        return box;
    }

    /** 导入队列的操作按钮，由书目管理页统一放在工具栏，避免上下重复。 */
    public Node getToolbar() {
        if (toolbar.getChildren().isEmpty()) {
            addBtn.setOnAction(e -> chooseFiles());
            removeBtn.setOnAction(e -> rows.removeAll(table.getSelectionModel().getSelectedItems()));
            clearBtn.setOnAction(e -> rows.clear());
            toolbar.getChildren().addAll(addBtn, removeBtn, clearBtn);
        }
        return toolbar;
    }

    /** 供书目管理页的推送按钮共用同一目标设备 SN。 */
    public String getDeviceSn() {
        return trim(deviceCombo.getValue());
    }

    public void refreshDevicesPublic() {
        refreshDevices();
    }

    public void startTransferPublic() {
        startTransfer();
    }

    private String defaultType() {
        String v = trim(categoryCombo.getValue());
        return v.isEmpty() ? ResourceTypeDetector.AUTO : v;
    }

    private void chooseFiles() {
        FileChooser fc = new FileChooser();
        fc.setTitle("选择要传给学习机的资源文件");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "途蛙资源 (.txt/.hd/.tc/.bin)", "*.txt", "*.hd", "*.tc", "*.bin"));
        List<File> files = fc.showOpenMultipleDialog(stage);
        if (files == null || files.isEmpty()) return;
        String def = defaultType();
        for (File f : files) {
            boolean exists = false;
            for (TransferRow r : rows) {
                if (r.file.getAbsolutePath().equals(f.getAbsolutePath())) { exists = true; break; }
            }
            if (!exists) {
                TransferRow row = new TransferRow(f);
                // txt 会先转换成 .hd，按电子书归类；避免自动识别把章节判成古诗文。
                row.setType("txt".equalsIgnoreCase(extension(f.getName())) ? "电子书" : def);
                rows.add(row);
            }
        }
        appendLog("已选择 " + rows.size() + " 个资源文件，默认类型：" + def);
    }

    private void refreshDevices() {
        List<String> sns = new ArrayList<>();
        Database db = Database.get();
        if (db != null) {
            for (String sn : db.getAllDeviceSns()) {
                if (sn != null && !sn.trim().isEmpty() && !sns.contains(sn)) sns.add(sn);
            }
        }
        String saved = Prefs.get().getDeviceSn();
        if (saved != null && !saved.trim().isEmpty() && !sns.contains(saved)) sns.add(saved);
        String current = deviceCombo.getValue();
        deviceCombo.setItems(FXCollections.observableArrayList(sns));
        if (current != null && sns.contains(current)) deviceCombo.setValue(current);
        else if (!sns.isEmpty()) deviceCombo.setValue(sns.get(0));
    }

    private void startTransfer() {
        if (rows.isEmpty()) {
            warn("请先选择电子书文件");
            return;
        }
        final String sn = pushChk.isSelected() ? trim(deviceCombo.getValue()) : "";
        if (pushChk.isSelected() && sn.isEmpty()) {
            warn("请填写或选择目标设备 SN（也可取消勾选“导入后推送到学习机”）");
            return;
        }
        final boolean doPush = pushChk.isSelected();
        final List<TransferRow> snapshot = new ArrayList<>(rows);

        setBusy(true);
        progress.setProgress(0);
        Thread t = new Thread(() -> {
            int ok = 0, fail = 0;
            for (int i = 0; i < snapshot.size(); i++) {
                TransferRow row = snapshot.get(i);
                final int index = i + 1;
                Platform.runLater(() -> {
                    row.setStatus("导入中");
                    row.setNote("复制到 book/v1/ 并写入书库");
                    progressLabel.setText(index + " / " + snapshot.size());
                });
                try {
                    int cId = ResourceTypeDetector.resolveCategoryId(row.getType(), row.file);
                    String catName = ResourceTypeDetector.categoryName(cId);
                    if (ResourceTypeDetector.AUTO.equals(row.getType())) {
                        final String detected = catName;
                        Platform.runLater(() -> row.setNote("自动识别：" + detected));
                    }
                    boolean isTxt = "txt".equalsIgnoreCase(extension(row.file.getName()));
                    if (isTxt) {
                        Platform.runLater(() -> row.setNote("txt 转换为 .hd 中"));
                    }
                    Book b = importBook(row.file, cId);
                    String note = "pushId=" + b.pushId + " bookId=" + b.bookId + " 归类=" + catName
                            + (isTxt ? " txt→hd" : "");
                    if (doPush) {
                        Platform.runLater(() -> row.setNote("推送中"));
                        Database db = Database.get();
                        db.markPushed(sn, b.bookId, b.pushId);
                        db.addNotification("新书推送",
                                "《" + b.name + "》已推送到学习机，可在待下载列表中查看。",
                                1, sn, b.pushId);
                        note += " → 已推送 " + sn;
                    }
                    final String fNote = note;
                    Platform.runLater(() -> {
                        row.setStatus("完成");
                        row.setNote(fNote);
                    });
                    appendLog("传书完成: " + row.file.getName() + " " + note);
                    ok++;
                } catch (Exception ex) {
                    final String err = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                    Platform.runLater(() -> {
                        row.setStatus("失败");
                        row.setNote(err);
                    });
                    appendLog("传书失败: " + row.file.getName() + " - " + err);
                    fail++;
                }
                final double pct = index * 1.0 / snapshot.size();
                Platform.runLater(() -> progress.setProgress(pct));
            }
            final int o = ok, f = fail;
            Platform.runLater(() -> {
                setBusy(false);
                progressLabel.setText("");
                refreshBooks.run();
            });
            appendLog("=== 传书结束：成功 " + o + "，失败 " + f + " ===");
        }, "tuwa-transfer-book");
        t.setDaemon(true);
        t.start();
    }

    /** 复制/转换文件到书库、写库并返回 Book；重复文件名覆盖更新。 */
    private Book importBook(File src, int cId) throws Exception {
        if (!src.isFile()) throw new Exception("源文件不存在");
        String srcExt = extension(src.getName());
        File dest;
        int generatedBookId = -1;
        String ext;

        // 【v2.14.3】文件名统一用官方惯例「bookId_时间戳.ext」，不能直接用原始文件名。
        // 原始名可能含空格/中文（如「使用说明 - 副本.hd」），学习机解析下载 URL 时
        // 会被空格截断，只取到「使用说明」，导致下载 404。
        // 书名保留在数据库 name 字段里，设备列表显示的仍是原始名。
        long ts = System.currentTimeMillis();
        int bookId = (int) (ts % 90000) + 10000;

        if ("txt".equalsIgnoreCase(srcExt)) {
            ext = "hd";
            dest = new File(booksDir, "book/v1/" + bookId + "_" + ts + ".hd");
            Files.createDirectories(dest.getParentFile().toPath());
            generatedBookId = TxtToHdConverter.convert(src, dest);
        } else if ("hd".equalsIgnoreCase(srcExt) || "tc".equalsIgnoreCase(srcExt)
                || "bin".equalsIgnoreCase(srcExt)) {
            ext = srcExt.toLowerCase();
            dest = new File(booksDir, "book/v1/" + bookId + "_" + ts + "." + ext);
            Files.createDirectories(dest.getParentFile().toPath());
            Files.copy(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } else {
            throw new Exception("不支持的格式: ." + srcExt);
        }

        Database db = Database.get();
        // 同一本书（按原始文件名+书名）重复导入时覆盖更新，保留原 pushId
        Book exist = db.getBookByFileName(dest.getName());
        if (exist == null) exist = db.getBookByName(stripExtension(src.getName()));
        Book b = new Book();
        b.name = stripExtension(src.getName());
        b.fileName = dest.getName();
        b.filePath = dest.getAbsolutePath();
        b.fileSize = dest.length();
        b.fileExt = ext;
        b.bookId = generatedBookId > 0 ? generatedBookId : bookId;
        b.pushId = exist != null && exist.pushId > 0 ? exist.pushId : db.nextPushId();
        b.categoryId = cId;
        b.category = Book.categoryIdToName(cId);
        b.l1CategoryId = cId;
        b.l1CategoryName = b.category;
        b.count = 1;
        b.md5 = md5Hex(dest);
        b.isDownloaded = true;
        b.updateTime = System.currentTimeMillis() / 1000;
        b.timestamp = System.currentTimeMillis();

        if (exist != null) {
            b.id = exist.id;
            db.updateBook(b);
        } else {
            db.insertBook(b);
        }
        return b;
    }

    private static int parseBookId(String fileName) {
        Matcher m = DIGITS.matcher(fileName);
        if (m.find()) {
            try {
                int id = Integer.parseInt(m.group(1));
                if (id > 0) return id;
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.abs(fileName.hashCode()) % 90000 + 1000;
    }

    private static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(dot + 1) : "hd";
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String md5Hex(File f) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(Files.readAllBytes(f.toPath()));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String formatSize(long size) {
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
        return String.format("%.1f MB", size / (1024.0 * 1024.0));
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private void setBusy(boolean busy) {
        addBtn.setDisable(busy);
        removeBtn.setDisable(busy);
        clearBtn.setDisable(busy);
        categoryCombo.setDisable(busy);
        refreshDevBtn.setDisable(busy);
        startBtn.setDisable(busy);
    }

    private void appendLog(String msg) {
        String time = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
        String line = "[" + time + "] " + msg + "\n";
        Platform.runLater(() -> logArea.appendText(line));
        mainLog.accept(msg);
    }

    private void warn(String msg) {
        Alert a = new Alert(Alert.AlertType.WARNING, msg, javafx.scene.control.ButtonType.OK);
        a.setTitle("提示");
        a.setHeaderText(null);
        a.showAndWait();
    }

    /** 表格行。 */
    public static class TransferRow {
        private final File file;
        private final StringProperty type = new SimpleStringProperty(ResourceTypeDetector.AUTO);
        private final StringProperty status = new SimpleStringProperty("待传输");
        private final StringProperty note = new SimpleStringProperty("");

        TransferRow(File file) {
            this.file = file;
        }

        public String getName() { return file.getName(); }
        public String getSize() { return formatSize(file.length()); }
        public String getType() { return type.get(); }
        public void setType(String s) { type.set(s == null ? ResourceTypeDetector.AUTO : s); }
        public StringProperty typeProperty() { return type; }
        public String getStatus() { return status.get(); }
        public void setStatus(String s) { status.set(s); }
        public StringProperty statusProperty() { return status; }
        public String getNote() { return note.get(); }
        public void setNote(String s) { note.set(s); }
        public StringProperty noteProperty() { return note; }
    }
}
