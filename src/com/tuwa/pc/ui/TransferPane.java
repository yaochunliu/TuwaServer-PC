package com.tuwa.pc.ui;

import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.Prefs;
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
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.StringConverter;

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
 * 「传电子书」标签页 —— 一站式把本地 .hd/.tc/.bin 文件导入书库并推送到学习机。
 *
 * 相比旧版"导入 .hd"+"推送"两步操作，这里把复制、入库、分配 pushId、分类、
 * 推送通知、进度反馈串成一条完整流程，并支持重复文件覆盖更新。
 */
public class TransferPane {

    private final Stage stage;
    private final File booksDir;
    private final Consumer<String> mainLog;
    private final Runnable refreshBooks;

    private final ObservableList<TransferRow> rows = FXCollections.observableArrayList();
    private final TableView<TransferRow> table = new TableView<>();
    private final ComboBox<String> deviceCombo = new ComboBox<>();
    private final ComboBox<Book.Category> categoryCombo = new ComboBox<>();
    private final CheckBox pushChk = new CheckBox("导入后推送到学习机");
    private final ProgressBar progress = new ProgressBar(0);
    private final Label progressLabel = new Label("");
    private final TextArea logArea = new TextArea();

    private final Button addBtn = new Button("选择电子书文件…");
    private final Button removeBtn = new Button("移除选中");
    private final Button clearBtn = new Button("清空列表");
    private final Button refreshDevBtn = new Button("刷新设备");
    private final Button startBtn = new Button("开始传书");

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

        // 文件列表
        table.setItems(rows);
        table.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        TableColumn<TransferRow, String> cName = new TableColumn<>("文件");
        cName.setCellValueFactory(new PropertyValueFactory<>("name"));
        cName.setPrefWidth(300);
        TableColumn<TransferRow, String> cSize = new TableColumn<>("大小");
        cSize.setCellValueFactory(new PropertyValueFactory<>("size"));
        cSize.setPrefWidth(90);
        TableColumn<TransferRow, String> cStatus = new TableColumn<>("状态");
        cStatus.setCellValueFactory(new PropertyValueFactory<>("status"));
        cStatus.setPrefWidth(100);
        TableColumn<TransferRow, String> cNote = new TableColumn<>("说明");
        cNote.setCellValueFactory(new PropertyValueFactory<>("note"));
        cNote.setPrefWidth(280);
        table.getColumns().addAll(cName, cSize, cStatus, cNote);
        table.setPrefHeight(220);
        VBox.setVgrow(table, Priority.ALWAYS);

        HBox fileBar = new HBox(8);
        addBtn.setOnAction(e -> chooseFiles());
        removeBtn.setOnAction(e -> rows.removeAll(table.getSelectionModel().getSelectedItems()));
        clearBtn.setOnAction(e -> rows.clear());
        fileBar.getChildren().addAll(addBtn, removeBtn, clearBtn);

        // 设备 / 分类
        deviceCombo.setEditable(true);
        deviceCombo.setPrefWidth(260);
        categoryCombo.setItems(FXCollections.observableArrayList(Book.CATEGORIES));
        categoryCombo.setValue(findCategory(6));
        categoryCombo.setConverter(new StringConverter<Book.Category>() {
            @Override
            public String toString(Book.Category c) {
                return c == null ? "" : c.name;
            }

            @Override
            public Book.Category fromString(String s) {
                return null;
            }
        });
        refreshDevBtn.setOnAction(e -> refreshDevices());

        HBox targetBar = new HBox(8);
        targetBar.getChildren().addAll(
                new Label("目标设备 SN:"), deviceCombo, refreshDevBtn,
                new Label("归类:"), categoryCombo, pushChk);

        // 开始按钮 / 进度
        startBtn.setStyle("-fx-base: #1976D2; -fx-text-fill: white; -fx-font-weight: bold;");
        startBtn.setOnAction(e -> startTransfer());
        progress.setPrefWidth(260);
        HBox progressBar = new HBox(8);
        progressBar.getChildren().addAll(startBtn, progress, progressLabel);

        logArea.setEditable(false);
        logArea.setStyle("-fx-font-family: monospace; -fx-font-size: 12px;");
        logArea.setPrefHeight(110);

        Label tip = new Label("说明：选择 .hd / .tc / .bin 文件后点「开始传书」，会自动复制到 book/v1/、写入书库、"
                + "分配 pushId，并按所选设备推送通知。重复文件会覆盖更新，不会重复入库。\n"
                + "目标设备 SN 可直接输入；学习机连过一次服务后点「刷新设备」即可从列表选择。\n"
                + "书籍目录: " + booksDir.getAbsolutePath());
        tip.setStyle("-fx-text-fill: #666;");
        tip.setWrapText(true);

        box.getChildren().addAll(table, fileBar, targetBar, progressBar, logArea, tip);
        return box;
    }

    private static Book.Category findCategory(int cId) {
        for (Book.Category c : Book.CATEGORIES) {
            if (c.cId == cId) return c;
        }
        return Book.CATEGORIES.get(0);
    }

    private void chooseFiles() {
        FileChooser fc = new FileChooser();
        fc.setTitle("选择要传给学习机的电子书");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter(
                "途蛙电子书 (.hd/.tc/.bin)", "*.hd", "*.tc", "*.bin"));
        List<File> files = fc.showOpenMultipleDialog(stage);
        if (files == null || files.isEmpty()) return;
        for (File f : files) {
            boolean exists = false;
            for (TransferRow r : rows) {
                if (r.file.getAbsolutePath().equals(f.getAbsolutePath())) { exists = true; break; }
            }
            if (!exists) rows.add(new TransferRow(f));
        }
        appendLog("已选择 " + rows.size() + " 个文件");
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
        final int cId = categoryCombo.getValue() == null ? 6 : categoryCombo.getValue().cId;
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
                    Book b = importBook(row.file, cId);
                    String note = "pushId=" + b.pushId + " bookId=" + b.bookId;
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

    /** 复制文件到书库、写库并返回 Book；重复文件名覆盖更新。 */
    private Book importBook(File src, int cId) throws Exception {
        if (!src.isFile()) throw new Exception("源文件不存在");
        String ext = extension(src.getName());
        if (!"hd".equalsIgnoreCase(ext) && !"tc".equalsIgnoreCase(ext) && !"bin".equalsIgnoreCase(ext)) {
            throw new Exception("不支持的格式: ." + ext);
        }
        File dest = new File(booksDir, "book/v1/" + src.getName());
        Files.createDirectories(dest.getParentFile().toPath());
        Files.copy(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);

        Database db = Database.get();
        Book exist = db.getBookByFileName(dest.getName());
        Book b = new Book();
        b.name = stripExtension(src.getName());
        b.fileName = dest.getName();
        b.filePath = dest.getAbsolutePath();
        b.fileSize = dest.length();
        b.fileExt = ext.toLowerCase();
        b.bookId = parseBookId(src.getName());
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
        private final StringProperty status = new SimpleStringProperty("待传输");
        private final StringProperty note = new SimpleStringProperty("");

        TransferRow(File file) {
            this.file = file;
        }

        public String getName() { return file.getName(); }
        public String getSize() { return formatSize(file.length()); }
        public String getStatus() { return status.get(); }
        public void setStatus(String s) { status.set(s); }
        public StringProperty statusProperty() { return status; }
        public String getNote() { return note.get(); }
        public void setNote(String s) { note.set(s); }
        public StringProperty noteProperty() { return note; }
    }
}
