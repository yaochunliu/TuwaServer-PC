package com.tuwa.pc.dns;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * 【v2.6】公网 TCP 目标接管 —— 解决"学习机用缓存的公网 IP 直连、DNS 劫持管不到"的问题。
 *
 * <p>背景：学习机缓存了官方服务器 IP（如 39.107.79.193:80、120.232.129.89:80），
 * 开机后直连公网，根本不发 DNS 查询，所以 DNS 劫持无从下手。日志里那些
 * "[连接] 192.168.137.x → 公网IP:80" 就是这类请求。</p>
 *
 * <p>原理：本机就是热点网关，学习机所有出网流量都经过本机。DnsHijack 在网卡层
 * 已经能发现学习机连接的目标公网 IP。本类把这些公网 IP 接管为本机地址——
 * 绑到 KM-TEST 环回网卡作为 secondary IP，并开启热点网卡的弱主机收发
 * （weakhostreceive / weakhostsend）。这样学习机重连该 IP 时，包在 Windows
 * 路由层被本地交付给 HTTP 服务（监听 0.0.0.0:80），回包源 IP 天然就是该公网 IP，
 * 四元组完全匹配，无需改写任何数据包，也没有 RST 竞争。</p>
 *
 * <p>只接管 80 端口的目标 IP；私网/回环地址一律忽略。443 目标不会主动接管。</p>
 */
public final class TcpTakeover {

    private final Set<String> takenOver = Collections.synchronizedSet(new LinkedHashSet<String>());
    private final Consumer<String> log;
    private final String hotspotIp;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tcp-takeover");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean weakHostOn = false;
    private volatile boolean running = false;

    public TcpTakeover(String hotspotIp, Consumer<String> log) {
        this.hotspotIp = hotspotIp;
        this.log = log;
    }

    /** 服务启动后调用：开启弱主机收发。 */
    public synchronized void start() {
        if (!WinNet.isWindows()) return;
        if (running) return;
        running = true;
        executor.execute(() -> {
            enableWeakHost(true);
            weakHostOn = true;
            log.accept("[TCP接管] 已开启热点网卡弱主机收发，公网 IP 可被本地接管");
        });
    }

    /**
     * 【v2.14.6】启动时预绑定已知官方 IP —— 对标安卓 TUN 的"预置路由"。
     *
     * <p>不再等 DnsHijack 抓到连接才动态接管（那样首次连接仍会走公网）。
     * 把静态列表里的官方 IP 一次性绑到 KM-TEST 环回网卡，学习机开机后
     * 缓存的这些 IP 直连时，包在 Windows 路由层就被本机协议栈接住，交给
     * 0.0.0.0:80 的本地 HTTP 服务，根本到不了公网，也就没有 SYN-ACK 竞态。</p>
     *
     * <p>异步执行：绑定会起 PowerShell，不能卡住 UI 线程。返回后由日志观察结果。</p>
     */
    public void prebindKnownIps() {
        if (!running) return;
        executor.execute(() -> doPrebindKnownIps());
    }

    private void doPrebindKnownIps() {
        if (!weakHostOn) {
            enableWeakHost(true);
            weakHostOn = true;
        }
        List<String> candidates = new ArrayList<>();
        for (String ip : WinNet.getOfficialServerIps()) {
            if (isPublicIp(ip) && !takenOver.contains(ip)) candidates.add(ip);
        }
        if (candidates.isEmpty()) return;
        List<String> ok = WinNet.addSecondaryIps(null, candidates);
        for (String ip : ok) takenOver.add(ip);
        log.accept("[TCP接管] 已预绑定 " + ok.size() + "/" + candidates.size()
                + " 个已知官方 IP 到本机环回网卡（路由层确定性接管，首次连接不再走公网）");
    }

    /**
     * 发现一个学习机正在连接的目标 IP。异步处理（绑 IP 会起 PowerShell，不能卡抓包日志线程）。
     * @param ip  目标公网 IP
     * @param port 目标端口（仅 80 会被接管）
     */
    public void offer(String ip, int port) {
        if (!running) return;
        if (port != 80) return;
        if (!isPublicIp(ip)) return;
        if (takenOver.contains(ip)) return;
        if (!takenOver.add(ip)) return;  // 抢占式去重，防止并发重复提交
        executor.execute(() -> doTakeover(ip));
    }

    private void doTakeover(String ip) {
        // 弱主机设置可能还在队列里没执行完，等一下
        if (!weakHostOn) {
            enableWeakHost(true);
            weakHostOn = true;
        }
        List<String> ok = WinNet.addSecondaryIps(null, Collections.singletonList(ip));
        if (ok.contains(ip)) {
            log.accept("[TCP接管] " + ip + ":80 → 本地服务器。学习机重连该 IP 时由本地响应"
                    + "（首次连接可能仍走公网，重连即生效）");
        } else {
            log.accept("[TCP接管] " + ip + " 绑定失败: " + WinNet.lastError);
        }
    }

    /**
     * 服务停止：释放接管的 IP，恢复弱主机设置。
     * 同步执行——关闭窗口走 System.exit(0)，异步任务会被打断，必须同步清理，
     * 否则接管的公网 IP 会残留（下次启动 doStartServer 不会清理动态 IP）。
     */
    public synchronized void stop() {
        if (!running) return;
        running = false;
        if (!takenOver.isEmpty()) {
            List<String> ips = new ArrayList<>(takenOver);
            takenOver.clear();
            WinNet.removeSecondaryIps(null, ips);
            log.accept("[TCP接管] 已释放 " + ips.size() + " 个接管 IP");
        }
        if (weakHostOn) {
            enableWeakHost(false);
            weakHostOn = false;
        }
    }

    /**
     * 开关热点网卡的弱主机收发。绑在环回网卡(KM-TEST)的公网 IP 要能从热点网卡
     * 收包/发包，必须开启这两个属性（Windows 默认是强主机模型，会丢弃跨网卡的包）。
     */
    private void enableWeakHost(boolean on) {
        String v = on ? "enabled" : "disabled";
        String iface = WinNet.findInterfaceByIp(hotspotIp);
        if (iface != null && !iface.isEmpty()) {
            runCmd("netsh", "interface", "ipv4", "set", "interface",
                    "\"" + iface + "\"", "weakhostreceive=" + v);
            runCmd("netsh", "interface", "ipv4", "set", "interface",
                    "\"" + iface + "\"", "weakhostsend=" + v);
        } else {
            // 找不到热点网卡名时退回全局设置
            runCmd("netsh", "interface", "ipv4", "set", "global", "weakhostreceive=" + v);
            runCmd("netsh", "interface", "ipv4", "set", "global", "weakhostsend=" + v);
        }
    }

    private static void runCmd(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();  // drain
            p.waitFor();
        } catch (Exception ignored) {
        }
    }

    /** 判断是否公网 IP（排除私网/回环/链路本地/保留地址）。 */
    static boolean isPublicIp(String ip) {
        if (ip == null || ip.isEmpty()) return false;
        String[] p = ip.split("\\.");
        if (p.length != 4) return false;
        int a, b;
        try {
            a = Integer.parseInt(p[0]);
            b = Integer.parseInt(p[1]);
        } catch (Exception e) {
            return false;
        }
        if (a == 10 || a == 127 || a == 0) return false;             // 私网/回环
        if (a == 172 && b >= 16 && b <= 31) return false;           // 私网 172.16-31
        if (a == 192 && b == 168) return false;                     // 私网 192.168
        if (a == 169 && b == 254) return false;                     // 链路本地
        if (a >= 224) return false;                                 // 组播/保留
        return true;
    }
}
