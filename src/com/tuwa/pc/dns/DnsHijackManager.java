package com.tuwa.pc.dns;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 【v2.4】网卡层 DNS 劫持引擎（DnsHijack.exe）的生命周期管理。
 *
 * <p>为什么需要它：主程序自带的 DnsServer 是 socket 层监听，而 Windows 移动热点的
 * ICS 会把学习机发往固件硬编码 DNS（223.5.5.5）的查询经 NAT 直接转公网，
 * 根本不进本机 socket，导致 socket 层劫持不到。DnsHijack 用 Npcap 在网卡层
 * 混杂抓包并伪造 DNS 应答，绕开 ICS NAT——已实测是唯一可靠的劫持方式。</p>
 *
 * <p>集成策略：服务启动成功后自动拉起本 exe（须在 HTTP 服务起来之后，让学习机
 * 重新联网时的 DNS 查询能被抓到）；停止服务时自动结束。子进程 stdout 逐行
 * 转发到主程序日志区，无黑窗口（启动器用 javaw.exe，子进程不新建控制台）。</p>
 */
public final class DnsHijackManager {

    private Process process;
    private Thread readerThread;
    private volatile boolean stopping = false;

    private final File appDir;
    private final Consumer<String> logSink;
    /** 【v2.6】网卡层发现的学习机 TCP 目标（公网IP:端口），交给 TcpTakeover 接管 80。 */
    private final Consumer<String> tcpTargetSink;

    /**
     * 【v2.14.6】学习机→公网目标的连接日志。历史上 DnsHijack 输出 {@code [连接]}，
     * v2.7 起 TCP 代理改输出 {@code [TCP代理] ... → IP:80 已应答SYN-ACK}，
     * 旧正则只匹配 {@code [连接]}，导致 tcpTargetSink 从未收到任何目标 IP——
     * TcpTakeover 因此从未被驱动过（路由层接管一直是死代码）。这里两种前缀都匹配。
     */
    private static final Pattern CONN_LINE = Pattern.compile(
            "\\[(?:连接|TCP代理)\\]\\s+[\\d.]+\\s+→\\s+([\\d.]+):(\\d+)");
    /**
     * 【v2.14.1】TCP 代理日志行：[TCP代理] 192.168.137.103 → 39.107.79.193:80  已应答SYN-ACK...
     * 目标 IP 就是学习机要连的官方服务器地址，用它来动态补防火墙阻断规则。
     */
    private static final Pattern TCP_TARGET_LINE = Pattern.compile(
            "\\[TCP代理\\]\\s+[\\d.]+\\s+→\\s+([\\d.]+):(\\d+)");

    public DnsHijackManager(File appDir, Consumer<String> logSink) {
        this(appDir, logSink, null);
    }

    public DnsHijackManager(File appDir, Consumer<String> logSink, Consumer<String> tcpTargetSink) {
        this.appDir = appDir;
        this.logSink = logSink;
        this.tcpTargetSink = tcpTargetSink;
    }

    /** exe 路径：优先应用目录，其次工作目录。 */
    private File exeFile() {
        File f = new File(appDir, "DnsHijack.exe");
        if (f.exists()) return f;
        return new File("DnsHijack.exe");
    }

    public boolean isAvailable() {
        return exeFile().exists();
    }

    public boolean isRunning() {
        return process != null && process.isAlive();
    }

    /** 启动劫持引擎。hotspotIp 为热点网关 IP（如 192.168.137.1）。 */
    public synchronized boolean start(String hotspotIp) {
        if (isRunning()) return true;
        File exe = exeFile();
        if (!exe.exists()) {
            logSink.accept("[DnsHijack] 找不到 DnsHijack.exe —— 网卡层劫持不可用，"
                    + "学习机可能连不上本地服务器。请确认 DnsHijack.exe 与 TuwaServer.exe 在同一目录。");
            return false;
        }
        stopping = false;
        try {
            ProcessBuilder pb = new ProcessBuilder(exe.getAbsolutePath(), hotspotIp);
            pb.directory(appDir);
            // 不重定向 stdin/error 到同一管道之外；stderr 也并入 stdout 一起读
            pb.redirectErrorStream(true);
            process = pb.start();

            final InputStream is = process.getInputStream();
            readerThread = new Thread(() -> {
                // DnsHijack.exe 源码为 UTF-8，中文字面量（[劫持]/[连接]）以 UTF-8 字节输出，
                // printf 原样写到 stdout，故用 UTF-8 解码；域名/IP 为 ASCII 不受影响。
                Charset utf8 = Charset.forName("UTF-8");
                try (BufferedReader r = new BufferedReader(new InputStreamReader(is, utf8))) {
                    String line;
                    while (!stopping && (line = r.readLine()) != null) {
                        if (line.trim().isEmpty()) continue;
                        final String out = line;
                        logSink.accept("[DnsHijack] " + out);
                        // 【v2.6】从连接日志提取公网目标，交给 TcpTakeover 接管 80 端口
                        if (tcpTargetSink != null) {
                            Matcher m = CONN_LINE.matcher(out);
                            if (m.find()) {
                                tcpTargetSink.accept(m.group(1) + ":" + m.group(2));
                            }
                        }
                        // 【v2.14.1】学习机连向哪个公网 IP，就为哪个 IP 补一条入站阻断规则。
                        // 真实服务器若同时应答，会与网卡层伪造的 SYN-ACK 竞争，
                        // 抢先到达的那个 SYN-ACK 会把学习机的连接带到官方服务器去。
                        // 注意：这是"事后补规则"，只能对后续连接生效；
                        // 第一次连接必须靠启动时预建的规则兜住（见 WinNet.preblockOfficialIps）。
                        Matcher tm = TCP_TARGET_LINE.matcher(out);
                        if (tm.find() && "80".equals(tm.group(2))) {
                            String targetIp = tm.group(1);
                            if (WinNet.ensureBlockIpRule(targetIp)) {
                                logSink.accept("[DnsHijack] 已阻断官方服务器回包 " + targetIp + ":80（后续连接生效）");
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }, "dnshijack-reader");
            readerThread.setDaemon(true);
            readerThread.start();

            logSink.accept("[DnsHijack] 已启动网卡层 DNS 劫持引擎（热点 " + hotspotIp
                    + "）。依赖 Npcap 的 wpcap.dll，若未安装将自动退出。");
            return true;
        } catch (Exception e) {
            logSink.accept("[DnsHijack] 启动失败: " + e);
            return false;
        }
    }

    /** 停止劫持引擎。 */
    public synchronized void stop() {
        stopping = true;
        Process p = process;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException e) {
                p.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
        process = null;
        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
        logSink.accept("[DnsHijack] 已停止网卡层劫持引擎");
    }
}
