package com.tuwa.pc.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.Prefs;
import com.tuwa.pc.model.Book;
import com.tuwa.pc.model.Device;

/**
 * 【v2.9】设备页：设备信息卡片 + 编辑 + 7 个功能模块入口。
 * 对齐手机 App「设备」页。编辑写入 devices / device_config 表，
 * 学习机下次请求 /wms/baby、/wms/firm/config/info 等接口即拿到新值。
 */
public class DevicePane {

    private final VBox root = new VBox(12);
    private final Consumer<String> log;

    private ComboBox<String> deviceCombo;
    private Label lbNick, lbBirth, lbGender, lbGrade, lbCovid, lbSn, lbModel, lbFirmware, lbAccount;

    public DevicePane(Consumer<String> log) {
        this.log = log;
        build();
    }

    public VBox getNode() { return root; }

    private void logLine(String msg) {
        if (log != null) log.accept(msg);
    }

    private String curSn() {
        String v = deviceCombo != null ? deviceCombo.getValue() : null;
        if (v != null) {
            int p = v.lastIndexOf('(');
            if (p > 0 && v.endsWith(")")) return v.substring(p + 1, v.length() - 1).trim();
        }
        Database db = Database.get();
        return db != null ? db.defaultDeviceSn() : Prefs.get().getDeviceSn();
    }

    private void build() {
        root.setPadding(new Insets(14));

        Label devTitle = new Label("设备信息");
        devTitle.setStyle("-fx-font-size:15px;-fx-font-weight:bold;");

        deviceCombo = new ComboBox<>();
        deviceCombo.setPrefWidth(300);
        deviceCombo.setOnAction(e -> bindDevice());
        Button editBtn = new Button("编辑");
        editBtn.setOnAction(e -> openEditDialog());
        Button refreshBtn = new Button("刷新");
        refreshBtn.setOnAction(e -> refreshDevices());
        HBox top = new HBox(10, new Label("设备："), deviceCombo, editBtn, refreshBtn);
        top.setAlignment(Pos.CENTER_LEFT);

        lbNick = new Label("-"); lbBirth = new Label("-"); lbGender = new Label("-");
        lbGrade = new Label("-"); lbCovid = new Label("-"); lbSn = new Label("-");
        lbModel = new Label("-"); lbFirmware = new Label("-"); lbAccount = new Label("-");

        GridPane grid = new GridPane();
        grid.setHgap(16); grid.setVgap(7);
        int r = 0;
        grid.add(new Label("昵称:"), 0, r);        grid.add(lbNick, 1, r++);
        grid.add(new Label("出生日期:"), 0, r);    grid.add(lbBirth, 1, r++);
        grid.add(new Label("性别:"), 0, r);        grid.add(lbGender, 1, r++);
        grid.add(new Label("年级:"), 0, r);        grid.add(lbGrade, 1, r++);
        grid.add(new Label("核酸登记码:"), 0, r);  grid.add(lbCovid, 1, r++);
        grid.add(new Label("SN:"), 0, r);          grid.add(lbSn, 1, r++);
        grid.add(new Label("型号:"), 0, r);        grid.add(lbModel, 1, r++);
        grid.add(new Label("固件版本:"), 0, r);    grid.add(lbFirmware, 1, r++);
        grid.add(new Label("账号:"), 0, r);         grid.add(lbAccount, 1, r++);

        VBox card = new VBox(10, top, grid);
        card.setPadding(new Insets(12));
        card.setStyle("-fx-background-color:#fafafa;-fx-border-color:#dde3ec;-fx-border-radius:8;");

        Label featureTitle = new Label("功能模块");
        featureTitle.setStyle("-fx-font-size:15px;-fx-font-weight:bold;");
        GridPane features = new GridPane();
        features.setHgap(12); features.setVgap(12);
        addFeature(features, 0, 0, "学习记录", "#dce9fb", () -> openStudyRecords());
        addFeature(features, 1, 0, "学习计划", "#fbf0cf", () -> openStudyPlan());
        addFeature(features, 0, 1, "积分", "#dcf0dc", () -> openPoints());
        addFeature(features, 1, 1, "通知", "#fbdce0", () -> openNotifications());
        addFeature(features, 0, 2, "推送队列", "#ecdcfb", () -> openPushQueue());
        addFeature(features, 1, 2, "功能开关管理", "#dcf3f1", () -> openFunctionSwitches());
        addFeature(features, 0, 3, "固件配置", "#dce9fb", () -> openFirmwareConfig());

        Label tip = new Label("提示：编辑后学习机下次联网请求服务即生效，无需重启。");
        tip.setStyle("-fx-text-fill:#888;");

        root.getChildren().addAll(devTitle, card, featureTitle, features, tip);
        refreshDevices();
    }

    private void addFeature(GridPane g, int col, int row, String name, String color, Runnable action) {
        Button b = new Button(name);
        b.setMaxWidth(Double.MAX_VALUE);
        b.setPrefHeight(52);
        b.setStyle("-fx-background-color:" + color + ";-fx-text-fill:#222;-fx-font-size:14px;-fx-font-weight:bold;");
        b.setOnAction(e -> action.run());
        GridPane.setHgrow(b, Priority.ALWAYS);
        g.add(b, col, row);
    }

    // ------------------------------------------------------------------
    // 设备信息
    // ------------------------------------------------------------------

    private void refreshDevices() {
        Database db = Database.get();
        List<Device> devs = db != null ? db.getAllDevices() : new ArrayList<>();
        deviceCombo.getItems().clear();
        for (Device d : devs) deviceCombo.getItems().add(d.getDisplayName() + " (" + d.sn + ")");
        if (!devs.isEmpty()) deviceCombo.getSelectionModel().select(0);
        bindDevice();
    }

    private Device currentDevice() {
        Database db = Database.get();
        if (db == null) return null;
        Device d = db.getDeviceBySn(curSn());
        if (d == null) {
            List<Device> all = db.getAllDevices();
            d = all.isEmpty() ? null : all.get(0);
        }
        return d;
    }

    private void bindDevice() {
        Device d = currentDevice();
        if (d == null) {
            lbNick.setText("-"); lbBirth.setText("-"); lbGender.setText("-");
            lbGrade.setText("-"); lbCovid.setText("-"); lbSn.setText("-");
            lbModel.setText("-"); lbFirmware.setText("-"); lbAccount.setText("-");
            return;
        }
        Prefs p = Prefs.get();
        lbNick.setText(blank(d.babyName) ? d.sn : d.babyName);
        lbBirth.setText(d.getBirthText());
        lbGender.setText(d.getGenderText());
        lbGrade.setText(d.getGradeText());
        lbCovid.setText(blank(d.testingCovidUrl) ? "未设置" : d.testingCovidUrl);
        lbSn.setText(d.sn);
        lbModel.setText(blank(d.productName) ? "途蛙学习机" : d.productName);
        lbFirmware.setText(p.getFirmwareVersion());
        // 【v2.10.1】账号取设备登录(jgcodeLogin)上报的真实 Account；未上报过显示"未获取"，
        // 不再显示假默认值 tuwa_pc_user。
        lbAccount.setText(blank(d.accountHash) ? "未获取（设备登录后会显示）" : d.accountHash);
    }

    private void openEditDialog() {
        Device d = currentDevice();
        if (d == null) {
            showInfo("还没有已连接的设备。请先让学习机联网请求一次服务。");
            return;
        }
        Dialog<Void> dialog = new Dialog<>();
        dialog.setTitle("编辑设备信息 (" + d.getDisplayName() + ")");
        dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);

        TextField tfName = new TextField(d.babyName);
        TextField tfYear = new TextField(d.year > 0 ? String.valueOf(d.year) : "");
        TextField tfMonth = new TextField(d.month > 0 ? String.valueOf(d.month) : "");
        ComboBox<String> cbGender = new ComboBox<>();
        cbGender.getItems().addAll("男", "女");
        cbGender.setValue(d.getGenderText());
        ComboBox<String> cbGrade = new ComboBox<>();
        cbGrade.getItems().addAll("未设置", "一年级", "二年级", "三年级", "四年级", "五年级", "六年级");
        cbGrade.setValue(d.getGradeText());
        TextArea taCovid = new TextArea(d.testingCovidUrl);
        taCovid.setPrefRowCount(3);

        GridPane grid = new GridPane();
        grid.setHgap(10); grid.setVgap(8); grid.setPadding(new Insets(12));
        int r = 0;
        grid.add(new Label("昵称"), 0, r);        grid.add(tfName, 1, r++);
        grid.add(new Label("出生年份"), 0, r);    grid.add(tfYear, 1, r++);
        grid.add(new Label("出生月份"), 0, r);    grid.add(tfMonth, 1, r++);
        grid.add(new Label("性别"), 0, r);        grid.add(cbGender, 1, r++);
        grid.add(new Label("年级"), 0, r);        grid.add(cbGrade, 1, r++);
        grid.add(new Label("核酸登记码"), 0, r);  grid.add(taCovid, 1, r++);
        dialog.getDialogPane().setContent(grid);

        dialog.setResultConverter(btn -> {
            if (btn == ButtonType.OK) {
                int year = parseInt(tfYear.getText(), 0);
                int month = parseInt(tfMonth.getText(), 0);
                int gender = "女".equals(cbGender.getValue()) ? 2 : 1;
                int grade = Math.max(0, cbGrade.getSelectionModel().getSelectedIndex());
                Database.get().updateDeviceBabyInfo(d.sn, tfName.getText().trim(),
                        gender, year, month, grade, taCovid.getText().trim());
                logLine("已保存设备资料：" + d.sn + "，学习机下次请求 /wms/baby 即返回新值");
            }
            return null;
        });
        dialog.showAndWait();
        refreshDevices();
    }

    // ------------------------------------------------------------------
    // 功能模块
    // ------------------------------------------------------------------

    private void openStudyRecords() {
        Database db = Database.get();
        if (db == null) return;
        ListView<String> list = new ListView<>();
        for (Book b : db.getAllBooks()) {
            if (b.totalTime > 0 || b.study != null || b.review != null) {
                list.getItems().add(b.name + "  时长:" + b.totalTime + "s  学习:" + nz(b.study) + "  复习:" + nz(b.review));
            }
        }
        if (list.getItems().isEmpty()) list.getItems().add("(暂无学习记录)");
        showListDialog("学习记录", list);
    }

    private void openStudyPlan() {
        Database db = Database.get();
        if (db == null) return;
        ListView<String> list = new ListView<>();
        for (Book b : db.getAllBooks()) {
            list.getItems().add(b.name + "  pushId=" + b.pushId + "  学习:" + nz(b.study) + "  复习:" + nz(b.review));
        }
        if (list.getItems().isEmpty()) list.getItems().add("(暂无书籍，请先到云端同步或导入)");
        showListDialog("学习计划", list);
    }

    private void openPoints() {
        Database db = Database.get();
        if (db == null) return;
        String sn = curSn();
        int coin = parseInt(db.getDeviceConfig(sn, "coin"), Prefs.get().getCoin());
        TextField tf = new TextField(String.valueOf(coin));
        VBox box = new VBox(8, new Label("当前积分（写入后学习机 /wms/firm/config/info 的 coin/point/gold 等字段同步）："), tf);
        box.setPadding(new Insets(12));
        Dialog<Void> d = valueDialog("积分", box);
        d.setResultConverter(btn -> {
            if (btn == ButtonType.OK) {
                db.setDeviceConfig(sn, "coin", String.valueOf(parseInt(tf.getText(), 0)));
                logLine("已更新积分 → " + tf.getText());
            }
            return null;
        });
        d.showAndWait();
    }

    private void openNotifications() {
        Database db = Database.get();
        if (db == null) return;
        String sn = curSn();
        ListView<String> list = new ListView<>();
        for (Database.Notification n : db.getDeviceNotifications(0, 200, sn)) {
            list.getItems().add("[" + n.id + "] " + n.title + " - " + n.content);
        }
        if (list.getItems().isEmpty()) list.getItems().add("(暂无通知)");
        Button addBtn = new Button("新增通知");
        addBtn.setOnAction(e -> {
            TextField tfTitle = new TextField("新通知");
            TextField tfContent = new TextField("内容");
            VBox b = new VBox(8, new Label("标题"), tfTitle, new Label("内容"), tfContent);
            b.setPadding(new Insets(12));
            Dialog<Void> nd = valueDialog("新增通知", b);
            nd.setResultConverter(btn -> {
                if (btn == ButtonType.OK) {
                    db.addNotification(tfTitle.getText(), tfContent.getText(), 1, sn);
                    logLine("已新增通知：" + tfTitle.getText());
                    openNotifications();
                }
                return null;
            });
            nd.showAndWait();
        });
        VBox box = new VBox(8, list, addBtn);
        box.setPadding(new Insets(10));
        showNodeDialog("通知", box);
    }

    private void openPushQueue() {
        Database db = Database.get();
        if (db == null) return;
        ListView<String> list = new ListView<>();
        for (Book b : db.getPushQueue(curSn())) {
            list.getItems().add(b.name + "  pushId=" + b.pushId);
        }
        if (list.getItems().isEmpty()) list.getItems().add("(推送队列为空)");
        showListDialog("推送队列", list);
    }

    private void openFunctionSwitches() {
        Database db = Database.get();
        if (db == null) return;
        String sn = curSn();
        VBox box = new VBox(6);
        box.setPadding(new Insets(10));
        String[][] rows = {
                {"aiLock", "AI问答锁定"}, {"aiStatus", "AI问答状态"},
                {"wordCutLock", "千词斩锁定"}, {"wordCutStatus", "千词斩状态"},
                {"memoryLock", "记忆练习锁定"}, {"memoryStatus", "记忆练习状态"},
                {"focusLock", "专注练习锁定"}, {"focusStatus", "专注练习状态"},
                {"arithmeticLock", "口算练习锁定"}, {"arithmeticStatus", "口算练习状态"},
                {"themeLock", "主题模式锁定"}, {"themeInterestModeStatus", "兴趣模式状态"},
        };
        List<TextField> fields = new ArrayList<>();
        for (String[] row : rows) {
            int cur = parseInt(db.getDeviceConfig(sn, row[0]), 0);
            TextField tf = new TextField(String.valueOf(cur));
            tf.setPrefWidth(60);
            fields.add(tf);
            HBox hb = new HBox(8, new Label(row[1] + " (0/1):"), tf);
            hb.setAlignment(Pos.CENTER_LEFT);
            box.getChildren().add(hb);
        }
        Dialog<Void> d = valueDialog("功能开关管理", box);
        d.setResultConverter(btn -> {
            if (btn == ButtonType.OK) {
                for (int i = 0; i < rows.length; i++) {
                    db.setDeviceConfig(sn, rows[i][0], String.valueOf(parseInt(fields.get(i).getText(), 0)));
                }
                logLine("已保存功能开关 → " + sn + "，学习机请求 /wms/function/info 即生效");
            }
            return null;
        });
        d.showAndWait();
    }

    private void openFirmwareConfig() {
        Database db = Database.get();
        if (db == null) return;
        String sn = curSn();
        Prefs p = Prefs.get();
        TextField tfVer = new TextField(cfgOr(db, sn, "ver", p.getFirmwareVersion()));
        TextField tfForce = new TextField(cfgOr(db, sn, "force", "0"));
        TextField tfInfo = new TextField(cfgOr(db, sn, "firmInfo", ""));
        TextField tfGame = new TextField(cfgOr(db, sn, "gameInfo", ""));
        GridPane grid = new GridPane();
        grid.setHgap(10); grid.setVgap(8); grid.setPadding(new Insets(12));
        grid.add(new Label("固件版本(ver)"), 0, 0);    grid.add(tfVer, 1, 0);
        grid.add(new Label("强制升级(force)"), 0, 1);  grid.add(tfForce, 1, 1);
        grid.add(new Label("固件说明(firmInfo)"), 0, 2); grid.add(tfInfo, 1, 2);
        grid.add(new Label("游戏说明(gameInfo)"), 0, 3); grid.add(tfGame, 1, 3);
        Dialog<Void> d = valueDialog("固件配置", grid);
        d.setResultConverter(btn -> {
            if (btn == ButtonType.OK) {
                db.setDeviceConfig(sn, "ver", tfVer.getText().trim());
                db.setDeviceConfig(sn, "force", tfForce.getText().trim());
                db.setDeviceConfig(sn, "firmInfo", tfInfo.getText().trim());
                db.setDeviceConfig(sn, "gameInfo", tfGame.getText().trim());
                logLine("已保存固件配置 → " + sn + " (ver=" + tfVer.getText().trim() + ")");
            }
            return null;
        });
        d.showAndWait();
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private Dialog<Void> valueDialog(String title, Node content) {
        Dialog<Void> d = new Dialog<>();
        d.setTitle(title);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        d.getDialogPane().setContent(content);
        return d;
    }

    private void showListDialog(String title, ListView<String> list) {
        list.setPrefHeight(360);
        list.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.SINGLE);
        showNodeDialog(title, list);
    }

    private void showNodeDialog(String title, Node node) {
        Dialog<Void> d = new Dialog<>();
        d.setTitle(title);
        d.getDialogPane().getButtonTypes().addAll(ButtonType.CLOSE);
        d.getDialogPane().setContent(node);
        d.setResultConverter(btn -> null);
        d.showAndWait();
    }

    private void showInfo(String msg) {
        Alert a = new Alert(Alert.AlertType.INFORMATION, msg, ButtonType.OK);
        a.setHeaderText(null);
        a.showAndWait();
    }

    private static String cfgOr(Database db, String sn, String key, String def) {
        String v = db.getDeviceConfig(sn, key);
        return v == null ? def : v;
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static int nz(Integer v) { return v == null ? 0 : v; }
    private static boolean blank(String s) { return s == null || s.trim().isEmpty(); }
}
