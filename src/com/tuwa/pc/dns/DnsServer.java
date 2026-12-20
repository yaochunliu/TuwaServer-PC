package com.tuwa.pc.dns;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import com.tuwa.pc.data.Prefs;

/**
 * PC 版 DNS 劫持服务器 —— 替代 Android 的 VpnService TUN 层劫持。
 *
 * <h2>两种工作模式</h2>
 * <ul>
 *   <li><b>万能劫持模式</b>（默认，参考 WanNengDns 的做法）：对<b>所有域名的 A 查询</b>
 *       一律返回热点 IP，不挑域名、不转发上游。适合"学习机实际查询的域名不在白名单里"的场景——
 *       无论它查什么都被指回本机。AAAA/其它类型返回空应答。</li>
 *   <li><b>白名单模式</b>：只劫持途蛙域名 + NTP 域名，其余透明转发上游或拒绝。</li>
 * </ul>
 *
 * <h2>协议</h2>
 * UDP 53 与 TCP 53 都监听（参考 WanNengDns 的 UDP+TCP 双协议）。
 * 每个绑定地址各开一组 socket，回包源 IP 即为该地址，从而能伪装成固件指定的 DNS 服务器。
 */
public class DnsServer {

    private static final String TAG = "DnsServer";

    /** 需要劫持到本地的途蛙域名（白名单模式用）。 */
    public static final Set<String> TARGET_DOMAINS = new CopyOnWriteArraySet<>(Arrays.asList(
            "yunstudy.koo6.cn",
            "prod.study.tuwa.starot.com",
            "p.s3.tuwa.starot.com",
            "prod.app.tuwa.starot.com",
            "t.s3.tuwa.starot.com"
    ));

    private static final Set<String> NTP_DOMAINS = new CopyOnWriteArraySet<>(Arrays.asList(
            "ntp.aliyun.com", "time.android.com", "ntp.ubuntu.com", "pool.ntp.org",
            "time.windows.com", "ntp.nict.jp", "cn.ntp.org.cn"
    ));

    private static final Set<String> PASSTHROUGH_DOMAINS = new CopyOnWriteArraySet<>(Arrays.asList(
            "ivs.iflyos.cn"
    ));

    /** 固件硬编码的 DNS 服务器。 */
    public static final List<String> FIRMWARE_DNS = Arrays.asList("223.5.5.5", "223.6.6.6");
    /**
     * 【v1.6】secondary IP 绑定名单：只保留固件真正硬编码的 2 个。
     * <p>v1.4/v1.5 曾绑 8 个公网 DNS（含 8.8.8.8 / 1.1.1.1），这些是 PC 自己常用的
     * 上游 DNS——把它们绑到本机并劫持，既拖慢本机上网，又扩大 ICS 冲突面、停止时难清理。
     * 学习机只认 223.5.5.5 / 223.6.6.6，绑这两个足矣。绝不含上游转发 DNS（119.29.29.29）。</p>
     */
    public static final List<String> TAKEOVER_DNS = Arrays.asList("223.5.5.5", "223.6.6.6");

    /**
     * 【v1.6】停止服务时需要清理的全部 secondary IP。
     * 包含历史版本（v1.4/v1.5）绑过的公网 DNS，避免升级后残留旧 IP
     * （如 8.8.8.8 / 8.8.4.4 / 1.1.1.1）霸占热点网卡。清理是幂等的，不存在就忽略。
     */
    public static final List<String> ALL_TAKEOVER_IPS = Arrays.asList(
            "223.5.5.5", "223.6.6.6", "114.114.114.114", "114.114.115.115",
            "8.8.8.8", "8.8.4.4", "1.1.1.1", "180.76.76.76");

    /** 上游公共 DNS（白名单模式转发用）。严禁使用 223.x（那是本机自己，会死循环）。 */
    private static final InetAddress[] UPSTREAM;
    static {
        InetAddress[] up = new InetAddress[2];
        try { up[0] = InetAddress.getByName("119.29.29.29"); } catch (UnknownHostException e) { up[0] = null; }
        try { up[1] = InetAddress.getByName("8.8.8.8"); } catch (UnknownHostException e) { up[1] = null; }
        UPSTREAM = up;
    }

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ExecutorService pool = Executors.newFixedThreadPool(16, r -> {
        Thread t = new Thread(r, "DnsWorker");
        t.setDaemon(true); // 守护线程：异常退出或 GUI 关闭时不阻塞 JVM
        return t;
    });
    private final List<LogListener> logListeners = new ArrayList<>();
    private final List<DatagramSocket> udpSockets = new CopyOnWriteArrayList<>();
    private final List<ServerSocket> tcpServers = new CopyOnWriteArrayList<>();
    private List<String> lastFailedBinds = new ArrayList<>();
    private int port = 53;

    private boolean allowOtherDomains = true;   // 白名单模式：非劫持域名是否放行
    private boolean universalMode = true;        // 万能劫持模式（默认开）
    private boolean tcpEnabled = true;           // 是否监听 TCP 53

    public interface LogListener {
        void onDnsLog(String srcIp, String domain, String action, String result);
    }

    public void addLogListener(LogListener l) {
        synchronized (logListeners) { logListeners.add(l); }
    }

    private void fireLog(String srcIp, String domain, String action, String result) {
        synchronized (logListeners) {
            for (LogListener l : logListeners) {
                try { l.onDnsLog(srcIp, domain, action, result); } catch (Exception ignored) { }
            }
        }
    }

    public boolean isRunning() { return running.get(); }
    public void setAllowOtherDomains(boolean allow) { this.allowOtherDomains = allow; }
    public void setUniversalMode(boolean v) { this.universalMode = v; }
    public boolean isUniversalMode() { return universalMode; }
    public void setTcpEnabled(boolean v) { this.tcpEnabled = v; }

    public List<String> bindAddresses() {
        List<String> r = new ArrayList<>();
        for (DatagramSocket s : udpSockets) r.add(s.getLocalAddress().getHostAddress() + ":" + s.getLocalPort());
        return r;
    }

    public List<String> tcpBindAddresses() {
        List<String> r = new ArrayList<>();
        for (ServerSocket s : tcpServers) r.add(s.getInetAddress().getHostAddress() + ":" + s.getLocalPort());
        return r;
    }

    public List<String> failedBinds() { return new ArrayList<>(lastFailedBinds); }

    /** 兼容旧路径：监听所有接口（仅用于测试）。 */
    public boolean start(int port) {
        try {
            return start(Arrays.asList(InetAddress.getByName("0.0.0.0")), port);
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** 按地址列表分别绑定 socket（UDP + 可选 TCP），每个地址一个监听线程。 */
    public boolean start(List<InetAddress> bindAddrs, int port) {
        this.port = port;
        running.set(true); // 必须在启动监听线程前置位，否则线程首轮即退出
        List<String> failed = new ArrayList<>();
        lastFailedBinds = failed;

        for (InetAddress addr : bindAddrs) {
            // ---- UDP 53 ----
            try {
                DatagramSocket s = new DatagramSocket(new InetSocketAddress(addr, port));
                s.setReuseAddress(true);
                s.setReceiveBufferSize(1 << 20);
                s.setSendBufferSize(1 << 20);
                udpSockets.add(s);
                Thread t = new Thread(() -> udpLoop(s), "DnsUDP-" + addr.getHostAddress());
                t.setDaemon(true);
                t.start();
            } catch (SocketException e) {
                failed.add("UDP " + addr.getHostAddress() + " (" + e.getMessage() + ")");
            }
            // ---- TCP 53 ----
            if (tcpEnabled) {
                try {
                    ServerSocket ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(addr, port), 128);
                    tcpServers.add(ss);
                    Thread t = new Thread(() -> tcpLoop(ss), "DnsTCP-" + addr.getHostAddress());
                    t.setDaemon(true);
                    t.start();
                } catch (IOException e) {
                    failed.add("TCP " + addr.getHostAddress() + " (" + e.getMessage() + ")");
                }
            }
        }

        if (udpSockets.isEmpty()) {
            System.err.println("[" + TAG + "] DNS 启动失败：所有 UDP 地址绑定失败 " + failed);
            System.err.println("[提示] 端口 53 需要管理员权限；223.x 需先用 WinNet 绑为 secondary IP");
            running.set(false);
            return false;
        }
        if (!failed.isEmpty()) {
            System.err.println("[" + TAG + "] 部分地址未绑定：" + failed + "（其它地址正常工作）");
        }
        return true;
    }

    public void stop() {
        running.set(false);
        for (DatagramSocket s : udpSockets) { try { s.close(); } catch (Exception ignored) { } }
        udpSockets.clear();
        for (ServerSocket s : tcpServers) { try { s.close(); } catch (Exception ignored) { } }
        tcpServers.clear();
        pool.shutdownNow();
    }

    // ------------------------------------------------------------------ UDP
    private void udpLoop(DatagramSocket sock) {
        byte[] buf = new byte[4096];
        while (running.get()) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                sock.receive(packet);
                byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
                String srcIp = packet.getAddress().getHostAddress();
                DatagramPacket reply = new DatagramPacket(new byte[0], 0, packet.getAddress(), packet.getPort());
                final DatagramSocket ls = sock;
                pool.execute(() -> {
                    byte[] resp = processQuery(data, srcIp, "UDP");
                    if (resp != null) send(resp, reply, ls);
                });
            } catch (IOException e) {
                if (!running.get()) break;
            } catch (Exception ignored) {
            }
        }
    }

    private void send(byte[] resp, DatagramPacket replyPacket, DatagramSocket listenSock) {
        try {
            replyPacket.setData(resp);
            listenSock.send(replyPacket);
        } catch (IOException ignored) {
        }
    }

    // ------------------------------------------------------------------ TCP
    private void tcpLoop(ServerSocket ss) {
        while (running.get()) {
            try {
                Socket client = ss.accept();
                pool.execute(() -> handleTcpClient(client));
            } catch (IOException e) {
                if (!running.get()) break;
            } catch (Exception ignored) {
            }
        }
    }

    /** DNS over TCP：2 字节长度前缀 + 报文。 */
    private void handleTcpClient(Socket client) {
        try {
            client.setSoTimeout(5000);
            DataInputStream in = new DataInputStream(client.getInputStream());
            int len = in.readUnsignedShort();
            if (len <= 0 || len > 65535) return;
            byte[] req = new byte[len];
            in.readFully(req);
            String srcIp = client.getInetAddress().getHostAddress();
            byte[] resp = processQuery(req, srcIp, "TCP");
            if (resp != null) {
                DataOutputStream out = new DataOutputStream(client.getOutputStream());
                out.writeShort(resp.length);
                out.write(resp);
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            try { client.close(); } catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------------ 查询处理
    private byte[] processQuery(byte[] request, String srcIp, String proto) {
        try {
            String domain = parseQueryDomain(request);
            if (domain == null || domain.isEmpty()) return null;
            String lower = normalize(domain);
            String hijackIp = Prefs.get() != null ? Prefs.get().getHotspotIp() : "192.168.137.1";

            // ===== 【v1.6 关键】本机查询一律放行到真实上游，保证 PC 自身上网不受影响 =====
            // 只有一块 WiFi 同时上网+开热点时，DNS 接管 IP 绑在上网网卡上，本机系统 DNS
            // 若指向 223.5.5.5，查询会打到本服务。若不区分来源就劫持，本机将解析到热点 IP
            // 而断网（v1.5 的症状）。这里按来源 IP 判定：非热点网段的查询 = 本机发出，
            // 直接转发上游；只有热点网段（学习机）的查询才进入下面的劫持逻辑。
            if (isLocalQuery(srcIp)) {
                byte[] up = queryUpstream(request);
                if (up != null) {
                    fireLog(srcIp, domain, "本机·放行上游", "上游");
                    return up;
                }
                fireLog(srcIp, domain, "本机·上游失败", "REFUSED");
                return buildRefused(request);
            }

            // ===== 万能劫持模式：所有 A/ANY 查询都指向热点 IP =====
            if (universalMode) {
                int qclass = parseQueryClass(request);
                int qtype = parseQueryType(request);
                if (qclass != 1 && qclass != 255) {
                    fireLog(srcIp, domain, "万能·非IN类", "-");
                    return buildNoData(request);
                }
                if (qtype == 1 || qtype == 255) { // A / ANY
                    fireLog(srcIp, domain, "万能劫持A", hijackIp);
                    return buildResponse(request, hijackIp);
                }
                fireLog(srcIp, domain, "万能·空应答", "-" + qtype);
                return buildNoData(request);
            }

            // ===== 白名单模式（原有逻辑）=====
            if (TARGET_DOMAINS.contains(lower) || isSubdomainOf(lower, TARGET_DOMAINS)) {
                fireLog(srcIp, domain, "劫持", hijackIp);
                return buildResponse(request, hijackIp);
            }
            if (NTP_DOMAINS.contains(lower) || isSubdomainOf(lower, NTP_DOMAINS)) {
                fireLog(srcIp, domain, "NTP劫持", hijackIp);
                return buildResponse(request, hijackIp);
            }
            if (PASSTHROUGH_DOMAINS.contains(lower) || isSubdomainOf(lower, PASSTHROUGH_DOMAINS)) {
                byte[] up = queryUpstream(request);
                if (up != null) { fireLog(srcIp, domain, "放行", "上游"); return up; }
                fireLog(srcIp, domain, "放行失败→本机", hijackIp);
                return buildResponse(request, hijackIp);
            }
            if (allowOtherDomains) {
                byte[] up = queryUpstream(request);
                if (up != null) { fireLog(srcIp, domain, "放行", "上游"); return up; }
                fireLog(srcIp, domain, "上行失败", "REFUSED");
                return buildRefused(request);
            }
            fireLog(srcIp, domain, "拒绝", "REFUSED");
            return buildRefused(request);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 【v1.6】判断查询是否来自本机（应当放行、不劫持）。
     * <p>热点网段（hotspotIp 的 /24）内的源 IP = 连热点的学习机，需要劫持；
     * 其余源 IP（127.0.0.1、本机物理网卡 IP、169.254 链路本地）都视为本机自身查询，
     * 必须转发到真实上游，否则单 WiFi 场景下本机 DNS 被劫持到热点 IP 而断网。</p>
     */
    private boolean isLocalQuery(String srcIp) {
        if (srcIp == null) return true;
        String hotspot = Prefs.get() != null ? Prefs.get().getHotspotIp() : "192.168.137.1";
        String[] h = hotspot.split("\\.");
        String[] s = srcIp.split("\\.");
        if (h.length == 4 && s.length == 4) {
            // 同一 /24 网段：视为热点客户端（学习机），需要劫持
            if (h[0].equals(s[0]) && h[1].equals(s[1]) && h[2].equals(s[2])) return false;
        }
        // 127.* / 169.254.* / 0.0.0.0 明确是本机
        if (srcIp.startsWith("127.") || srcIp.startsWith("169.254.") || srcIp.equals("0.0.0.0")) return true;
        // 其它网段也算本机侧（PC 物理网卡 IP），放行
        return true;
    }

    /** 查询上游 DNS，返回原始应答字节；失败返回 null。 */
    private byte[] queryUpstream(byte[] request) {
        for (InetAddress ns : UPSTREAM) {
            if (ns == null) continue;
            try (DatagramSocket fwd = new DatagramSocket()) {
                fwd.setSoTimeout(2500);
                fwd.connect(ns, 53);
                fwd.send(new DatagramPacket(request, request.length));
                byte[] buf = new byte[4096];
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                fwd.receive(r);
                byte[] resp = Arrays.copyOf(r.getData(), r.getLength());
                if (resp.length >= 12) return resp;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 报文工具
    private static String normalize(String domain) {
        String s = domain.toLowerCase(Locale.ROOT).trim();
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static boolean isSubdomainOf(String domain, Set<String> set) {
        for (String d : set) if (domain.endsWith("." + d)) return true;
        return false;
    }

    /** QNAME 中结束 0 字节的偏移（找不到返回 -1）。 */
    private static int nameEnd(byte[] data) {
        int pos = 12;
        while (pos < data.length) {
            int len = data[pos] & 0xFF;
            if (len == 0) return pos;
            if ((len & 0xC0) == 0xC0) return -1; // 压缩指针
            pos += len + 1;
        }
        return -1;
    }

    /** Question 段总长度（从偏移 12 起），即 nameEnd + 1(结束0) + 4(TYPE+CLASS) - 12。 */
    private static int questionLen(byte[] data) {
        int ne = nameEnd(data);
        if (ne < 0) return -1;
        return (ne + 5) - 12;
    }

    /** 从 DNS 查询报文提取域名。 */
    public static String parseQueryDomain(byte[] data) {
        if (data.length < 12) return null;
        if ((data[2] & 0x80) != 0) return null; // 非查询
        StringBuilder sb = new StringBuilder();
        int pos = 12;
        while (pos < data.length) {
            int len = data[pos] & 0xFF;
            if (len == 0) break;
            if (sb.length() > 0) sb.append('.');
            if ((len & 0xC0) == 0xC0) break;
            int end = pos + len + 1;
            if (end > data.length) break;
            sb.append(new String(data, pos + 1, len, StandardCharsets.UTF_8));
            pos = end;
        }
        return sb.toString();
    }

    /** QTYPE（A=1, AAAA=28, ANY=255）。 */
    public static int parseQueryType(byte[] data) {
        int ne = nameEnd(data);
        if (ne < 0 || ne + 3 > data.length) return -1;
        return ((data[ne + 1] & 0xFF) << 8) | (data[ne + 2] & 0xFF);
    }

    /** QCLASS（IN=1, ANY=255）。 */
    public static int parseQueryClass(byte[] data) {
        int ne = nameEnd(data);
        if (ne < 0 || ne + 5 > data.length) return -1;
        return ((data[ne + 3] & 0xFF) << 8) | (data[ne + 4] & 0xFF);
    }

    /** 构造 DNS 响应：复制问题区 + 追加一条 A 记录。 */
    public static byte[] buildResponse(byte[] request, String ip) {
        try {
            int qlen = questionLen(request);
            if (qlen < 0) qlen = 0;
            int qEnd = 12 + qlen;
            if (qEnd > request.length) qEnd = request.length;

            byte[] resp = Arrays.copyOf(request, qEnd + 16);
            resp[2] = (byte) ((request[2] & 0x01) | 0x84); // QR=1, AA=1, 保留 RD
            resp[3] = (byte) ((request[3] & 0x20) | 0x80); // RA=1
            resp[6] = 0;
            resp[7] = 1; // ANCOUNT = 1

            int p = qEnd;
            resp[p++] = (byte) 0xC0;
            resp[p++] = 0x0C;             // NAME 压缩指针 → 问题区域名
            resp[p++] = 0; resp[p++] = 1; // TYPE = A
            resp[p++] = 0; resp[p++] = 1; // CLASS = IN
            resp[p++] = 0; resp[p++] = 0; resp[p++] = 0; resp[p++] = 60; // TTL = 60
            resp[p++] = 0; resp[p++] = 4; // RDLENGTH = 4
            String[] parts = ip.split("\\.");
            if (parts.length == 4) {
                for (String part : parts) resp[p++] = (byte) (Integer.parseInt(part.trim()) & 0xFF);
            } else {
                resp[p - 4] = (byte) 192; resp[p - 3] = (byte) 168;
                resp[p - 2] = (byte) 137; resp[p - 1] = (byte) 1;
            }
            return resp;
        } catch (Exception e) {
            return buildRefused(request);
        }
    }

    /** NOERROR 空应答（NODATA）：复制问题区，ANCOUNT=0。万能模式用于非 A 查询。 */
    static byte[] buildNoData(byte[] request) {
        try {
            int qlen = questionLen(request);
            if (qlen < 0) qlen = 0;
            int qEnd = 12 + qlen;
            if (qEnd > request.length) qEnd = request.length;
            byte[] resp = Arrays.copyOf(request, qEnd);
            if (resp.length < 12) return buildRefused(request);
            resp[2] = (byte) ((request[2] & 0x01) | 0x84);
            resp[3] = (byte) ((request[3] & 0x20) | 0x80); // rcode=0
            resp[6] = 0; resp[7] = 0;   // ANCOUNT=0
            resp[8] = 0; resp[9] = 0;   // NSCOUNT=0
            resp[10] = 0; resp[11] = 0; // ARCOUNT=0
            return resp;
        } catch (Exception e) {
            return buildRefused(request);
        }
    }

    /** REFUSED 响应（rcode=5）。 */
    static byte[] buildRefused(byte[] request) {
        byte[] resp = request.clone();
        if (resp.length < 12) return resp;
        resp[2] = (byte) ((request[2] & 0x01) | 0x84);
        resp[3] = (byte) ((request[3] & 0x20) | 0x85);
        return resp;
    }
}
