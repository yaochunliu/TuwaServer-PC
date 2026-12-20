package com.tuwa.pc.ui;

import javafx.stage.Stage;

import java.io.File;

/**
 * 新建自定义书籍对话框：内部直接复用 {@link CustomBookPane}，
 * 因此与「生成书籍」标签页共享同一套格式/分类选择与逐条填写能力。
 */
public final class CustomBookDialog {

    private CustomBookDialog() {
    }

    public static void show(Stage owner, File booksDir, Runnable onChanged) {
        Stage stage = new Stage();
        stage.initOwner(owner);
        stage.initModality(javafx.stage.Modality.APPLICATION_MODAL);
        stage.setTitle("新建自定义书籍");
        CustomBookPane pane = new CustomBookPane(stage, booksDir, onChanged);
        stage.setScene(new javafx.scene.Scene(pane.build(), 1120, 780));
        stage.showAndWait();
    }
}
