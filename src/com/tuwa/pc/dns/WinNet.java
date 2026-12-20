package com.tuwa.pc.dns;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Windows 网络辅助：把固件硬编码的 DNS 服务器（223.5.5.5 / 223.6.6.6）绑成热点网卡的
 * secondary IP，让 PC 自己"就是"那两个 DNS 服务器。
 *
 * <p>否则固件直连 223.5.5.5:53 的查询会走公网出去（连到真阿里 DNS），根本到不了本程序。
 * 绑成 secondary IP 后，这些查询会被本地交付，由 {@link DnsServer} 接管应答。</p>
 *
 * <p>非 Windows 平台（开发 / 调试）全部降级为 no-op，不影响其它逻辑。</p>
 */
public final class WinNet {

    private static final Pattern IFACE_NAME = Pattern.compile("配置 for interface \"([^\"]+)\"|Configuration for interface \"([^\"])+\"|接口 \"([^\"]+)\"");

    /** 最近一次绑定失败的详细原因（供 GUI 日志展示）。 */
    public static volatile String lastError = "";
    /** 最近一次成功绑定时使用的接口名（供 GUI 日志展示）。 */
    public static volatile String lastUsedInterface = "";
    /** 最近一次命令的退出码。 */
    private static volatile int lastExitCode = -1;
    /** 最近一次 secondary IP 实际绑定到的网卡 ifIndex（停止时精确移除用）。 */
    private static volatile int lastBoundIfIndex = -1;
    /** 最近一次命令的完整输出（绑定时判断是否"已存在"用）。 */
    private static volatile String lastOutput = "";

    private WinNet() { }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 检测是否以管理员身份运行（net session 仅管理员可成功）。 */
    public static boolean isAdmin() {
        if (!isWindows()) return true;
        runCapture("net", "session");
        return lastExitCode == 0;
    }

    /** 找到拥有指定 IP 的网络接口显示名（netsh 用的名字）。返回 null 表示未找到。 */
    public static String findInterfaceByIp(String ip) {
        if (!isWindows()) return null;
        // 优先纯 Java 枚举：无编码/本地化问题（netsh 输出在中文系统是 GBK + "IP 地址"）
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.getHostAddress().equals(ip)) {
                        return nif.getDisplayName();
                    }
                }
            }
        } catch (Exception ignored) { }
        // 回退：解析 netsh（兼容中英文输出 + GBK 编码）
        String out = runNetsh("interface ipv4 show addresses");
        if (out == null) return null;
        String current = null;
        for (String line : out.split("\n")) {
            Matcher m = IFACE_NAME.matcher(line);
            if (m.find()) {
                current = m.group(1) != null ? m.group(1) : (m.group(2) != null ? m.group(2) : m.group(3));
                continue;
            }
            if (current != null && (line.contains("IP Address") || line.contains("IP 地址")) && line.contains(ip)) {
                return current;
            }
        }
        return null;
    }

    /** 列出本机所有非回环 IPv4 地址（自动绑定兜底用）。 */
    public static List<String> listAllIpv4() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a.getAddress().length == 4 && !a.isLoopbackAddress()) {
                        out.add(a.getHostAddress());
                    }
                }
            }
        } catch (Exception ignored) { }
        return out;
    }

    /**
     * 配置防火墙：
     * 1) 放行入站 UDP 53（DNS）+ TCP 80（HTTP）——学习机从外部发进来的包会被 Windows
     *    防火墙静默丢弃，这是"绑定成功却收不到查询/请求"的最常见原因；
     * 2) 【v2.10.2】阻断热点网卡发往公网 TCP:80 的连接。DnsHijack 的 TCP 透明代理
     *    在网卡层伪造 SYN-ACK；若不阻断真实连接，Windows ICS/NAT 会同时把 SYN 转给
     *    真实服务器，真实 SYN-ACK/RST 到达设备后会打掉本机伪造连接，表现为
     *    "日志有 SYN-ACK、但没有 /wms/... 请求、设备反复重试直到重启"。
     *    规则限定在热点网卡，且只匹配 remoteport=80，本机访问 127.0.0.1:80 的
     *    代理后端连接不受影响。
     * 采用先删后加，幂等。
     * @return 失败原因，null 表示成功
     */
    public static String ensureFirewallRules(String hotspotIp) {
        if (!isWindows()) return null;
        String dnsRule = "TuwaServer-DNS53", httpRule = "TuwaServer-HTTP80";
        String blockRule = "TuwaServer-ProxyBlock80";
        String subnetRule = "TuwaServer-ProxyBlock80Subnet";
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=" + dnsRule);
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=" + httpRule);
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=" + blockRule);
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=" + subnetRule);
        for (String ip : OFFICIAL_SERVER_IPS) {
            runCapture("netsh", "advfirewall", "firewall", "delete", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip);
        }
        runCapture("netsh", "advfirewall", "firewall", "add", "rule", "name=" + dnsRule,
                "dir=in", "action=allow", "protocol=UDP", "localport=53");
        int c1 = lastExitCode;
        runCapture("netsh", "advfirewall", "firewall", "add", "rule", "name=" + httpRule,
                "dir=in", "action=allow", "protocol=TCP", "localport=80");
        int c2 = lastExitCode;

        int c3 = 0;
        String iface = (hotspotIp == null || hotspotIp.isEmpty()) ? null : findInterfaceByIp(hotspotIp);
        if (iface != null && !iface.isEmpty()) {
            // 【v2.14.1】按网卡名阻断在 Windows 移动热点下不可用：
            // 热点虚拟网卡（Microsoft Wi-Fi Direct Virtual Adapter）不会出现在
            // Get-NetAdapter 里，PowerShell 的 -InterfaceAlias 必然报
            // "The specified interface was not found"；而 netsh advfirewall 也不支持
            // 按具体网卡名过滤（只有 interfacetype=），用 interface= 会报"接口类型无效"
            // 且规则根本不会创建。所以这条规则历史上一直是失败的 —— 真实服务器照样应答，
            // 与网卡层伪造的 SYN-ACK 竞争，请求就被转到官方服务器了。
            // 这里不再依赖按网卡匹配，改为由下面的"按目标 IP 精确阻断"兜底。
            c3 = 0;
            lastError = null;
        } else {
            // 找不到网卡名时仅记警告；最小帧长修复与按 IP 阻断仍可独立生效
            lastError = "未找到热点网卡 " + hotspotIp + "，跳过按网卡匹配的公网 80 阻断规则";
        }
        // 【v2.12.1】ICS/NAT 会把热点网卡的包从物理网卡发出，按“接口”匹配可能漏掉，
        // 真实 SYN-ACK 到达设备后打掉伪造连接。再按“热点网段源 IP”补一条阻断，
        // 只匹配 192.168.137.x，不影响本机自身上网（本机源 IP 不在该网段）。
        if (hotspotIp != null && !hotspotIp.isEmpty()) {
            int dot = hotspotIp.lastIndexOf('.');
            String subnet = dot > 0 ? hotspotIp.substring(0, dot) + ".0/255.255.255.0" : null;
            if (subnet != null) {
                runCapture("netsh", "advfirewall", "firewall", "add", "rule", "name=" + subnetRule,
                        "dir=out", "action=block", "protocol=TCP", "remoteport=80",
                        "localip=" + subnet);
                if (lastExitCode != 0) {
                    lastError = "热点网段出站 80 阻断规则添加失败: " + lastOutput;
                }
                // 【v2.14.1】记录热点网段，后续按目标 IP 建的阻断规则也要带上它，
                // 这样只拦学习机流量，PC 自身的云端同步/官方接口访问不受影响。
                setHotspotSubnet(subnet);
            }
        }
        // 【v2.14.1】按目标 IP 精确阻断官方服务器。
        // 按接口匹配对 ICS/NAT 转发的包无效（包实际从物理网卡出去），
        // 只按源网段匹配又会把 PC 自身访问官方服务器（云端同步）一起拦掉。
        // 所以这里按「热点网段源 IP + 目标 IP + 远程端口 80」组合匹配：
        // 只拦学习机发往官方服务器的流量，PC 自身不受影响，真实 SYN-ACK 也不会再到达学习机。
        for (String ip : OFFICIAL_SERVER_IPS) {
            ensureBlockIpRule(ip);
        }
        if (c1 != 0 || c2 != 0) {
            return "netsh 防火墙规则添加失败（退出码 " + c1 + "/" + c2 + "），请手动放行 UDP 53 和 TCP 80 入站";
        }
        return null;
    }

    /**
     * 【v2.14.1】官方服务器 IP 列表。
     * <p>学习机直连这些 IP 时，真实服务器会与网卡层伪造的 SYN-ACK 竞争，
     * 真实 SYN-ACK 抢先到达就会打掉本机连接（表现为请求转到了官方服务器）。
     * 这里按"远程 IP + 远程端口 80"精确阻断它们。</p>
     */
    private static final String[] OFFICIAL_SERVER_IPS = {
            "39.107.79.193",    // prod.study.tuwa.st / prod.app.tuwa.st
            "120.232.129.89",   // yunstudy.koo6.cn 登录服
            "47.98.116.42",     // p.s3.tuwa.starot.com 文件服
    };

    /** 已建过阻断规则的 IP（避免重复调用 netsh）。 */
    private static final java.util.Set<String> blockedIps =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    /** 热点网段（形如 192.168.137.0/24），用于把阻断规则限定在学习机流量上。 */
    private static volatile String hotspotSubnet = null;

    /**
     * 【v2.14.1】为某个目标 IP 创建"出站 TCP 80 阻断"规则。
     *
     * <p>官方服务器 IP 可能变化，静态列表不够用。DnsHijack 在网卡层看到学习机
     * 连哪个公网 IP 就会打印出来，调用方据此动态补规则。</p>
     *
     * <p><b>为什么必须同时限定源网段</b>：云端同步功能需要 PC 自己直连官方服务器，
     * 若只按 {@code remoteip=} 匹配，PC 自身的下载/登录也会被拦掉。
     * 加上 {@code localip=热点网段} 后，只拦学习机（192.168.137.x）发往官方服务器的 80 流量，
     * PC 自身源 IP 不在该网段，不受影响。</p>
     *
     * <p>抓包侧已验证：DnsHijack 在热点虚拟网卡上看到的源 IP 就是学习机的原始地址
     * （192.168.137.x），Windows 移动热点的 ICS 在把流量转发到物理网卡时才做 NAT，
     * 因此出热点网卡时 localip 仍是热点网段地址，规则能够命中。</p>
     *
     * @return true 表示规则已存在或创建成功
     */
    public static boolean ensureBlockIpRule(String ip) {
        if (!isWindows() || ip == null || ip.trim().isEmpty()) return false;
        ip = ip.trim();
        if (!ip.matches("\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}")) return false;
        if (!blockedIps.add(ip)) return true;   // 已建过
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule",
                "name=TuwaServer-ProxyBlockIP-" + ip);
        String subnet = hotspotSubnet;
        if (subnet != null && !subnet.isEmpty()) {
            // 精确版：只拦学习机 → 官方 IP 的 80 流量，PC 自身上网不受影响
            runCapture("netsh", "advfirewall", "firewall", "add", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip,
                    "dir=out", "action=block", "protocol=TCP", "remoteport=80",
                    "localip=" + subnet, "remoteip=" + ip);
        } else {
            // 兜底：拿不到热点网段时只按目标 IP 匹配
            runCapture("netsh", "advfirewall", "firewall", "add", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip,
                    "dir=out", "action=block", "protocol=TCP", "remoteport=80",
                    "remoteip=" + ip);
        }
        if (lastExitCode != 0) {
            blockedIps.remove(ip);
            return false;
        }
        return true;
    }

    /** 记录热点网段，供后续阻断规则限定源地址使用。 */
    public static void setHotspotSubnet(String subnet) {
        hotspotSubnet = subnet;
    }

    /** 移除防火墙规则（停止服务时清理，忽略错误）。 */
    public static void removeFirewallRules() {
        if (!isWindows()) return;
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=TuwaServer-DNS53");
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=TuwaServer-HTTP80");
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=TuwaServer-ProxyBlock80");
        runCapture("netsh", "advfirewall", "firewall", "delete", "rule", "name=TuwaServer-ProxyBlock80Subnet");
        for (String ip : OFFICIAL_SERVER_IPS) {
            runCapture("netsh", "advfirewall", "firewall", "delete", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip);
        }
        for (String ip : new java.util.ArrayList<String>(blockedIps)) {
            runCapture("netsh", "advfirewall", "firewall", "delete", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip);
        }
        blockedIps.clear();
    }

    /**
     * 找到拥有指定 IP 的网卡 ifIndex（纯 Java 枚举，无编码/本地化问题）。
     * 找不到返回 -1。
     */
    private static int indexOfIp(String ip) {
        if (ip == null) return -1;
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    if (addrs.nextElement().getHostAddress().equals(ip)) return nif.getIndex();
                }
            }
        } catch (Exception ignored) { }
        return -1;
    }

    /**
     * 【v1.5 关键修复】找到"上网网卡"（默认路由 0.0.0.0/0 所在接口）的 ifIndex。
     *
     * <p>为什么不用热点虚拟网卡：Windows 移动热点本质是 ICS + Microsoft Wi-Fi Direct
     * 虚拟适配器（192.168.137.1）。ICS 服务持续管理这块虚拟网卡的 IP 配置，一旦往它
     * 上面加 secondary IP（尤其 8.8.8.8 这类公网地址），ICS 会检测到"配置被外部改动"
     * 并在几秒后重置/关闭热点——这正是"启动服务后热点自动关闭"的根因。</p>
     *
     * <p>改绑到上网网卡后依然能劫持：Windows 采用弱主机模型，目的 IP 只要属于本机
     * 任意网卡就被本地交付，与从哪块网卡进来的包无关。学习机发往 223.5.5.5 的查询
     * 从热点网卡进入，因 223.5.5.5 是本机地址（挂在上网网卡上）而被本地 DnsServer
     * 接管；回包源 IP 即 223.5.5.5，按 192.168.137.0/24 路由从热点网卡回到学习机。</p>
     *
     * @param hotspotIp 热点网关 IP（需从候选里排除的接口地址）
     * @return 上网网卡 ifIndex，找不到返回 -1
     */
    public static int findUplinkIfIndex(String hotspotIp) {
        int hotspotIdx = indexOfIp(hotspotIp);

        // 1) 主路：默认路由接口（真正的上网网卡）
        String out = runCapture("powershell", "-NoProfile", "-Command",
                "try { (Get-NetRoute -DestinationPrefix '0.0.0.0/0' -ErrorAction Stop | "
                        + "Sort-Object RouteMetric | Select-Object -First 1).InterfaceIndex } catch { '' }");
        if (out != null) {
            for (String line : out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.matches("\\d+")) {
                    int idx;
                    try { idx = Integer.parseInt(t); } catch (Exception e) { continue; }
                    if (idx > 0 && idx != hotspotIdx) return idx;
                }
            }
        }

        // 2) 回退：Java 枚举，挑第一块 up、非回环、非热点、有非回环 IPv4 的网卡
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                if (!nif.isUp() || nif.isLoopback() || nif.getIndex() == hotspotIdx) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return nif.getIndex();
                }
            }
        } catch (Exception ignored) { }
        return -1;
    }

    /** 最近一次 secondary IP 绑定的网卡 ifIndex（供 GUI 日志展示）。 */
    public static int lastBoundIfIndex() { return lastBoundIfIndex; }

    /**
     * 等待某个 IP 出现在本机地址列表里（netsh 刚添加的 secondary IP 需要
     * 一小段时间才可供 socket 绑定，之前 223.6.6.6 因此偶发绑定失败）。
     * @return true 表示已生效
     */
    public static boolean waitForLocalIp(String ip, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (listAllIpv4().contains(ip)) return true;
            try { Thread.sleep(200); } catch (InterruptedException e) { return false; }
        }
        return listAllIpv4().contains(ip);
    }

    /**
     * 【v1.7】找到 KM-TEST 环回虚拟网卡的 ifIndex。
     *
     * <p>为什么必须用环回网卡：单 WiFi 机器上，物理 WLAN 同时是上网口和 ICS 共享源，
     * 热点虚拟网卡（Microsoft Wi-Fi Direct Virtual Adapter, 192.168.137.1）由 ICS 管理。
     * 往这两块卡任意一块加 secondary IP 都会触发 Windows 网络诊断 / ICS 重置——
     * 表现为「DHCP 被禁用 + 热点退出」(v1.6) 或「热点几秒后关闭」(v1.4)。</p>
     *
     * <p>KM-TEST 环回适配器是一块完全独立的虚拟网卡，ICS 不管它、Windows 也不对它做
     * DHCP 诊断。把 223.5.5.5/223.6.6.6 绑到它上面，物理 WLAN 和热点网卡都不动，
     * 本机凭弱主机模型照样接管发往这两个 IP 的查询（用户已实机验证：热点不关、上网正常）。</p>
     *
     * @return 环回网卡 ifIndex，找不到返回 -1
     */
    public static int findLoopbackIfIndex() {
        // 1) 主路：PowerShell Get-NetAdapter，用 InterfaceDescription 匹配（与手动验证口径一致）
        String out = runCapture("powershell", "-NoProfile", "-Command",
                "try { (Get-NetAdapter | Where-Object { $_.InterfaceDescription -like '*KM-TEST*' "
                        + "-or $_.InterfaceDescription -like '*Loopback*' } | "
                        + "Select-Object -First 1).InterfaceIndex } catch { '' }");
        if (out != null) {
            for (String line : out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.matches("\\d+")) {
                    try { return Integer.parseInt(t); } catch (Exception ignored) { }
                }
            }
        }
        // 2) 回退：Java 枚举，用 getDisplayName()（Windows=驱动描述名）匹配
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            while (nifs.hasMoreElements()) {
                NetworkInterface nif = nifs.nextElement();
                String name = nif.getDisplayName();
                if (name != null && (name.contains("KM-TEST") || name.contains("Loopback"))) {
                    return nif.getIndex();
                }
            }
        } catch (Exception ignored) { }
        return -1;
    }

    /**
     * 【v1.7】把固件 DNS（/32）绑到 KM-TEST 环回虚拟网卡。
     * <p>绝不再绑到物理 WLAN 或热点虚拟网卡——那会触发 Windows 网络诊断 / ICS 重置，
     * 导致热点退出或本机断网。找不到环回网卡时明确报错并返回空，不做任何退而求其次的绑定。</p>
     * @param hotspotIp 热点网关 IP（保留参数兼容旧调用，v1.7 不再使用）
     * @return 成功绑定的地址列表
     */
    public static List<String> addSecondaryIps(String hotspotIp, List<String> ips) {
        List<String> ok = new ArrayList<>();
        lastError = "";
        lastUsedInterface = "";
        lastBoundIfIndex = -1;
        if (!isWindows()) { lastError = "非 Windows 平台"; return ok; }

        // 【v1.8】找环回网卡 + 绑定全部 IP + 取别名，合并成单次 PowerShell 调用。
        // 旧版 = 1(find) + 2(bind) + 1(alias) 共 4 次冷启动，每次 1~2 秒，是启动卡顿的主因之一。
        // 脚本输出：NOLOOPBACK / IFACE:<idx>|<别名> / IPOK:<ip>（每个成功绑定的 IP 一行）。
        StringBuilder ps = new StringBuilder();
        ps.append("$ErrorActionPreference='SilentlyContinue'; ");
        ps.append("$lo = Get-NetAdapter | Where-Object { $_.InterfaceDescription -like '*KM-TEST*' "
                + "-or $_.InterfaceDescription -like '*Loopback*' } | Select-Object -First 1; ");
        ps.append("if (-not $lo) { Write-Output 'NOLOOPBACK'; exit }; ");
        ps.append("$idx = $lo.InterfaceIndex; ");
        ps.append("Write-Output (\"IFACE:\" + $idx + '|' + $lo.Name); ");
        for (String ip : ips) {
            ps.append("New-NetIPAddress -InterfaceIndex $idx -IPAddress ").append(ip)
              .append(" -PrefixLength 32 -PolicyStore ActiveStore -ErrorAction SilentlyContinue | Out-Null; ");
        }
        // 绑定后回读确认，避免把"已存在"误判为失败
        for (String ip : ips) {
            ps.append("if (Get-NetIPAddress -IPAddress ").append(ip)
              .append(" -ErrorAction SilentlyContinue) { Write-Output 'IPOK:").append(ip).append("' }; ");
        }
        String out = runCapture("powershell", "-NoProfile", "-Command", ps.toString());

        if (out != null && out.contains("NOLOOPBACK")) {
            lastError = "找不到 KM-TEST 环回网卡。请先安装：管理员运行 hdwwiz → "
                    + "是，我已连接硬件 → 安装手动选择的硬件 → 网络适配器 → "
                    + "Microsoft → Microsoft KM-TEST 环回适配器。为保护热点，"
                    + "v1.7 不会把 DNS IP 退而绑到物理网卡或热点网卡。";
            return ok;
        }
        if (out != null) {
            for (String line : out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.startsWith("IFACE:")) {
                    String v = t.substring(6);
                    int bar = v.indexOf('|');
                    String idxStr = bar > 0 ? v.substring(0, bar) : v;
                    String name = bar > 0 ? v.substring(bar + 1) : null;
                    try { lastBoundIfIndex = Integer.parseInt(idxStr.trim()); } catch (Exception ignored) { }
                    lastUsedInterface = (name != null && !name.isEmpty() ? name
                            : "ifIndex " + lastBoundIfIndex)
                            + "（KM-TEST 环回网卡，已避开物理网卡和热点虚拟网卡）";
                } else if (t.startsWith("IPOK:")) {
                    ok.add(t.substring(5).trim());
                }
            }
        }
        if (lastError.isEmpty() && ok.isEmpty()) {
            lastError = "绑定命令已执行但未确认任何 IP 生效: " + summarize(out);
        }
        return ok;
    }

    /** 按 ifIndex 取 netsh 连接别名（失败返回 null）。 */
    private static String aliasByIndex(int ifIndex) {
        String out = runCapture("powershell", "-NoProfile", "-Command",
                "try { (Get-NetAdapter -InterfaceIndex " + ifIndex + " -ErrorAction Stop).Name } catch { '' }");
        if (out == null) return null;
        for (String line : out.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty()) return t;
        }
        return null;
    }

    /** 从 netsh show addresses（GBK）输出里找出拥有指定 IP 的接口别名。 */
    private static String aliasFromNetshShow(String ip) {
        String out = runNetsh("interface ipv4 show addresses");
        if (out == null) return null;
        String current = null;
        for (String line : out.split("\n")) {
            // 段头两种形态：接口 "X" 的配置 / Configuration for interface "X"
            int q1 = line.indexOf('"');
            if (q1 >= 0) {
                int q2 = line.indexOf('"', q1 + 1);
                if (q2 > q1) current = line.substring(q1 + 1, q2);
                continue;
            }
            if (current != null && (line.contains("IP 地址") || line.contains("IP Address"))
                    && line.contains(ip)) {
                return current;
            }
        }
        return null;
    }

    /**
     * 【v1.6】移除 secondary IP：按 IP 全局删除，遍历所有网卡实例。
     * <p>不再依赖绑定时的 ifIndex 或热点接口名——历史版本绑到热点虚拟网卡后，
     * 热点重启会导致网卡实例/索引变化，按索引删就会漏（这正是 8.8.8.8 等残留的原因）。
     * 改为对每个 IP 用 Get-NetIPAddress 找到所有实例逐个删，幂等且不挑网卡。</p>
     */
    public static void removeSecondaryIps(String iface, List<String> ips) {
        if (!isWindows() || ips == null || ips.isEmpty()) return;
        // 【v1.8】合并成单次 PowerShell 调用：旧版每个 IP 起一个 PowerShell 进程，
        // 8 个 IP = 8 次冷启动（每次 1~2 秒），是"点启动后卡两分钟"的主因。
        // 单进程内遍历全部 IP 删除，幂等（不存在就忽略），无输出。
        StringBuilder sb = new StringBuilder();
        for (String ip : ips) {
            sb.append("Get-NetIPAddress -IPAddress ").append(ip)
              .append(" -ErrorAction SilentlyContinue | Remove-NetIPAddress -Confirm:$false "
              + "-ErrorAction SilentlyContinue | Out-Null; ");
        }
        runCapture("powershell", "-NoProfile", "-Command", sb.toString());
        lastBoundIfIndex = -1;
    }

    /** 列出本机所有 IPv4 地址（调试用）。 */
    public static List<String> listLocalIps() {
        List<String> out = new ArrayList<>();
        String s = runNetsh("interface ipv4 show addresses");
        if (s == null) return out;
        for (String line : s.split("\n")) {
            if (line.contains("IP Address")) {
                int c = line.indexOf(':');
                if (c >= 0) out.add(line.substring(c + 1).trim());
            }
        }
        return out;
    }

    private static String runNetsh(String args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("netsh");
        for (String t : splitArgs(args)) cmd.add(t);
        return runCapture(cmd.toArray(new String[0]));
    }

    /** 执行外部命令，合并 stdout/stderr 返回（GBK 解码），并记录退出码。 */
    private static String runCapture(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(),
                    Charset.forName("GBK")))) {
                String l;
                while ((l = r.readLine()) != null) sb.append(l).append('\n');
            }
            p.waitFor();
            lastExitCode = p.exitValue();
            lastOutput = sb.toString();
            return lastOutput;
        } catch (IOException | InterruptedException e) {
            lastExitCode = -1;
            lastOutput = e.toString();
            return lastOutput;
        }
    }

    /** 取输出首行有意义的文字（去空行，限 120 字符）。 */
    private static String summarize(String out) {
        if (out == null) return "(null)";
        for (String l : out.split("\n")) {
            l = l.trim();
            if (!l.isEmpty()) return l.length() > 120 ? l.substring(0, 120) : l;
        }
        return "(无输出,exit=" + lastExitCode + ")";
    }

    /** netsh 参数里有引号/空格，逐词拆分（保留引号包裹的整体）。 */
    private static String[] splitArgs(String args) {
        List<String> tokens = new ArrayList<>();
        boolean inQ = false;
        StringBuilder cur = new StringBuilder();
        for (char c : args.toCharArray()) {
            if (c == '"') { inQ = !inQ; cur.append(c); }
            else if (Character.isWhitespace(c) && !inQ) {
                if (cur.length() > 0) { tokens.add(cur.toString()); cur.setLength(0); }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) tokens.add(cur.toString());
        return tokens.toArray(new String[0]);
    }
}
