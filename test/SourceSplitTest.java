package com.tuwa.pc.dns;
import java.lang.reflect.*;
import com.tuwa.pc.data.Prefs;
import java.io.File;

/** v1.6 来源分流测试：本机查询放行、热点查询劫持。 */
public class SourceSplitTest {
    static int pass = 0, fail = 0;
    static void check(boolean ok, String name) {
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + name);
        if (ok) pass++; else fail++;
    }
    /** 直接调 processQuery，指定源 IP 与查询报文，返回应答里的 A 记录 IP。 */
    static String answerIp(DnsServer dns, Method pq, byte[] query, String srcIp) throws Exception {
        byte[] resp = (byte[]) pq.invoke(dns, query, srcIp, "UDP");
        if (resp == null || resp.length < 12) return null;
        int ancount = ((resp[6] & 0xFF) << 8) | (resp[7] & 0xFF);
        if (ancount == 0) return "NODATA";
        // 找 A 记录：末尾 4 字节（本构造固定附一条 A）
        return (resp[resp.length-4] & 0xFF) + "." + (resp[resp.length-3] & 0xFF) + "."
             + (resp[resp.length-2] & 0xFF) + "." + (resp[resp.length-1] & 0xFF);
    }
    public static void main(String[] args) throws Exception {
        File tmp = File.createTempFile("tuwa_pref", ".json"); tmp.delete();
        Prefs.init(tmp);
        Prefs.get().put("hotspotIp", "192.168.137.1");

        DnsServer dns = new DnsServer();
        dns.setUniversalMode(true);
        Method isLocal = DnsServer.class.getDeclaredMethod("isLocalQuery", String.class);
        isLocal.setAccessible(true);
        Method pq = DnsServer.class.getDeclaredMethod("processQuery", byte[].class, String.class, String.class);
        pq.setAccessible(true);

        System.out.println("=== 1. 来源判定 ===");
        check(!(Boolean)isLocal.invoke(dns, "192.168.137.5"), "学习机 192.168.137.5 → 需劫持");
        check(!(Boolean)isLocal.invoke(dns, "192.168.137.100"), "学习机 192.168.137.100 → 需劫持");
        check((Boolean)isLocal.invoke(dns, "127.0.0.1"), "本机 127.0.0.1 → 放行");
        check((Boolean)isLocal.invoke(dns, "192.168.1.23"), "本机物理WiFi → 放行");
        check((Boolean)isLocal.invoke(dns, "169.254.3.4"), "链路本地 → 放行");

        // 构造一个 www.baidu.com 的 A 查询
        java.io.ByteArrayOutputStream os = new java.io.ByteArrayOutputStream();
        os.write(0x12); os.write(0x34); os.write(0x01); os.write(0x00);
        os.write(0); os.write(1); os.write(0); os.write(0); os.write(0); os.write(0); os.write(0); os.write(0);
        for (String part : "www.baidu.com".split("\\.")) {
            os.write(part.length()); os.write(part.getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, part.length());
        }
        os.write(0); os.write(0); os.write(1); os.write(0); os.write(1);
        byte[] q = os.toByteArray();
        System.out.println("=== 2. 万能模式：按来源分流 ===");
        String hotIp = answerIp(dns, pq, q, "192.168.137.5");
        check("192.168.137.1".equals(hotIp), "学习机查询 → 劫持到 192.168.137.1 (实际=" + hotIp + ")");
        String localIp = answerIp(dns, pq, q, "127.0.0.1");
        check(!"192.168.137.1".equals(localIp), "本机查询 → 非劫持IP (实际=" + localIp + ")");

        System.out.println("\n结果: " + pass + " PASS, " + fail + " FAIL");
        if (fail > 0) System.exit(1);
    }
}
