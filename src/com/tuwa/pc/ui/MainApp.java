package com.tuwa.pc.ui;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Optional;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeTableColumn;
import javafx.scene.control.TreeTableView;
import javafx.scene.control.cell.TreeItemPropertyValueFactory;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.cell.PropertyValueFactory;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Stage;

import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.HdFileGenerator;
import com.tuwa.pc.data.Prefs;
import com.tuwa.pc.data.ResourceTypeDetector;
import com.tuwa.pc.ui.CloudSyncPane;
import com.tuwa.pc.dns.DnsServer;
import com.tuwa.pc.dns.WinNet;
import com.tuwa.pc.dns.DnsHijackManager;
import com.tuwa.pc.dns.NpcapChecker;
import com.tuwa.pc.dns.TcpTakeover;
import com.tuwa.pc.model.Book;
import com.tuwa.pc.server.TuwaHttpServer;

/**
 * 途蛙本地服务器 PC 版 —— JavaFX 图形界面。
 */
public class MainApp extends Application {

    public static final String VERSION = "2.11.1";

    private File dataDir;
    private File booksDir;
    private File appDir;
    private TuwaHttpServer httpServer;
    private DnsServer dnsServer;
    private DnsHijackManager dnsHijack;
    private TcpTakeover tcpTakeover;

    private Label statusLabel;
    private Label statsLabel;
    private Button startStopBtn;
    private TextArea logArea;
    private TreeTableView<BookRow> bookTree;
    private TreeItem<BookRow> bookTreeRoot;
    private ListView<String> deviceList;
    private DevicePane devicePane;
    private TextField snField;
    private TextField hotspotIpField;
    private TextField httpPortField;
    private TextField dnsPortField;
    private CheckBox allowOtherChk;
    private CheckBox universalChk;

    /** 表格行模型（JavaFX 需要 JavaBean 属性）。folder= true 表示这是虚拟文件夹节点。 */
    public static class BookRow {
        private final long id;
        private final String name;
        private final String pushId;
        private final String size;
        private final String file;
        private final boolean folder;
        private final int bookId;
        private final String pushState;

        public BookRow(long id, String name, String pushId, String size, String file) {
            this(id, name, pushId, size, file, false, 0, "");
        }

        public BookRow(long id, String name, String pushId, String size, String file,
                       boolean folder, int bookId, String pushState) {
            this.id = id;
            this.name = name;
            this.pushId = pushId;
            this.size = size;
            this.file = file;
            this.folder = folder;
            this.bookId = bookId;
            this.pushState = pushState;
        }

        /** 文件夹节点构造。 */
        static BookRow folder(String name) {
            return new BookRow(-1, name, "", "", "", true, 0, "");
        }

        public long getId() { return id; }
        public String getName() { return name; }
        public String getPushId() { return pushId; }
        public String getSize() { return size; }
        public String getFile() { return file; }
        public boolean isFolder() { return folder; }
        public int getBookId() { return bookId; }
        public String getPushState() { return pushState; }
    }

    @Override
    public void start(Stage stage) {
        initDirs();
        initData();

        stage.setTitle("途蛙本地服务器 PC 版 v" + VERSION);
        BorderPane root = new BorderPane();

        // 顶部状态栏
        HBox topBar = new HBox(12);
        topBar.setPadding(new Insets(12));
        topBar.setAlignment(Pos.CENTER_LEFT);
        statusLabel = new Label("■ 已停止");
        statusLabel.setStyle("-fx-font-size: 14px; -fx-font-weight: bold; -fx-text-fill: #c0392b;");
        statsLabel = new Label("请求数: 0 | 运行: 0s");
        startStopBtn = new Button("启动服务");
        startStopBtn.setStyle("-fx-font-size: 13px; -fx-pref-width: 100px;");
        startStopBtn.setOnAction(e -> toggleServer());
        topBar.getChildren().addAll(statusLabel, statsLabel, startStopBtn);
        root.setTop(topBar);

        // 中间：选项卡
        TabPane tabs = new TabPane();
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);

        Tab bookTab = new Tab("书目管理", buildBookPane(stage));
        Tab transferTab = new Tab("传电子书", new TransferPane(stage, booksDir, this::log, this::refreshBooks).getNode());
        Tab cloudTab = new Tab("云端同步", new CloudSyncPane(booksDir, this::log, this::refreshBooks).getNode());
        Tab addTab = new Tab("生成书籍", buildGeneratePane());
        devicePane = new DevicePane(this::log);
        Tab devTab = new Tab("设备", devicePane.getNode());
        Tab logTab = new Tab("日志", buildLogPane());
        Tab setTab = new Tab("设置", buildSettingsPane());

        tabs.getTabs().addAll(bookTab, transferTab, cloudTab, addTab, devTab, logTab, setTab);
        root.setCenter(tabs);

        Scene scene = new Scene(root, 900, 620);
        stage.setScene(scene);
        stage.show();

        refreshBooks();

        // 【v2.5】检测 Npcap 是否已安装；未安装则提示并打开内置安装包
        NpcapChecker.check(appDir, this::log);

        // 【v2.2】窗口关闭秒退：旧版直接同步调 stopServer()，里面同步跑 PowerShell
        // （8 个 IP 逐个删）+ 2 次 netsh，约 20 秒全卡在 JavaFX 线程，关窗口要等半天。
        // 现在：先立即停掉 socket 监听（快，不阻塞），网络配置清理丢到后台 daemon 线程
        // 尽力执行，然后立刻退出。即使清理被退出打断也无害——下次启动 doStartServer
        // 会先 removeSecondaryIps 全量清理（幂等自愈），且 DNS IP 绑在 KM-TEST 环回
        // 网卡上，残留也不影响热点和上网。
        stage.setOnCloseRequest(e -> {
            // 【v2.4】DnsHijack 是独立子进程，JVM 退出不会带走它，必须先显式停止
            if (dnsHijack != null) { dnsHijack.stop(); dnsHijack = null; }
            // 【v2.6】同步释放接管的公网 IP + 恢复弱主机设置（System.exit 前必须同步）
            if (tcpTakeover != null) { tcpTakeover.stop(); tcpTakeover = null; }
            if (httpServer != null) httpServer.stop();
            if (dnsServer != null) dnsServer.stop();
            Thread cleanup = new Thread(() -> {
                WinNet.removeSecondaryIps(null, DnsServer.ALL_TAKEOVER_IPS);
                WinNet.removeFirewallRules();
            }, "tuwa-exit-cleanup");
            cleanup.setDaemon(true);
            cleanup.start();
            Platform.exit();
            System.exit(0);
        });
    }

    private void initDirs() {
        // 数据目录：优先 exe 同级目录，回退到用户目录
        String appDirStr = System.getProperty("tuwa.app.dir");
        if (appDirStr != null && !appDirStr.isEmpty()) {
            appDir = new File(appDirStr);
            dataDir = new File(appDirStr, "data");
        } else {
            appDir = new File(".").getAbsoluteFile();
            dataDir = new File(System.getProperty("user.home"), "TuwaServer");
        }
        booksDir = new File(dataDir, "books");
        if (!booksDir.exists()) booksDir.mkdirs();
        new File(booksDir, "book/v1").mkdirs();
    }

    private void initData() {
        try {
            Prefs.init(new File(dataDir, "config.json"));
            Database.init(new File(dataDir, "tuwa.db"));
        } catch (Exception e) {
            e.printStackTrace();
            log("初始化失败: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 书目管理
    // ------------------------------------------------------------------

    private VBox buildBookPane(Stage stage) {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        // 【v2.8】按原始多级文件夹层级显示的树形表格
        bookTreeRoot = new TreeItem<>(BookRow.folder("全部资源"));
        bookTreeRoot.setExpanded(true);
        bookTree = new TreeTableView<>(bookTreeRoot);
        bookTree.setShowRoot(true);
        TreeTableColumn<BookRow, String> cName = new TreeTableColumn<>("名称 / 书名");
        cName.setCellValueFactory(new TreeItemPropertyValueFactory<>("name"));
        cName.setPrefWidth(300);
        TreeTableColumn<BookRow, String> cPush = new TreeTableColumn<>("pushId");
        cPush.setCellValueFactory(new TreeItemPropertyValueFactory<>("pushId"));
        cPush.setPrefWidth(80);
        TreeTableColumn<BookRow, String> cSize = new TreeTableColumn<>("大小");
        cSize.setCellValueFactory(new TreeItemPropertyValueFactory<>("size"));
        cSize.setPrefWidth(100);
        TreeTableColumn<BookRow, String> cState = new TreeTableColumn<>("推送状态");
        cState.setCellValueFactory(new TreeItemPropertyValueFactory<>("pushState"));
        cState.setPrefWidth(100);
        TreeTableColumn<BookRow, String> cFile = new TreeTableColumn<>("文件");
        cFile.setCellValueFactory(new TreeItemPropertyValueFactory<>("file"));
        cFile.setPrefWidth(240);
        bookTree.getColumns().addAll(cName, cPush, cSize, cState, cFile);
        bookTree.setPrefHeight(300);
        VBox.setVgrow(bookTree, javafx.scene.layout.Priority.ALWAYS);

        HBox btns = new HBox(10);
        Button importBtn = new Button("导入 .hd 文件");
        importBtn.setOnAction(e -> importBook(stage));
        Button pushBtn = new Button("推送到学习机");
        pushBtn.setStyle("-fx-base: #1976D2; -fx-text-fill: white; -fx-font-weight: bold;");
        pushBtn.setOnAction(e -> pushSelected());
        Button pushAllBtn = new Button("一键推送全部");
        pushAllBtn.setOnAction(e -> pushAll());
        Button delBtn = new Button("删除选中");
        delBtn.setOnAction(e -> deleteSelected());
        Button refreshBtn = new Button("刷新");
        refreshBtn.setOnAction(e -> refreshBooks());
        Button inspectBtn = new Button("解析预览 (双击书籍)");
        inspectBtn.setStyle("-fx-base: #E3F2FD;");
        inspectBtn.setOnAction(e -> openInspector(stage));
        btns.getChildren().addAll(importBtn, pushBtn, pushAllBtn, delBtn, inspectBtn, refreshBtn);

        // 双击书籍/资源文件 → 文件解析界面（模拟墨水屏显示 + 编辑 + 生成）
        bookTree.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && !e.isConsumed()) {
                openInspector(stage);
            }
        });

        Label tip = new Label("提示：书籍按原始的多级文件夹（功能/学段/出版社组/出版社）分层显示。\n"
                + "选中书或文件夹点「推送到学习机」，学习机联网后即可在待下载列表看到；不推送也能直接下载（兼容模式）。\n"
                + "书籍目录: " + booksDir.getAbsolutePath());
        tip.setStyle("-fx-text-fill: #666;");

        box.getChildren().addAll(bookTree, btns, tip);
        return box;
    }

    private void importBook(Stage stage) {
        FileChooser fc = new FileChooser();
        fc.setTitle("选择 .hd / .tc / .bin 资源文件");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("途蛙资源", "*.hd", "*.tc", "*.bin"));
        List<File> files = fc.showOpenMultipleDialog(stage);
        if (files == null || files.isEmpty()) return;

        ChoiceDialog<String> typeDialog = new ChoiceDialog<>(
                ResourceTypeDetector.AUTO, ResourceTypeDetector.choices());
        typeDialog.setTitle("资源类型");
        typeDialog.setHeaderText("选择本次导入的资源类型");
        typeDialog.setContentText("“自动识别”会按 .hd 文件内容判断单词 / 句子 / 诗文；"
                + ".tc / .bin 默认归为电子书。");
        Optional<String> typeChoice = typeDialog.showAndWait();
        if (!typeChoice.isPresent()) return;
        String chosenType = typeChoice.get();

        Database db = Database.get();
        int imported = 0;
        for (File f : files) {
            try {
                // 复制到书籍目录
                File dest = new File(booksDir, "book/v1/" + f.getName());
                Files.copy(f.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

                int cId = ResourceTypeDetector.resolveCategoryId(chosenType, f);
                String catName = ResourceTypeDetector.categoryName(cId);
                Book b = new Book();
                b.name = f.getName().replaceAll("\\.(hd|tc|bin)$", "");
                b.fileName = f.getName();
                b.filePath = dest.getAbsolutePath();
                b.fileSize = f.length();
                b.fileExt = f.getName().contains(".") ? f.getName().substring(f.getName().lastIndexOf('.') + 1) : "hd";
                b.pushId = db.nextPushId();
                b.bookId = (int) (Math.abs(f.getName().hashCode()) % 90000);
                b.categoryId = cId;
                b.category = catName;
                b.l1CategoryId = cId;
                b.l1CategoryName = catName;
                b.md5 = md5Hex(f);
                b.count = 1;
                b.updateTime = System.currentTimeMillis() / 1000;
                db.insertBook(b);
                imported++;
                log("导入资源: " + f.getName() + " (pushId=" + b.pushId + ", 归类=" + catName
                        + ", " + f.length() + " 字节)");
            } catch (IOException ex) {
                log("导入失败 " + f.getName() + ": " + ex.getMessage());
            }
        }
        refreshBooks();
        log("共导入 " + imported + " 个资源");
    }

    /** 打开选中资源的文件解析界面：解析 → 墨水屏预览 → 编辑 → 另存/生成。 */
    private void openInspector(Stage stage) {
        TreeItem<BookRow> item = bookTree.getSelectionModel().getSelectedItem();
        if (item == null || item.getValue().isFolder()) {
            showAlert("提示", "请先双击一本书（资源文件），不是文件夹");
            return;
        }
        BookRow row = item.getValue();
        Book book = Database.get().getBookByFileName(row.getFile());
        File file = null;
        if (book != null && book.filePath != null && !book.filePath.isEmpty()) {
            File candidate = new File(book.filePath);
            if (candidate.exists()) file = candidate;
        }
        if (file == null) {
            File candidate = new File(booksDir, "book/v1/" + row.getFile());
            if (candidate.exists()) file = candidate;
        }
        if (file == null) {
            showAlert("提示", "找不到资源文件：" + row.getFile()
                    + "\n查找目录：" + new File(booksDir, "book/v1").getAbsolutePath());
            return;
        }
        try {
            new FileInspector(stage, file, this::refreshBooks).show();
            log("打开解析预览：" + file.getAbsolutePath());
        } catch (Exception e) {
            log("打开解析界面失败：" + e.getMessage());
            showAlert("错误", "打开解析界面失败：" + e.getMessage());
        }
    }

    private void deleteSelected() {
        TreeItem<BookRow> item = bookTree.getSelectionModel().getSelectedItem();
        if (item == null || item.getValue().isFolder()) {
            showAlert("提示", "请先选中一本书（不是文件夹）");
            return;
        }
        BookRow row = item.getValue();
        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "确定删除《" + row.getName() + "》？", ButtonType.OK, ButtonType.CANCEL);
        Optional<ButtonType> r = confirm.showAndWait();
        if (r.isPresent() && r.get() == ButtonType.OK) {
            Database.get().deleteBook(row.getId());
            refreshBooks();
            log("已删除: " + row.getName());
        }
    }

    /** 【v2.8】把选中的书/文件夹下所有书推送到选中的设备（对齐原版 markPushed + 通知）。 */
    private void pushSelected() {
        TreeItem<BookRow> item = bookTree.getSelectionModel().getSelectedItem();
        if (item == null) { showAlert("提示", "请先选中书或文件夹"); return; }
        java.util.List<Book> books = collectBooks(item);
        if (books.isEmpty()) { showAlert("提示", "该节点下没有书"); return; }
        doPush(books);
    }

    /** 【v2.8】一键推送全部书。 */
    private void pushAll() {
        Database db = Database.get();
        if (db == null) return;
        doPush(db.getAllBooks());
    }

    /** 递归收集某树节点下的所有书。 */
    private java.util.List<Book> collectBooks(TreeItem<BookRow> node) {
        java.util.List<Book> out = new java.util.ArrayList<>();
        Database db = Database.get();
        if (db == null) return out;
        if (!node.getValue().isFolder()) {
            Book b = db.getBookByPushId(Integer.parseInt(node.getValue().getPushId().isEmpty() ? "0" : node.getValue().getPushId()));
            if (b == null) b = getBookByIdInternal(node.getValue().getId());
            if (b != null) out.add(b);
            return out;
        }
        for (TreeItem<BookRow> child : node.getChildren()) out.addAll(collectBooks(child));
        return out;
    }

    private Book getBookByIdInternal(long id) {
        for (Book b : Database.get().getAllBooks()) if (b.id == id) return b;
        return null;
    }

    /** 选择设备并推送，写 push_state + 通知。 */
    private void doPush(java.util.List<Book> books) {
        Database db = Database.get();
        if (db == null) return;
        java.util.List<String> sns = db.getAllDeviceSns();
        if (sns.isEmpty()) {
            showAlert("提示", "还没有已连接的设备。请先让学习机连接并请求一次服务，再推送。");
            return;
        }
        // 用 ChoiceDialog 选一台设备（ simplicity：默认第一个 / 用户可改）
        javafx.scene.control.ChoiceDialog<String> dlg = new javafx.scene.control.ChoiceDialog<>(sns.get(0), sns);
        dlg.setTitle("推送到学习机");
        dlg.setHeaderText("选择目标设备");
        dlg.setContentText("设备 SN:");
        Optional<String> picked = dlg.showAndWait();
        if (!picked.isPresent()) return;
        String sn = picked.get();
        int n = 0;
        for (Book b : books) {
            if (b.bookId <= 0) continue;
            db.markPushed(sn, b.bookId, b.pushId);
            // 【v2.10.1】通知带真实 pushId：设备点通知后按此 id 找书（对齐原版 notify.pushId）
            db.addNotification("新书推送", "《" + b.name + "》已推送到学习机，可在待下载列表中查看。", 1, sn, b.pushId);
            n++;
        }
        log("已推送 " + n + " 本到设备 " + sn);
        showAlert("完成", "已推送 " + n + " 本书到设备\n" + sn + "\n学习机联网后即可在待下载列表看到。");
        refreshBooks();
    }

    /**
     * 【v2.8】按四级文件夹层级重建树。
     * 用书名里的目录提示或 Book 的 l1-l4 字段构建路径；无层级信息的书放"未分类"。
     */
    private void refreshBooks() {
        bookTreeRoot.getChildren().clear();
        Database db = Database.get();
        if (db == null) return;
        java.util.Map<String, TreeItem<BookRow>> folders = new java.util.LinkedHashMap<>();
        for (Book b : db.getAllBooks()) {
            String[] path = b.folderPath();
            TreeItem<BookRow> parent = bookTreeRoot;
            StringBuilder full = new StringBuilder();
            for (String seg : path) {
                if (full.length() > 0) full.append("/");
                full.append(seg);
                String key = full.toString();
                TreeItem<BookRow> node = folders.get(key);
                if (node == null) {
                    node = new TreeItem<>(BookRow.folder(seg));
                    folders.put(key, node);
                    parent.getChildren().add(node);
                }
                parent = node;
            }
            String pushState = db.isPushed(db.defaultDeviceSn(), b.bookId) ? "已推送" : "未推送";
            TreeItem<BookRow> leaf = new TreeItem<>(new BookRow(b.id, b.name,
                    String.valueOf(b.pushId), formatSize(b.fileSize), b.fileName,
                    false, b.bookId, pushState));
            parent.getChildren().add(leaf);
        }
        // 默认展开前两级
        expandLevel(bookTreeRoot, 0, 2);
    }

    private void expandLevel(TreeItem<BookRow> node, int cur, int max) {
        if (cur >= max) return;
        node.setExpanded(true);
        for (TreeItem<BookRow> c : node.getChildren()) expandLevel(c, cur + 1, max);
    }

    // ------------------------------------------------------------------
    // 生成书籍
    // ------------------------------------------------------------------

    private VBox buildGeneratePane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        Label lbl = new Label("书名：");
        TextField nameField = new TextField();
        nameField.setPromptText("例如：唐诗三百首");

        Label fmt = new Label("内容格式：每行一条，用 | 分隔\n  标题|作者|朝代|正文\n正文中的换行写成 \\n");
        fmt.setStyle("-fx-text-fill: #666;");

        TextArea contentArea = new TextArea();
        contentArea.setPromptText("静夜思|李白|唐|床前明月光，疑是地上霜。\\n举头望明月，低头思故乡。\n春晓|孟浩然|唐|春眠不觉晓，处处闻啼鸟。");
        contentArea.setPrefHeight(280);

        Button genBtn = new Button("生成 .hd 并入库");
        genBtn.setStyle("-fx-font-size: 13px;");
        genBtn.setOnAction(e -> {
            String bookName = nameField.getText().trim();
            if (bookName.isEmpty()) {
                showAlert("提示", "请输入书名");
                return;
            }
            String text = contentArea.getText();
            List<HdFileGenerator.PoemItem> poems = HdFileGenerator.INSTANCE.parsePoemsFromText(text);
            if (poems.isEmpty()) {
                showAlert("提示", "没有解析到任何条目，请检查格式");
                return;
            }
            String safeName = bookName.replaceAll("[\\\\/:*?\"<>|]", "_");
            File out = new File(booksDir, "book/v1/" + safeName + ".hd");
            int fileId = HdFileGenerator.INSTANCE.generate(out, bookName, poems);
            if (fileId < 0) {
                showAlert("错误", "生成失败");
                return;
            }
            Database db = Database.get();
            Book b = new Book();
            b.name = bookName;
            b.fileName = safeName + ".hd";
            b.filePath = out.getAbsolutePath();
            b.fileSize = out.length();
            b.fileExt = "hd";
            b.bookId = fileId;
            b.pushId = db.nextPushId();
            b.count = poems.size();
            b.md5 = md5Hex(out);
            b.updateTime = System.currentTimeMillis() / 1000;
            db.insertBook(b);
            refreshBooks();
            log("生成书籍《" + bookName + "》成功：fileId=" + fileId + "，条目=" + poems.size()
                    + "，pushId=" + b.pushId + "，大小=" + out.length() + " 字节");
            showAlert("完成", "已生成《" + bookName + "》\n书号: " + fileId + "\n条目: " + poems.size()
                    + "\npushId: " + b.pushId + "\n\n启动服务后学习机即可下载。");
        });

        box.getChildren().addAll(lbl, nameField, fmt, contentArea, genBtn);
        return box;
    }

    // ------------------------------------------------------------------
    // 设备（v2.9：设备页已独立为 DevicePane，见 devicePane 字段）
    // ------------------------------------------------------------------


    // ------------------------------------------------------------------
    // 日志
    // ------------------------------------------------------------------

    private VBox buildLogPane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));
        logArea = new TextArea();
        logArea.setEditable(false);
        logArea.setStyle("-fx-font-family: monospace; -fx-font-size: 12px;");
        logArea.setPrefHeight(480);
        Button clearBtn = new Button("清空");
        clearBtn.setOnAction(e -> logArea.clear());
        box.getChildren().addAll(logArea, clearBtn);
        return box;
    }

    // ------------------------------------------------------------------
    // 设置
    // ------------------------------------------------------------------

    private VBox buildSettingsPane() {
        VBox box = new VBox(10);
        box.setPadding(new Insets(12));

        snField = new TextField(Prefs.get().getDeviceSn());
        hotspotIpField = new TextField(Prefs.get().getHotspotIp());
        httpPortField = new TextField(String.valueOf(Prefs.get().getHttpPort()));
        dnsPortField = new TextField(String.valueOf(Prefs.get().getDnsPort()));
        universalChk = new CheckBox("万能劫持模式（所有域名都指向本机，推荐）");
        universalChk.setSelected(Prefs.get().getBool("universalMode", true));
        allowOtherChk = new CheckBox("白名单模式下允许其他域名放行（转发真实 DNS）");
        allowOtherChk.setSelected(Prefs.get().getBool("allowOtherDomains", true));

        Button saveBtn = new Button("保存设置");
        saveBtn.setOnAction(e -> {
            Prefs p = Prefs.get();
            p.put("deviceSn", snField.getText().trim());
            p.put("hotspotIp", hotspotIpField.getText().trim());
            try {
                p.put("httpPort", Integer.parseInt(httpPortField.getText().trim()));
            } catch (Exception ignored) {
            }
            try {
                p.put("dnsPort", Integer.parseInt(dnsPortField.getText().trim()));
            } catch (Exception ignored) {
            }
            p.put("universalMode", universalChk.isSelected());
            p.put("allowOtherDomains", allowOtherChk.isSelected());
            p.save();
            log("设置已保存");
            showAlert("完成", "设置已保存");
        });

        Label help = new Label(
                "使用步骤：\n"
                        + "1. 在 Windows 上开启「移动热点」（设置 → 网络和 Internet → 移动热点）\n"
                        + "2. 确认本机的热点网关 IP 与上面「热点 IP」一致（通常是 192.168.137.1）\n"
                        + "3. 让墨水屏阅读器连接这个热点\n"
                        + "4. 点击「启动服务」（需要管理员权限，因为要占用 53 和 80 端口）\n"
                        + "5. 阅读器联网时，DNS 查询会指向本机，请求由本地服务器应答\n\n"
                        + "DNS 两种模式：\n"
                        + "• 万能劫持（默认，推荐）：所有域名的 A 查询都返回本机 IP，不管阅读器查什么域名都能接住。\n"
                        + "  适合不清楚固件到底查哪些域名的情况；缺点是本机自身上网的 DNS 也会受影响。\n"
                        + "• 白名单模式（取消勾选万能劫持）：只劫持途蛙/ NTP 域名，其它域名放行到真实 DNS。\n\n"
                        + "注意：\n"
                        + "• 端口 53(DNS) 和 80(HTTP) 都需要管理员权限，请以管理员身份运行\n"
                        + "• 若 80 端口被占用（如 IIS），可在上面改成 8080，并用端口转发\n"
                        + "• 数据目录: " + dataDir.getAbsolutePath());
        help.setWrapText(true);
        help.setStyle("-fx-text-fill: #444;");

        box.getChildren().addAll(
                labeled("设备 SN（默认）:", snField),
                labeled("热点 IP（本机网关地址）:", hotspotIpField),
                labeled("HTTP 端口（默认 80）:", httpPortField),
                labeled("DNS 端口（默认 53）:", dnsPortField),
                universalChk, allowOtherChk, saveBtn, help);
        return box;
    }

    private HBox labeled(String text, TextField field) {
        HBox h = new HBox(10);
        h.setAlignment(Pos.CENTER_LEFT);
        Label l = new Label(text);
        l.setPrefWidth(180);
        field.setPrefWidth(220);
        h.getChildren().addAll(l, field);
        return h;
    }

    // ------------------------------------------------------------------
    // 服务启停
    // ------------------------------------------------------------------

    private void toggleServer() {
        if (httpServer != null && httpServer.isRunning()) {
            // 【v1.8】停止也放到后台：stopServer 里有清理 secondary IP / 防火墙的阻塞命令
            startStopBtn.setDisable(true);
            statusLabel.setText("■ 正在停止…");
            Thread t = new Thread(() -> {
                try { stopServer(); }
                finally { Platform.runLater(() -> startStopBtn.setDisable(false)); }
            }, "tuwa-stop");
            t.setDaemon(true);
            t.start();
        } else {
            startServer();
        }
    }

    /**
     * 【v1.8】启动服务：UI 线程只做"立即反馈 + 起后台线程"，全部阻塞操作（netsh/PowerShell/
     * 网卡绑定/端口监听）都在后台线程执行，避免 JavaFX 应用线程被卡住导致窗口"未响应"。
     * 旧版把这些命令串行跑在 UI 线程上，PowerShell 冷启动累计两分钟，窗口整个卡死、
     * 日志到最后一次性吐出。
     */
    private void startServer() {
        // 立即反馈：按钮禁用 + 状态提示，UI 立刻重绘
        startStopBtn.setDisable(true);
        statusLabel.setText("◌ 正在启动…");
        statusLabel.setStyle("-fx-font-size: 14px; -fx-font-weight: bold; -fx-text-fill: #e67e22;");
        log("正在启动服务，请稍候（绑定网卡 / 放行防火墙 / 启动监听）…");
        Thread t = new Thread(() -> {
            try { doStartServer(); }
            catch (Throwable ex) {
                final String msg = ex.toString();
                Platform.runLater(() -> {
                    log("[错误] 启动过程异常: " + msg);
                    statusLabel.setText("✕ 启动失败");
                    startStopBtn.setDisable(false);
                });
            }
        }, "tuwa-start");
        t.setDaemon(true);
        t.start();
    }

    /** 真正的启动逻辑（后台线程执行）。所有 UI 更新必须 Platform.runLater。 */
    private void doStartServer() {
        Prefs p = Prefs.get();
        int httpPort = p.getHttpPort();
        int dnsPort = p.getDnsPort();

        httpServer = new TuwaHttpServer(booksDir);
        httpServer.addLogListener((ip, method, msg, status, host, source) ->
                Platform.runLater(() -> log(String.format("%-15s %-6s %-60s %d", ip, method, msg, status))));

        dnsServer = new DnsServer();
        boolean universal = Prefs.get().getBool("universalMode", true);
        dnsServer.setUniversalMode(universal);
        dnsServer.setTcpEnabled(true); // 参考 WanNengDns：UDP+TCP 双协议
        dnsServer.setAllowOtherDomains(allowOtherChk != null && allowOtherChk.isSelected());
        dnsServer.addLogListener((srcIp, domain, action, result) ->
                Platform.runLater(() -> log(String.format("[DNS] %-15s %-40s %s → %s", srcIp, domain, action, result))));
        log("[来源分流] 热点网段查询 → 劫持；本机查询 → 放行真实上游（本机上网不受影响）");

        // 固件把 DNS 写死成 223.5.5.5 / 223.6.6.6，不会用 DHCP 下发的网关 DNS。
        // 【v1.7】把这些 IP 绑成"KM-TEST 环回虚拟网卡"的 secondary IP，让 PC 自己就是那两个 DNS 服务器。
        // 绝不再绑到物理 WLAN 或热点虚拟网卡——前者触发 Windows DHCP 诊断使本机断网、热点退出(v1.6)，
        // 后者触发 ICS 重置使热点几秒后关闭(v1.4)。环回网卡独立于两者，实测两者都不受影响。
        // 且只绑这 2 个固件硬编码 IP，不再绑 8.8.8.8 等 PC 常用上游 DNS。
        if (WinNet.isWindows() && !WinNet.isAdmin()) {
            log("[警告] 当前未以管理员身份运行！固件 DNS 绑定（netsh）会失败。请右键 TuwaServer.exe → 以管理员身份运行");
        }
        // 防火墙放行：学习机从外部发来的 UDP 53 / TCP 80 会被 Windows 防火墙静默丢弃
        // （PC 自己发给本机绑定 IP 的查询不走防火墙，所以日志里只有本机流量）
        String fwErr = WinNet.ensureFirewallRules(p.getHotspotIp());
        log(fwErr == null
                ? "防火墙：已放行入站 UDP 53 / TCP 80，并阻断热点网卡公网 80 直连（防 TCP 代理应答竞争）"
                : "[警告] " + fwErr);
        if (WinNet.lastError != null && !WinNet.lastError.isEmpty()) {
            log("[警告] " + WinNet.lastError);
            WinNet.lastError = "";
        }

        // 【v1.7】启动前先清掉历史遗留的 secondary IP（上次异常退出可能残留 8.8.8.8 等），
        // 保证从干净状态开始绑定，避免旧 IP 干扰本机 DNS 与热点。
        WinNet.removeSecondaryIps(null, DnsServer.ALL_TAKEOVER_IPS);

        List<String> dnsIps = DnsServer.TAKEOVER_DNS;
        List<String> added = WinNet.addSecondaryIps(p.getHotspotIp(), dnsIps);
        if (!added.isEmpty()) {
            for (String ip : added) {
                if (!WinNet.waitForLocalIp(ip, 3000)) {
                    log("[提示] " + ip + " 刚绑定，尚未生效（socket 绑定可能失败，重启服务可恢复）");
                }
            }
            log("已将 DNS 接管名单绑到 KM-TEST 环回网卡（" + added.size() + "/" + dnsIps.size()
                    + " 个）: " + added + "（接口: " + WinNet.lastUsedInterface + "）");
            log("[热点保护] DNS IP 已绑到独立环回网卡，物理网卡和热点虚拟网卡均未改动，热点不会被关闭");
            log("[本机保护] 仅绑定固件硬编码的 223.5.5.5/223.6.6.6，本机查询自动放行上游，不会断网");
        } else {
            log("[警告] 固件 DNS 绑定失败，学习机若只用硬编码 DNS 将无法被接管");
            log("[警告] 失败原因: " + WinNet.lastError);
        }

        // 绑定地址：本机全部 IPv4（含刚绑到环回网卡的 secondary IP）+ 回环口 + 固件 DNS。
        // 【v1.5】显式排除热点网关 IP——那是 ICS 内置 DNS 代理监听口，占用它既无必要
        // （固件用硬编码 DNS 而非 DHCP 网关 DNS），又可能干扰热点；本机自测走 127.0.0.1。
        List<InetAddress> addrs = new ArrayList<>();
        java.util.LinkedHashSet<String> bind = new java.util.LinkedHashSet<>();
        bind.add("127.0.0.1");
        for (String a : WinNet.listAllIpv4()) {
            if (!a.equals(p.getHotspotIp())) bind.add(a);
        }
        bind.addAll(DnsServer.TAKEOVER_DNS);
        for (String a : bind) {
            try { addrs.add(InetAddress.getByName(a)); } catch (Exception ignored) { }
        }
        boolean dnsOk = dnsServer.start(addrs, dnsPort);
        boolean httpOk = httpServer.start(httpPort);

        if (!httpOk) {
            log("HTTP 服务器启动失败！端口 " + httpPort + " 可能被占用或无权限（需管理员）");
            final int failedPort = httpPort;
            Platform.runLater(() -> {
                showAlert("启动失败", "HTTP 服务器无法监听端口 " + failedPort + "\n\n可能原因：\n"
                        + "1. 端口被占用（IIS、Apache、Skype 等）\n"
                        + "2. 没有管理员权限\n\n请以管理员身份运行，或在设置中改用其他端口。");
                statusLabel.setText("✕ 启动失败");
                startStopBtn.setDisable(false);
            });
            return;
        }

        final boolean fdnsOk = dnsOk;
        Platform.runLater(() -> {
            statusLabel.setText("● 运行中" + (fdnsOk ? "" : "（DNS 未启动）"));
            statusLabel.setStyle("-fx-font-size: 14px; -fx-font-weight: bold; -fx-text-fill: #27ae60;");
            startStopBtn.setText("停止服务");
            startStopBtn.setDisable(false);
        });
        log("=== 服务已启动 ===");
        log("HTTP: 0.0.0.0:" + httpPort);
        if (dnsOk) {
            log("版本: v" + VERSION + "（DNS 劫持 + TCP 透明代理 + 一键传资源 + 资源类型选择/自动识别 + 云端下载后推送 + 墨水屏预览/编辑）");
            log("DNS 模式: " + (universal ? "万能劫持（所有域名 → " + p.getHotspotIp() + "）" : "白名单劫持（仅途蛙/NTP 域名）"));
            log("DNS:  " + dnsServer.bindAddresses() + " （UDP）");
            log("DNS:  " + dnsServer.tcpBindAddresses() + " （TCP）");
            List<String> fb = dnsServer.failedBinds();
            if (!fb.isEmpty()) {
                log("[警告] 部分 DNS 地址未绑定成功（外部查询发往这些 IP 将无应答）: " + fb);
            }
        } else {
            log("DNS 启动失败！端口 53 需要管理员权限。学习机将无法被劫持到本地。");
            log("提示：请以管理员身份重新运行本程序。");
        }
        log("书籍目录: " + booksDir.getAbsolutePath());

        // 【v2.7】公网 TCP 接管改由网卡层 DnsHijack.exe 的「TCP 透明代理」完成：
        // 抓到学习机发往公网 :80 的连接，在网卡层伪造 SYN-ACK/数据应答，源 IP 伪装
        // 成公网目标 IP，后端桥接到本机 127.0.0.1:80。不再使用 v2.6 的「绑 IP + 弱主机」
        // 方案——移动热点 ICS NAT 在网卡入口就转走了公网目标包，本机协议栈根本收不到，
        // 实测无效（日志里公网 IP 一直没转向）。绑定公网 IP 反而可能干扰网卡层应答。
        if (tcpTakeover != null) { tcpTakeover.stop(); tcpTakeover = null; }
        final String hotspotIp = p.getHotspotIp();
        log("[TCP代理] 公网 :80 连接由网卡层接管到本机（v2.7），无需绑 IP。");

        // 【v2.4】服务起来后自动拉起网卡层劫持引擎（DnsHijack.exe，v2.7 含 TCP 代理）。
        // 顺序很关键：必须先有 HTTP 监听 + 防火墙放行，再开 DnsHijack，学习机
        // 重新联网时的 DNS 查询 / TCP 连接才能被抓到并应答到本地。子进程输出转到此日志区。
        if (dnsHijack != null) dnsHijack.stop(); // 防止重复启动残留
        dnsHijack = new DnsHijackManager(appDir, msg -> Platform.runLater(() -> log(msg)));
        dnsHijack.start(hotspotIp);

        // 统计刷新
        Thread statsThread = new Thread(() -> {
            while (httpServer != null && httpServer.isRunning()) {
                try {
                    long up = httpServer.getUptimeMs() / 1000;
                    int reqs = httpServer.getTotalRequests();
                    Platform.runLater(() -> statsLabel.setText("请求数: " + reqs + " | 运行: " + up + "s"));
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    break;
                }
            }
        });
        statsThread.setDaemon(true);
        statsThread.start();
    }

    private void stopServer() {
        // 【v2.4】先停网卡层劫持引擎，避免停止后仍有伪造应答指向已关闭的 HTTP
        if (dnsHijack != null) { dnsHijack.stop(); dnsHijack = null; }
        // 【v2.7】TCP 接管在网卡层 DnsHijack.exe 内随进程退出自动清理，无需 Java 层释放。
        if (tcpTakeover != null) { tcpTakeover.stop(); tcpTakeover = null; }
        if (httpServer != null) httpServer.stop();
        if (dnsServer != null) dnsServer.stop();
        // v1.8：停止时清理全部 secondary IP（含 v1.4/v1.5 历史遗留的公网 DNS），
        // 按 IP 全局删除、不依赖网卡名/索引；已在 toggleServer 里挪到后台线程执行。
        WinNet.removeSecondaryIps(null, DnsServer.ALL_TAKEOVER_IPS);
        WinNet.removeFirewallRules();
        Platform.runLater(() -> {
            statusLabel.setText("■ 已停止");
            statusLabel.setStyle("-fx-font-size: 14px; -fx-font-weight: bold; -fx-text-fill: #c0392b;");
            startStopBtn.setText("启动服务");
        });
        log("=== 服务已停止 ===");
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private void log(String msg) {
        if (logArea != null) {
            Platform.runLater(() -> {
                String time = new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date());
                logArea.appendText("[" + time + "] " + msg + "\n");
            });
        }
    }

    private void showAlert(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.INFORMATION, msg, ButtonType.OK);
        a.setTitle(title);
        a.setHeaderText(null);
        a.showAndWait();
    }

    private static String formatSize(long size) {
        if (size < 1024) return size + " B";
        if (size < 1024 * 1024) return String.format("%.1f KB", size / 1024.0);
        return String.format("%.1f MB", size / (1024.0 * 1024.0));
    }

    private static String md5Hex(File f) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] data = Files.readAllBytes(f.toPath());
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
