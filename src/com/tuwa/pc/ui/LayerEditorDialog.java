package com.tuwa.pc.ui;

import com.tuwa.pc.data.BinTcFileParser;
import com.tuwa.pc.data.LayerComposer;
import com.tuwa.pc.data.LayerItem;
import com.tuwa.pc.data.TcFileGenerator;
import javafx.application.Platform;
import javafx.beans.value.ChangeListener;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ChoiceBox;
import javafx.scene.control.ChoiceDialog;
import javafx.scene.control.ColorPicker;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.Slider;
import javafx.scene.control.TextField;
import javafx.scene.control.TextInputDialog;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.stage.FileChooser;
import javafx.stage.Modality;
import javafx.stage.Stage;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 分层图片编辑器（PC 版，对齐安卓端 LayerEditorActivity）：
 * 232×344 画布，可添加图片/文字/符号/图标，拖动、缩放、旋转、翻转、调序，
 * 支持交集/差集布尔运算，完成后合成 1bpp 位图块供 TC 生成器使用。
 */
public final class LayerEditorDialog {

    private static final double SCALE = 2.0;
    private static final String[] EMOJI = {
            "♥", "★", "☀", "☾", "☁", "☂", "✿", "❀", "♫", "♪", "☺", "☻", "☃", "❄", "☆", "●", "◆", "▲", "■", "➤", "✚", "✕"
    };
    private static final String[] ICONS = {"♥", "★", "●", "■", "▲", "◆", "♪", "✚", "✕", "☾", "➤"};
    private static final String[] DITHERS = {"Floyd–Steinberg", "有序抖动 4×4", "有序抖动 8×8"};

    private final Stage owner;
    private final Stage stage;
    private final ObservableList<LayerItem> layers = FXCollections.observableArrayList();
    private final ListView<LayerItem> list = new ListView<LayerItem>(layers);
    private final ImageView preview = new ImageView();
    private final Label status = new Label();
    private final TextField textField = new TextField();
    private final ColorPicker colorPicker = new ColorPicker(Color.BLACK);
    private final Slider scaleSlider = new Slider(0.1, 5.0, 1.0);
    private final Slider rotateSlider = new Slider(-180, 180, 0);
    private final Slider sizeSlider = new Slider(8, 64, 28);
    private final Slider xSlider = new Slider(0, 232, 116);
    private final Slider ySlider = new Slider(0, 344, 172);
    private final ChoiceBox<String> ditherBox = new ChoiceBox<String>(FXCollections.observableArrayList(DITHERS));
    private boolean updating = false;
    private byte[] result;

    private LayerEditorDialog(Stage owner, byte[] initialBlock, int ditherMode) {
        this.owner = owner;
        this.stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(Modality.APPLICATION_MODAL);
        stage.setTitle("图片编辑器 · 232×344");
        if (initialBlock != null) {
            Image img = LayerComposer.bitmapPreview(initialBlock, 1);
            if (img != null) {
                LayerItem item = new LayerItem(img);
                item.scale = 1;
                layers.add(item);
            }
        }
        ditherBox.getSelectionModel().select(Math.max(0, Math.min(2, ditherMode)));
        buildUI();
        syncZ();
        selectFirst();
        refresh();
    }

    /** 打开模态编辑器，返回合成后的位图块（含 8B 头）；取消返回 null。 */
    public static byte[] edit(Stage owner, byte[] initialBlock, int ditherMode) {
        LayerEditorDialog dlg = new LayerEditorDialog(owner, initialBlock, ditherMode);
        dlg.stage.showAndWait();
        return dlg.result;
    }

    private void buildUI() {
        BorderPane root = new BorderPane();
        root.setPadding(new Insets(10));

        preview.setFitWidth(LayerComposer.CANVAS_W * SCALE);
        preview.setFitHeight(LayerComposer.CANVAS_H * SCALE);
        preview.setPreserveRatio(true);
        Rectangle hit = new Rectangle(LayerComposer.CANVAS_W * SCALE, LayerComposer.CANVAS_H * SCALE,
                Color.TRANSPARENT);
        hit.setOnMousePressed(e -> {
            double x = e.getX() / SCALE;
            double y = e.getY() / SCALE;
            LayerItem picked = pickTop(x, y);
            if (picked != null) {
                list.getSelectionModel().select(picked);
                dragOffsetX = picked.cx - x;
                dragOffsetY = picked.cy - y;
            }
        });
        hit.setOnMouseDragged(e -> {
            LayerItem item = selected();
            if (item == null) return;
            item.cx = clamp(e.getX() / SCALE + dragOffsetX, 0, LayerComposer.CANVAS_W);
            item.cy = clamp(e.getY() / SCALE + dragOffsetY, 0, LayerComposer.CANVAS_H);
            refresh();
        });
        StackPane canvasBox = new StackPane(preview, hit);
        canvasBox.setStyle("-fx-background-color: #EFEDE4; -fx-padding: 12;");
        root.setCenter(canvasBox);

        VBox right = new VBox(8);
        right.setPrefWidth(430);
        list.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
        list.setCellFactory(v -> new ListCell<LayerItem>() {
            @Override protected void updateItem(LayerItem item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? "" :
                        (item.typeName() + " · " + item.name + " · " + (int) item.cx + "," + (int) item.cy
                                + " · ×" + String.format("%.1f", item.scale)));
            }
        });
        list.getSelectionModel().selectedItemProperty().addListener((obs, o, n) -> {
            if (n != null) syncControls(n);
            refresh();
        });
        VBox.setVgrow(list, Priority.ALWAYS);
        right.getChildren().add(new Label("元素（顶层在前；可多选做布尔运算）"));
        right.getChildren().add(list);

        HBox addBar = new HBox(6,
                btn("添加图片", e -> addImage()),
                btn("添加文字", e -> addText(false)),
                btn("添加符号", e -> addText(true)),
                btn("添加图标", e -> addIcon()));
        right.getChildren().add(addBar);

        HBox layerBar = new HBox(6,
                btn("上移", e -> move(true)), btn("下移", e -> move(false)),
                btn("置顶", e -> zTop()), btn("置底", e -> zBottom()),
                btn("翻转H", e -> flip(true)), btn("翻转V", e -> flip(false)),
                btn("删除", e -> removeSelected()));
        right.getChildren().add(layerBar);

        HBox boolBar = new HBox(6,
                btn("交集 A∩B", e -> boolOp(0)),
                btn("差集 A-B", e -> boolOp(1)),
                btn("差集 B-A", e -> boolOp(2)));
        right.getChildren().add(boolBar);

        right.getChildren().add(controlRow("内容", textField));
        textField.textProperty().addListener((obs, o, n) -> {
            LayerItem item = selected();
            if (item != null && !updating) { item.text = n; refresh(); }
        });
        right.getChildren().add(controlRow("颜色", colorPicker));
        colorPicker.valueProperty().addListener((obs, o, n) -> {
            LayerItem item = selected();
            if (item != null && !updating) {
                item.color = ((int) (n.getOpacity() * 255) << 24)
                        | ((int) (n.getRed() * 255) << 16)
                        | ((int) (n.getGreen() * 255) << 8)
                        | (int) (n.getBlue() * 255);
                refresh();
            }
        });
        scaleSlider.valueProperty().addListener((obs, o, n) -> selectedScale(n.doubleValue()));
        rotateSlider.valueProperty().addListener((obs, o, n) -> selectedRotate(n.doubleValue()));
        sizeSlider.valueProperty().addListener((obs, o, n) -> selectedSize(n.doubleValue()));
        xSlider.valueProperty().addListener((obs, o, n) -> selectedX(n.doubleValue()));
        ySlider.valueProperty().addListener((obs, o, n) -> selectedY(n.doubleValue()));
        right.getChildren().add(controlRow("缩放", sliderNode(scaleSlider)));
        right.getChildren().add(controlRow("旋转", sliderNode(rotateSlider)));
        right.getChildren().add(controlRow("字号", sliderNode(sizeSlider)));
        right.getChildren().add(controlRow("X", sliderNode(xSlider)));
        right.getChildren().add(controlRow("Y", sliderNode(ySlider)));

        HBox ditherBar = new HBox(6, new Label("抖动方式:"), ditherBox,
                btn("预览抖动", e -> previewDithered()));
        ditherBar.setAlignment(Pos.CENTER_LEFT);
        right.getChildren().add(ditherBar);

        HBox bottom = new HBox(8,
                btn("完成并返回位图", e -> done()),
                btn("取消", e -> { result = null; stage.close(); }));
        status.setStyle("-fx-text-fill: #666;");
        VBox bottomBox = new VBox(6, status, bottom);
        right.getChildren().add(bottomBox);

        root.setRight(right);
        stage.setScene(new javafx.scene.Scene(root, 1060, 780));
    }

    private double dragOffsetX, dragOffsetY;

    private static Node controlRow(String label, Node node) {
        HBox box = new HBox(6, new Label(label), node);
        box.setAlignment(Pos.CENTER_LEFT);
        return box;
    }

    private static Node sliderNode(Slider slider) {
        slider.setPrefWidth(180);
        return new HBox(6, slider);
    }

    private static Button btn(String text, javafx.event.EventHandler<javafx.event.ActionEvent> h) {
        Button b = new Button(text);
        b.setOnAction(h);
        return b;
    }

    private LayerItem selected() {
        return list.getSelectionModel().getSelectedItem();
    }

    private void selectFirst() {
        if (!layers.isEmpty()) list.getSelectionModel().select(0);
    }

    private LayerItem pickTop(double x, double y) {
        List<LayerItem> sorted = new ArrayList<LayerItem>(layers);
        sorted.sort((a, b) -> Integer.compare(b.zIndex, a.zIndex));
        for (LayerItem item : sorted) {
            if (LayerComposer.hitTest(item, x, y)) return item;
        }
        return null;
    }

    private void addImage() {
        FileChooser fc = new FileChooser();
        fc.setTitle("选择图片");
        fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("图片", "*.png", "*.jpg", "*.jpeg", "*.bmp", "*.gif"));
        File f = fc.showOpenDialog(stage);
        if (f == null) return;
        try {
            Image img = new Image(f.toURI().toString());
            if (img.isError() || img.getWidth() <= 0) throw new IllegalStateException("无法解码");
            LayerItem item = new LayerItem(img);
            layers.add(item);
            syncZ();
            list.getSelectionModel().select(item);
            refresh();
        } catch (Exception e) {
            alert("读取失败", e.getMessage());
        }
    }

    private void addText(boolean emoji) {
        if (emoji) {
            ChoiceDialog<String> d = new ChoiceDialog<String>(EMOJI[0], FXCollections.observableArrayList(EMOJI));
            d.initOwner(stage);
            d.setTitle("选择符号");
            d.setHeaderText("Emoji / 符号");
            d.showAndWait().ifPresent(s -> {
                LayerItem item = new LayerItem(LayerItem.TYPE_EMOJI, s);
                layers.add(item); syncZ(); list.getSelectionModel().select(item); refresh();
            });
            return;
        }
        TextInputDialog d = new TextInputDialog("文字");
        d.initOwner(stage);
        d.setTitle("添加文字");
        d.setHeaderText("输入要叠加的文字");
        d.showAndWait().ifPresent(s -> {
            if (s.trim().isEmpty()) return;
            LayerItem item = new LayerItem(LayerItem.TYPE_TEXT, s);
            layers.add(item); syncZ(); list.getSelectionModel().select(item); refresh();
        });
    }

    private void addIcon() {
        ChoiceDialog<String> d = new ChoiceDialog<String>(ICONS[0], FXCollections.observableArrayList(ICONS));
        d.initOwner(stage);
        d.setTitle("选择图标");
        d.setHeaderText("黑白图标（生成 1bpp 更清晰）");
        d.showAndWait().ifPresent(s -> {
            LayerItem item = new LayerItem(LayerItem.TYPE_ICON, s);
            layers.add(item); syncZ(); list.getSelectionModel().select(item); refresh();
        });
    }

    private void move(boolean up) {
        LayerItem item = selected();
        if (item == null) return;
        int i = layers.indexOf(item);
        int j = up ? i + 1 : i - 1;
        if (j < 0 || j >= layers.size()) return;
        layers.remove(i);
        layers.add(j, item);
        syncZ();
        list.getSelectionModel().select(item);
        refresh();
    }

    private void zTop() {
        LayerItem item = selected();
        if (item == null) return;
        layers.remove(item);
        layers.add(item);
        syncZ();
        list.getSelectionModel().select(item);
        refresh();
    }

    private void zBottom() {
        LayerItem item = selected();
        if (item == null) return;
        layers.remove(item);
        layers.add(0, item);
        syncZ();
        list.getSelectionModel().select(item);
        refresh();
    }

    private void flip(boolean horizontal) {
        LayerItem item = selected();
        if (item == null) return;
        if (horizontal) item.flipH = !item.flipH;
        else item.flipV = !item.flipV;
        refresh();
    }

    private void removeSelected() {
        LayerItem item = selected();
        if (item == null) return;
        layers.remove(item);
        syncZ();
        refresh();
    }

    private void boolOp(int mode) {
        ObservableList<LayerItem> sel = list.getSelectionModel().getSelectedItems();
        if (sel.size() != 2) {
            alert("提示", "请在元素列表中恰好选中两个图层（Ctrl/Shift 多选）");
            return;
        }
        LayerItem res = LayerComposer.booleanOp(sel.get(0), sel.get(1), mode);
        if (res == null) return;
        layers.add(res);
        syncZ();
        list.getSelectionModel().select(res);
        refresh();
    }

    private void previewDithered() {
        byte[] block = LayerComposer.composeToBitmapBlock(layers, ditherBox.getSelectionModel().getSelectedIndex());
        Image img = LayerComposer.bitmapPreview(block, 2);
        if (img == null) return;
        Stage p = new Stage();
        p.initOwner(stage);
        p.setTitle("抖动预览（最终写入设备的效果）");
        StackPane root = new StackPane(new ImageView(img));
        root.setPadding(new Insets(12));
        p.setScene(new javafx.scene.Scene(root, (int) img.getWidth() + 32, (int) img.getHeight() + 40));
        p.show();
    }

    private void done() {
        if (layers.isEmpty()) {
            alert("提示", "画布为空");
            return;
        }
        result = LayerComposer.composeToBitmapBlock(layers, ditherBox.getSelectionModel().getSelectedIndex());
        stage.close();
    }

    private void syncZ() {
        for (int i = 0; i < layers.size(); i++) layers.get(i).zIndex = i;
    }

    private void syncControls(LayerItem item) {
        updating = true;
        textField.setText(item.text);
        colorPicker.setValue(Color.rgb((item.color >> 16) & 0xFF, (item.color >> 8) & 0xFF, item.color & 0xFF,
                ((item.color >>> 24) & 0xFF) / 255.0));
        scaleSlider.setValue(clamp(item.scale, 0.1, 5.0));
        rotateSlider.setValue(clamp(item.rotation, -180, 180));
        sizeSlider.setValue(clamp(item.fontSize, 8, 64));
        xSlider.setValue(clamp(item.cx, 0, 232));
        ySlider.setValue(clamp(item.cy, 0, 344));
        updating = false;
    }

    private void selectedScale(double v) { LayerItem i = selected(); if (i != null && !updating) { i.scale = v; refresh(); } }
    private void selectedRotate(double v) { LayerItem i = selected(); if (i != null && !updating) { i.rotation = v; refresh(); } }
    private void selectedSize(double v) { LayerItem i = selected(); if (i != null && !updating) { i.fontSize = v; refresh(); } }
    private void selectedX(double v) { LayerItem i = selected(); if (i != null && !updating) { i.cx = v; refresh(); } }
    private void selectedY(double v) { LayerItem i = selected(); if (i != null && !updating) { i.cy = v; refresh(); } }

    private void refresh() {
        try {
            preview.setImage(LayerComposer.composePreview(layers));
        } catch (Exception e) {
            preview.setImage(null);
        }
        LayerItem item = selected();
        status.setText("共 " + layers.size() + " 图层 · 画布 232×344"
                + (item == null ? "" : " · 选中[" + item.name + "] " + (int) item.cx + "," + (int) item.cy
                + " · ×" + String.format("%.1f", item.scale)
                + " · " + (int) item.rotation + "°"));
        list.refresh();
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private void alert(String title, String msg) {
        Alert a = new Alert(Alert.AlertType.INFORMATION);
        a.initOwner(stage);
        a.setTitle(title);
        a.setHeaderText(null);
        a.setContentText(msg == null ? "" : msg);
        a.showAndWait();
    }
}
