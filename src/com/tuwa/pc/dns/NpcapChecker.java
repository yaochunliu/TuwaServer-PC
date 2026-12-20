package com.tuwa.pc.dns;

import javafx.application.Platform;
import javafx.scene.control.Alert;
import javafx.scene.control.ButtonType;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 检测 Npcap 是否已安装；未安装时提示用户并启动随包附带的最新版安装包。
 * 只在 Windows 上生效，非 Windows 平台静默跳过（开发环境用）。
 */
public final class NpcapChecker {
    private static final String INSTALLER_NAME = "npcap-1.90.exe";

    /** 安装标志：注册表键、系统驱动、系统 DLL（任一存在即视为已安装）。 */
    private static final String[] REG_KEYS = {
            "HKLM\\SOFTWARE\\Npcap",
            "HKLM\\SOFTWARE\\WOW6432Node\\Npcap"
    };

    private NpcapChecker() {}

    /**
     * 启动时的检测入口。检测结果和安装动作都通过 log 回调输出到主程序日志区。
     * 注意：必须在 JavaFX 线程调用（会弹对话框）。
     */
    public static void check(File appDir, Consumer<String> log) {
        if (!isWindows()) {
            log.accept("[Npcap] 非 Windows 平台，跳过检测");
            return;
        }
        boolean installed = isInstalled();
        log.accept("[Npcap] 安装检测: " + (installed ? "已安装，网卡层劫持可用" : "未检测到"));
        if (installed) return;

        File installer = new File(appDir, INSTALLER_NAME);
        if (!installer.isFile()) {
            log.accept("[Npcap] 安装包缺失: " + installer.getAbsolutePath());
            log.accept("[Npcap] 请到 https://npcap.com/ 下载安装后重启本软件");
            return;
        }
        log.accept("[Npcap] 找到安装包: " + installer.getAbsolutePath() + " (" + installer.length() / 1024 + " KB)");

        // 弹确认框（用户可选择稍后，不强制打断）
        Platform.runLater(() -> {
            Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
            alert.setTitle("需要安装 Npcap");
            alert.setHeaderText("网卡层 DNS 劫持依赖 Npcap 驱动");
            alert.setContentText(
                    "未检测到 Npcap。DnsHijack 需要它才能抓包并劫持阅读器的 DNS 查询。\n\n" +
                    "本软件已内置最新版 Npcap " + INSTALLER_NAME + "。\n" +
                    "点「确定」将打开安装程序，请保持默认选项完成安装；\n" +
                    "装完后重启本软件即可（如需，重启一次电脑更稳妥）。\n\n" +
                    "点「取消」则跳过，DNS 劫持将无法工作。");
            Optional<ButtonType> r = alert.showAndWait();
            if (r.isPresent() && r.get() == ButtonType.OK) {
                launchInstaller(installer, log);
            } else {
                log.accept("[Npcap] 用户跳过安装；DNS 劫持将不可用");
            }
        });
    }

    /** 启动安装包。用 rundll32 ShellExecute 触发 UAC 提权。 */
    private static void launchInstaller(File installer, Consumer<String> log) {
        try {
            String abs = installer.getAbsolutePath();
            // rundll32 + ShellExecuteW 以管理员权限启动安装程序（会弹 UAC 让用户确认）
            String cmd = "rundll32 SHELL32.DLL,ShellExec_RunDLL \"" + abs + "\"";
            new ProcessBuilder("cmd", "/c", "start", "", cmd).start();
            log.accept("[Npcap] 已启动安装程序，请在 UAC 弹窗点「是」并保持默认选项安装");
            log.accept("[Npcap] 安装完成后请重启本软件，再点「启动服务」即可自动劫持");
        } catch (Exception e) {
            log.accept("[Npcap] 启动安装程序失败: " + e.getMessage());
            log.accept("[Npcap] 请手动双击运行: " + installer.getAbsolutePath());
        }
    }

    /** 是否已安装：注册表键 / 系统驱动 / 系统 DLL，任一命中即 true。 */
    public static boolean isInstalled() {
        for (String key : REG_KEYS) {
            if (regExists(key)) return true;
        }
        String win = System.getenv("WINDIR");
        if (win == null || win.isEmpty()) win = "C:\\Windows";
        File[] markers = {
                new File(win, "System32\\drivers\\npcap.sys"),
                new File(win, "System32\\wpcap.dll"),
                new File(win, "SysWOW64\\wpcap.dll")
        };
        for (File f : markers) {
            if (f.isFile()) return true;
        }
        return false;
    }

    private static boolean regExists(String key) {
        try {
            Process p = new ProcessBuilder("reg", "query", key).start();
            // 读完输出避免管道阻塞
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), Charset.defaultCharset()))) {
                while (r.readLine() != null) { /* drain */ }
            }
            int code = p.waitFor();
            return code == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isWindows() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase().contains("win");
    }
}
