package com.tuwa.pc.ui;

import com.tuwa.pc.cloud.TuwaApiClient;
import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.Prefs;
import com.tuwa.pc.data.ResourcePack;
import com.tuwa.pc.model.Book;
import javafx.stage.FileChooser;
import javafx.stage.Window;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.function.Consumer;

/**
 * 「云端同步」标签页 —— 短信登录官方账号，拉取云端资源目录，
 * 按官方文件名下载到 books/book/v1/，让学习机能直接请求到。
 */
public class CloudSyncPane {

    /** 【v2.2】云同步后台任务统一用 daemon 线程：下载/扫描途中关闭窗口时不拖住 JVM 退出。 */
    private static Thread startDaemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private final File booksDir;
    private final Consumer<String> mainLog;
    private final Runnable refreshBooks;
    private final TuwaApiClient api;

    private final TextField phoneField = new TextField();
    private final TextField codeField = new TextField();
    private final TextField ridField = new TextField();
    private final Button sendCodeBtn = new Button("发送验证码");
    private final Button loginBtn = new Button("登录");
    private final Button fetchRidBtn = new Button("获取我的设备 rid");
    private final Button fetchListBtn = new Button("扫描全部资源");
    private final Button syncAllBtn = new Button("一键同步全部");
    private final Button syncSelBtn = new Button("同步选中");
    private final Button exportBtn = new Button("导出资源包");
    private final Button importBtn = new Button("导入资源包");
    private final CheckBox pushAfterChk = new CheckBox("下载后推送到设备");
    private final ComboBox<String> deviceCombo = new ComboBox<>();
    private final Button refreshDeviceBtn = new Button("刷新设备");
    private final Label loginStatus = new Label("未登录");
    private final Label progressLabel = new Label("");
    private final TextArea statusArea = new TextArea();

    private final ObservableList<BookRow> rows = FXCollections.observableArrayList();
    private final TableView<BookRow> bookTable = new TableView<>();

    public CloudSyncPane(File booksDir, Consumer<String> mainLog, Runnable refreshBooks) {
        this.booksDir = booksDir;
        this.mainLog = mainLog;
        this.refreshBooks = refreshBooks;
        this.api = new TuwaApiClient(s -> { appendStatus(s); mainLog.accept(s); });

        // 恢复上次登录的 token
        Prefs p = Prefs.get();
        String savedToken = p.getString("cloudToken", "");
        if (!savedToken.isEmpty()) {
            api.setToken(savedToken);
            loginStatus.setText("已登录（token 已保存）");
            phoneField.setText(p.getString("cloudPhone", ""));
            String rid = p.getString("cloudRid", "");
            if (!rid.isEmpty()) ridField.setText(rid);
        }
        refreshDevices();
    }

    public Node getNode() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        // 登录区
        HBox loginBar = new HBox(8);
        phoneField.setPromptText("手机号");
        phoneField.setPrefWidth(150);
        codeField.setPromptText("短信验证码");
        codeField.setPrefWidth(110);
        sendCodeBtn.setOnAction(e -> onSendCode());
        loginBtn.setOnAction(e -> onLogin());
        loginBar.getChildren().addAll(new Label("手机号"), phoneField, sendCodeBtn,
                new Label("验证码"), codeField, loginBtn, loginStatus);

        // rid 区
        HBox ridBar = new HBox(8);
        ridField.setPromptText("设备 rid（数字）");
        ridField.setPrefWidth(160);
        fetchRidBtn.setOnAction(e -> onFetchRids());
        fetchListBtn.setOnAction(e -> onFetchList());
        ridBar.getChildren().addAll(ridField, fetchRidBtn, fetchListBtn);

        // 书籍表格
        bookTable.setItems(rows);
        bookTable.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        TableColumn<BookRow, String> cName = new TableColumn<>("书名");
        cName.setCellValueFactory(new PropertyValueFactory<>("name"));
        cName.setPrefWidth(200);
        TableColumn<BookRow, String> cCat = new TableColumn<>("层级路径");
        cCat.setCellValueFactory(new PropertyValueFactory<>("cat"));
        cCat.setPrefWidth(220);
        TableColumn<BookRow, String> cSize = new TableColumn<>("大小");
        cSize.setCellValueFactory(new PropertyValueFactory<>("size"));
        cSize.setPrefWidth(90);
        TableColumn<BookRow, String> cFile = new TableColumn<>("云端文件名");
        cFile.setCellValueFactory(new PropertyValueFactory<>("file"));
        cFile.setPrefWidth(220);
        TableColumn<BookRow, String> cStatus = new TableColumn<>("本地状态");
        cStatus.setCellValueFactory(new PropertyValueFactory<>("local"));
        cStatus.setPrefWidth(90);
        bookTable.getColumns().addAll(cName, cCat, cSize, cFile, cStatus);
        bookTable.setPrefHeight(260);
        VBox.setVgrow(bookTable, Priority.ALWAYS);

        // 同步按钮
        HBox syncBar = new HBox(8);
        syncAllBtn.setOnAction(e -> onSync(false));
        syncSelBtn.setOnAction(e -> onSync(true));
        syncBar.getChildren().addAll(syncAllBtn, syncSelBtn, progressLabel);

        // 【v2.11】下载后直接推送到学习机：把"云端下载"和"传书"串成一步
        deviceCombo.setEditable(true);
        deviceCombo.setPrefWidth(220);
        refreshDeviceBtn.setOnAction(e -> refreshDevices());
        HBox pushBar = new HBox(8);
        pushBar.getChildren().addAll(pushAfterChk, new Label("目标设备 SN:"),
                deviceCombo, refreshDeviceBtn);

        // 【v2.3】资源包导出/导入：服务器关闭后可打包分享/接收本地资源
        HBox packBar = new HBox(8);
        exportBtn.setOnAction(e -> onExport());
        importBtn.setOnAction(e -> onImport());
        Label packTip = new Label("离线分享：导出全部已下载资源为一个 zip，或直接导入别人分享的资源包");
        packTip.setStyle("-fx-text-fill: #888; -fx-font-size: 12px;");
        packBar.getChildren().addAll(exportBtn, importBtn, packTip);

        // 状态区
        statusArea.setEditable(false);
        statusArea.setStyle("-fx-font-family: monospace; -fx-font-size: 12px;");
        statusArea.setPrefHeight(120);

        Label tip = new Label("说明：登录官方账号后拉取资源目录，下载的文件按官方文件名存入 book/v1/，\n"
                + "学习机请求的 /book/v1/{官方文件名} 即可命中。token 仅保存在本机 config.json。");
        tip.setStyle("-fx-text-fill: #666;");

        box.getChildren().addAll(loginBar, ridBar, bookTable, syncBar, pushBar, packBar, statusArea, tip);
        return box;
    }

    // ------------------------------------------------------------------
    // 按钮动作
    // ------------------------------------------------------------------

    private void onSendCode() {
        String phone = phoneField.getText().trim();
        if (phone.isEmpty()) { warn("请输入手机号"); return; }
        setBusy(sendCodeBtn, true);
        startDaemon(() -> {
            boolean ok = api.sendSms(phone);
            Platform.runLater(() -> {
                setBusy(sendCodeBtn, false);
                if (ok) appendStatus("验证码已发送到 " + phone);
                else appendStatus("发送失败: " + api.getLastError() + "\n响应: " + api.getLastResponse());
            });
        }, "tuwa-cloud-sms");
    }

    private void onLogin() {
        String phone = phoneField.getText().trim();
        String code = codeField.getText().trim();
        if (phone.isEmpty() || code.isEmpty()) { warn("请填写手机号和验证码"); return; }
        setBusy(loginBtn, true);
        startDaemon(() -> {
            boolean ok = api.login(phone, code);
            Platform.runLater(() -> {
                setBusy(loginBtn, false);
                if (ok) {
                    Prefs p = Prefs.get();
                    p.put("cloudToken", api.getToken());
                    p.put("cloudPhone", phone);
                    p.save();
                    loginStatus.setText("已登录 userId=" + api.getUserId());
                    appendStatus("登录成功，正在获取设备 rid…");
                    onFetchRids();
                } else {
                    loginStatus.setText("登录失败");
                    appendStatus("登录失败: " + api.getLastError() + "\n响应: " + api.getLastResponse());
                }
            });
        }, "tuwa-cloud-login");
    }

    private void onFetchRids() {
        if (!api.isLoggedIn()) { warn("请先登录"); return; }
        setBusy(fetchRidBtn, true);
        startDaemon(() -> {
            StringBuilder sb = new StringBuilder("=== 我的设备 ===\n");
            String firstRid = "";
            try {
                List<TuwaApiClient.Baby> babies = api.getBabyList();
                for (TuwaApiClient.Baby baby : babies) {
                    sb.append("孩子: ").append(baby.name).append(" (id=").append(baby.id).append(")\n");
                    List<TuwaApiClient.Product> products = api.getProducts(baby.id);
                    for (TuwaApiClient.Product pr : products) {
                        sb.append("  设备: ").append(pr.name).append(" sn=").append(pr.sn)
                          .append(" rid=").append(pr.rid).append("\n");
                        if (firstRid.isEmpty() && pr.rid > 0) firstRid = String.valueOf(pr.rid);
                    }
                }
                if (babies.isEmpty()) sb.append("未找到孩子账号。错误: ").append(api.getLastError()).append("\n")
                        .append("响应: ").append(api.getLastResponse());
            } catch (Exception ex) {
                sb.append("获取设备异常: ").append(ex.getMessage()).append("\n");
            }
            final String rid = firstRid;
            Platform.runLater(() -> {
                setBusy(fetchRidBtn, false);
                appendStatus(sb.toString());
                if (!rid.isEmpty()) {
                    ridField.setText(rid);
                    Prefs.get().put("cloudRid", rid);
                    Prefs.get().save();
                    appendStatus("已自动填入 rid=" + rid + "，点「拉取资源目录」继续");
                }
            });
        }, "tuwa-cloud-rid");
    }

    private void onFetchList() {
        if (!api.isLoggedIn()) { warn("请先登录"); return; }
        int rid;
        try {
            rid = Integer.parseInt(ridField.getText().trim());
        } catch (Exception ex) {
            warn("请输入正确的 rid 数字");
            return;
        }
        setBusy(fetchListBtn, true);
        progressLabel.setText("正在扫描全部资源…");
        startDaemon(() -> {
            // 递归扫描：功能分类 → 学段 → 出版社组 → 子出版社 → 书
            List<ScannedBook> scanned = scanAllBooks(rid);
            Platform.runLater(() -> {
                setBusy(fetchListBtn, false);
                progressLabel.setText("");
                rows.clear();
                for (ScannedBook sb : scanned) {
                    rows.add(new BookRow(sb.book, sb.path));
                }
                Prefs.get().put("cloudRid", String.valueOf(rid));
                Prefs.get().save();
                if (scanned.isEmpty()) {
                    appendStatus("未扫描到任何资源。请检查 rid 是否正确、token 是否有效。");
                } else {
                    appendStatus("=== 扫描完成：共 " + scanned.size()
                            + " 个不重复资源。选中后点「同步选中」或「一键同步全部」===");
                }
            });
        }, "tuwa-cloud-list");
    }

    /** 递归扫描全部资源，返回带层级路径的书（按文件名去重）。 */
    private List<ScannedBook> scanAllBooks(int rid) {
        List<ScannedBook> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();

        List<TuwaApiClient.Category> funcCats = api.getCategories(rid);
        // category 接口不返回电子书专区，按原版逻辑补一个 id=6
        boolean hasEbook = false;
        for (TuwaApiClient.Category c : funcCats) if (c.id == 6) { hasEbook = true; break; }
        if (!hasEbook) funcCats.add(new TuwaApiClient.Category(6, "电子书", "", ""));
        appendStatus("L1: " + funcCats.size() + " 个功能分类");
        for (TuwaApiClient.Category fc : funcCats) {
            if (fc.id == 6) {
                // 电子书专区：分页拉取
                appendStatus("L2: 「" + fc.name + "」电子书专区");
                for (int page = 1; page <= 20; page++) {
                    List<TuwaApiClient.CloudBook> ebooks = api.getCustomEbookList(page);
                    if (ebooks.isEmpty()) break;
                    appendStatus("   电子书第 " + page + " 页: " + ebooks.size() + " 本");
                    for (TuwaApiClient.CloudBook b : ebooks) {
                        b.categoryId = 6;
                        addBook(result, seen, b, fc.name);
                    }
                }
                continue;
            }
            List<TuwaApiClient.Category> stages = api.getStages(rid, fc.id);
            if (stages.isEmpty()) {
                // 无学段：直接按功能分类取书
                appendStatus("L2: 「" + fc.name + "」无学段，直接取书");
                for (TuwaApiClient.CloudBook b : api.getBooks(rid, fc.id)) {
                    addBook(result, seen, b, fc.name);
                }
                continue;
            }
            for (TuwaApiClient.Category stage : stages) {
                appendStatus("L3: 「" + fc.name + "/" + stage.name + "」获取出版社…");
                List<TuwaApiClient.PressGroup> groups = api.getPressGroups(rid, stage.id);
                for (TuwaApiClient.PressGroup g : groups) {
                    String basePath = fc.name + "/" + stage.name + "/" + g.name;
                    // 组直属书籍
                    for (TuwaApiClient.CloudBook b : g.books) {
                        addBook(result, seen, b, basePath);
                    }
                    // 子出版社：仅当组没有直属书籍时才展开（对齐原版，避免重复）
                    if (g.books.isEmpty()) {
                        for (TuwaApiClient.Category sp : g.subPresses) {
                            String spPath = basePath + "/" + sp.name;
                            for (TuwaApiClient.CloudBook b : api.getBooks(rid, sp.id)) {
                                addBook(result, seen, b, spPath);
                            }
                        }
                    }
                }
            }
        }
        return result;
    }

    /** 加入结果（按文件名去重）。 */
    private void addBook(List<ScannedBook> result, java.util.Set<String> seen,
                         TuwaApiClient.CloudBook b, String path) {
        String fn = b.fileName();
        if (fn.isEmpty() || seen.contains(fn)) return;
        // 电子书没有 url 文件名的情况跳过
        seen.add(fn);
        b.path = path;
        result.add(new ScannedBook(b, path));
    }

    /** 扫描结果项。 */
    private static class ScannedBook {
        final TuwaApiClient.CloudBook book;
        final String path;
        ScannedBook(TuwaApiClient.CloudBook book, String path) {
            this.book = book; this.path = path;
        }
    }

    /** 【v2.11】刷新可选的目标设备 SN：已连接设备 + 设置里的默认 SN。 */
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
        String cur = deviceCombo.getValue();
        deviceCombo.setItems(FXCollections.observableArrayList(sns));
        if (cur != null && sns.contains(cur)) deviceCombo.setValue(cur);
        else if (!sns.isEmpty()) deviceCombo.setValue(sns.get(0));
    }

    /** 【v2.11】把刚下载（或已存在）的书推送到指定设备并写通知。 */
    private boolean pushLocalBook(String sn, String fileName, String displayName) {
        if (sn == null || sn.trim().isEmpty()) return false;
        Database db = Database.get();
        if (db == null) return false;
        Book b = db.getBookByFileName(fileName);
        if (b == null || b.bookId <= 0) return false;
        db.markPushed(sn, b.bookId, b.pushId);
        db.addNotification("新书推送",
                "《" + displayName + "》已推送到学习机，可在待下载列表中查看。",
                1, sn, b.pushId);
        return true;
    }

    private void onSync(boolean selectedOnly) {
        if (!api.isLoggedIn()) { warn("请先登录"); return; }
        List<BookRow> target;
        if (selectedOnly) {
            target = new java.util.ArrayList<>(bookTable.getSelectionModel().getSelectedItems());
            if (target.isEmpty()) { warn("请先选中要同步的书"); return; }
        } else {
            target = new java.util.ArrayList<>(rows);
        }
        if (target.isEmpty()) { warn("资源目录为空，请先拉取"); return; }
        String rawSn = deviceCombo.getValue();
        final String pushSn = rawSn == null ? "" : rawSn.trim();
        if (pushAfterChk.isSelected() && pushSn.isEmpty()) {
            warn("请填写或选择目标设备 SN，或取消勾选“下载后推送到设备”");
            return;
        }

        setBusy(syncAllBtn, true);
        setBusy(syncSelBtn, true);
        startDaemon(() -> {
            int okCount = 0, failCount = 0, skipCount = 0, pushCount = 0;
            for (BookRow row : target) {
                TuwaApiClient.CloudBook b = row.book;
                String fn = b.fileName();
                if (fn.isEmpty()) {
                    appendStatus("跳过（无文件名）: " + b.name);
                    failCount++;
                    continue;
                }
                File dest = new File(booksDir, "book/v1/" + fn);
                // 已存在且大小一致 → 跳过下载，仅确保入库
                if (dest.exists() && dest.length() > 0 && (b.size <= 0 || dest.length() == b.size)) {
                    appendStatus("跳过已存在: " + fn);
                    saveBookToDb(b, dest, null);
                    if (pushAfterChk.isSelected() && pushLocalBook(pushSn, fn, b.name)) pushCount++;
                    skipCount++;
                    continue;
                }
                final String curFn = fn;
                progressLabel.setText("下载: " + curFn + " 0%");
                TuwaApiClient.DownloadResult r = api.downloadBook(b.url, dest.getAbsolutePath(),
                        pct -> Platform.runLater(() -> progressLabel.setText("下载: " + curFn + " " + pct + "%")));
                if (r.ok && dest.exists() && dest.length() > 0) {
                    saveBookToDb(b, dest, r);
                    appendStatus("下载完成: " + fn + " (" + formatSize(dest.length()) + ")");
                    if (pushAfterChk.isSelected() && pushLocalBook(pushSn, fn, b.name)) pushCount++;
                    okCount++;
                } else {
                    appendStatus("下载失败: " + fn);
                    dest.delete();
                    failCount++;
                }
            }
            final int o = okCount, f = failCount, s = skipCount, p = pushCount;
            Platform.runLater(() -> {
                setBusy(syncAllBtn, false);
                setBusy(syncSelBtn, false);
                progressLabel.setText("");
                appendStatus("=== 同步完成：成功 " + o + "，跳过 " + s + "，失败 " + f
                        + (pushAfterChk.isSelected() ? "，推送 " + p : "") + " ===");
                for (BookRow row : rows) row.refreshLocal(booksDir);
                bookTable.refresh();
                refreshBooks.run();
            });
        }, "tuwa-cloud-sync");
    }

    /** 把云端书写入本地数据库（对齐原版 saveBookToDb 的核心字段）。 */
    private void saveBookToDb(TuwaApiClient.CloudBook b, File dest, TuwaApiClient.DownloadResult dl) {
        try {
            Database db = Database.get();
            if (db.getBookByFileName(dest.getName()) != null) return; // 已入库

            Book book = new Book();
            String fileName = dest.getName();
            String ext = fileName.contains(".") ? fileName.substring(fileName.lastIndexOf('.') + 1) : "hd";
            // 官方文件名形如 6418_1672994681729.tc：bookId_时间戳.ext
            String[] parts = fileName.replaceAll("\\.[^.]+$", "").split("_");
            int bookId = b.bookId > 0 ? b.bookId : toInt(parts.length > 0 ? parts[0] : "", 0);
            long timestamp = toLong(parts.length > 1 ? parts[1] : "", System.currentTimeMillis());

            book.bookId = bookId;
            book.pushId = b.pushId > 0 ? b.pushId : bookId;
            book.name = b.name.isEmpty() ? ("书籍" + bookId) : b.name;
            book.fileName = fileName;
            book.filePath = dest.getAbsolutePath();
            book.fileSize = dest.length();
            book.fileExt = ext;
            book.categoryId = b.categoryId;
            book.category = Book.categoryIdToName(b.categoryId);
            book.pressId = b.pressId;
            book.press = b.press;
            book.planId = b.planId;
            book.totalTime = b.totalTime;
            book.totalStudy = b.totalStudy;
            book.todayStudy = b.todayStudy;
            book.todayReview = b.todayReview;
            book.studyMode = b.studyMode;
            book.count = b.count;
            book.updateTime = timestamp / 1000;
            book.timestamp = timestamp;
            book.status = b.status;
            book.type = b.type;
            book.cover = b.cover;
            book.url = b.url;
            book.isDownloaded = true;
            book.pushedToDevice = false;
            book.md5 = resolveMd5(b, dl, dest);
            // 【v2.8】把扫描到的层级路径 (L1功能/L2学段/L3组/L4出版社) 拆到四级字段，供树形显示
            fillFolderPath(book, b.path);
            db.insertBook(book);
        } catch (Exception e) {
            appendStatus("入库失败 " + dest.getName() + ": " + e.getMessage());
        }
    }

    /** 【v2.8】把 "L1/L2/L3/L4" 层级路径拆进 Book 的四级字段。 */
    private void fillFolderPath(Book book, String path) {
        if (path == null || path.trim().isEmpty()) return;
        String[] seg = path.split("/");
        if (seg.length > 0) { book.l1CategoryName = seg[0].trim(); book.l1CategoryId = Book.nameToCategoryId(seg[0].trim()); }
        if (seg.length > 1) book.l2StageName = seg[1].trim();
        if (seg.length > 2) book.l3GroupName = seg[2].trim();
        if (seg.length > 3) book.l4PressName = seg[3].trim();
        // 保持 categoryId 与一级功能一致，wait/download 按 cId 分类取书才能命中
        if (book.l1CategoryId > 0) book.categoryId = book.l1CategoryId;
    }

    /** 优先用响应头 Content-MD5（Base64 的 16 字节），否则用书单 md5，最后本地算。 */
    private String resolveMd5(TuwaApiClient.CloudBook b, TuwaApiClient.DownloadResult dl, File dest) {
        if (dl != null && dl.contentMd5Base64 != null && !dl.contentMd5Base64.isEmpty()) {
            try {
                byte[] bytes = Base64.getDecoder().decode(dl.contentMd5Base64.trim());
                if (bytes.length == 16) {
                    StringBuilder sb = new StringBuilder();
                    for (byte x : bytes) sb.append(String.format("%02X", x));
                    return sb.toString();
                }
            } catch (Exception ignored) {
            }
        }
        if (b.md5 != null && !b.md5.isEmpty()) return b.md5.toUpperCase();
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(Files.readAllBytes(dest.toPath()));
            StringBuilder sb = new StringBuilder();
            for (byte x : digest) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------------
    // 【v2.3】资源包导出 / 导入
    // ------------------------------------------------------------------

    private void onExport() {
        Window win = statusArea.getScene() != null ? statusArea.getScene().getWindow() : null;
        FileChooser fc = new FileChooser();
        fc.setTitle("导出资源包（保存位置）");
        fc.setInitialFileName("途蛙资源包-" + new java.text.SimpleDateFormat("yyyyMMdd_HHmm").format(new java.util.Date()) + ".zip");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("资源包 zip", "*.zip"));
        File out = fc.showSaveDialog(win);
        if (out == null) return;

        setBusy(exportBtn, true);
        startDaemon(() -> {
            try {
                int n = ResourcePack.export(booksDir, out, MainApp.VERSION,
                        (msg, pct) -> Platform.runLater(() -> progressLabel.setText("导出 " + pct + "%  " + msg)));
                final int count = n;
                final long size = out.exists() ? out.length() : 0;
                Platform.runLater(() -> {
                    progressLabel.setText("");
                    if (count == 0) {
                        appendStatus("导出失败：本地没有已下载的资源，请先同步或从其它渠道导入书籍。");
                    } else {
                        appendStatus("=== 导出完成：" + count + " 本，文件 " + out.getAbsolutePath()
                                + " (" + formatSize(size) + ") ===");
                        mainLog.accept("资源包已导出：" + count + " 本 → " + out.getName());
                    }
                });
            } catch (Exception e) {
                final String msg = e.toString();
                Platform.runLater(() -> {
                    progressLabel.setText("");
                    appendStatus("导出失败: " + msg);
                });
            } finally {
                Platform.runLater(() -> setBusy(exportBtn, false));
            }
        }, "tuwa-export");
    }

    private void onImport() {
        Window win = statusArea.getScene() != null ? statusArea.getScene().getWindow() : null;
        FileChooser fc = new FileChooser();
        fc.setTitle("选择要导入的资源包（.zip）");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("资源包 zip", "*.zip"));
        File in = fc.showOpenDialog(win);
        if (in == null) return;

        setBusy(importBtn, true);
        startDaemon(() -> {
            try {
                int[] r = ResourcePack.importPack(booksDir, in,
                        (msg, pct) -> Platform.runLater(() -> progressLabel.setText("导入 " + pct + "%  " + msg)));
                final int added = r[0], skipped = r[1];
                Platform.runLater(() -> {
                    progressLabel.setText("");
                    appendStatus("=== 导入完成：新增 " + added + " 本，已存在跳过 " + skipped + " 本 ===");
                    mainLog.accept("资源包已导入：新增 " + added + " 本");
                    refreshBooks.run();
                });
            } catch (Exception e) {
                final String msg = e.toString();
                Platform.runLater(() -> {
                    progressLabel.setText("");
                    appendStatus("导入失败: " + msg);
                });
            } finally {
                Platform.runLater(() -> setBusy(importBtn, false));
            }
        }, "tuwa-import");
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private void appendStatus(String s) {
        Platform.runLater(() -> {
            String time = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
            statusArea.appendText("[" + time + "] " + s + "\n");
        });
    }

    private void setBusy(Button b, boolean busy) {
        Platform.runLater(() -> b.setDisable(busy));
    }

    private void warn(String msg) {
        new Alert(Alert.AlertType.WARNING, msg, ButtonType.OK).showAndWait();
    }

    private static int toInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static long toLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    private static String formatSize(long size) {
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
        return String.format("%.1f MB", size / (1024.0 * 1024.0));
    }

    /** 表格行。 */
    public static class BookRow {
        private final TuwaApiClient.CloudBook book;
        private final String cat;
        private String local;

        BookRow(TuwaApiClient.CloudBook book, String cat) {
            this.book = book;
            this.cat = cat;
            this.local = "未下载";
        }

        void refreshLocal(File booksDir) {
            File f = new File(booksDir, "book/v1/" + book.fileName());
            this.local = f.exists() ? "已下载" : "未下载";
        }

        public String getName() { return book.name; }
        public String getCat() { return cat; }
        public String getSize() { return formatSize(book.size); }
        public String getFile() { return book.fileName(); }
        public String getLocal() { return local; }
    }
}
