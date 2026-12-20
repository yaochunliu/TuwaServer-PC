package com.tuwa.pc.dns;
import java.util.Arrays;
import java.net.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

/** 万能劫持模式测试：仿 WanNengDns —— 所有域名都返回同一个 IP，且支持 TCP。 */
public class UniversalDnsTest {
    static int queryId = 0x1234;

    static byte[] buildQuery(String domain, int type) {
        java.io.ByteArrayOutputStream os = new java.io.ByteArrayOutputStream();
        os.write(queryId >> 8); os.write(queryId & 0xFF);      // ID
        os.write(0x01); os.write(0x00);                        // RD
        os.write(0); os.write(1);                              // QDCOUNT=1
        os.write(0); os.write(0); os.write(0); os.write(0); os.write(0); os.write(0); // AN/NS/AR=0
        for (String part : domain.split("\\.")) {
            os.write(part.length());
            byte[] pb = part.getBytes(StandardCharsets.US_ASCII); os.write(pb, 0, pb.length);
        }
        os.write(0);                                           // end of QNAME
        os.write(type >> 8); os.write(type & 0xFF);            // QTYPE
        os.write(0); os.write(1);                              // QCLASS=IN
        return os.toByteArray();
    }

    static byte[] rrIp(byte[] resp) {
        // 应答末尾 4 字节即 A 记录 IP（我们的 buildResponse 结构）
        if (resp.length < 4) return null;
        return new byte[]{resp[resp.length-4], resp[resp.length-3], resp[resp.length-2], resp[resp.length-1]};
    }

    static boolean check(boolean cond, String label) {
        System.out.println((cond ? "  PASS  " : "  FAIL  ") + label);
        return cond;
    }

    public static void main(String[] args) throws Exception {
        boolean ok = true;
        System.out.println("=== 1. 报文解析 ===");
        byte[] q = buildQuery("www.example.com", 1);
        ok &= check("www.example.com".equals(DnsServer.parseQueryDomain(q)), "parseQueryDomain");
        ok &= check(DnsServer.parseQueryType(q) == 1, "parseQueryType=A");
        ok &= check(DnsServer.parseQueryClass(q) == 1, "parseQueryClass=IN");
        byte[] qAny = buildQuery("foo.bar.com", 255);
        ok &= check(DnsServer.parseQueryType(qAny) == 255, "parseQueryType=ANY");

        System.out.println("=== 2. 万能应答构造（所有域名→192.168.137.1）===");
        for (String domain : new String[]{"www.baidu.com", "prod.study.tuwa.starot.com", "ivs.iflyos.cn", "random.xyz"}) {
            byte[] resp = DnsServer.buildResponse(buildQuery(domain, 1), "192.168.137.1");
            byte[] ip = rrIp(resp);
            boolean ipOk = ip != null && (ip[0]&0xFF)==192 && (ip[1]&0xFF)==168 && (ip[2]&0xFF)==137 && (ip[3]&0xFF)==1;
            boolean flagsOk = (resp[2] & 0x80) != 0 && (resp[7] == 1); // QR=1, ANCOUNT=1
            ok &= check(ipOk && flagsOk, domain + " → 192.168.137.1 (QR/ANCOUNT正确)");
        }

        System.out.println("=== 3. 空应答（非 A 类型）===");
        byte[] ndata = DnsServer.buildNoData(buildQuery("www.example.com", 28));
        ok &= check(ndata[7] == 0, "AAAA → ANCOUNT=0");
        ok &= check((ndata[2] & 0x80) != 0, "AAAA → QR=1");

        System.out.println("=== 4. UDP 端到端（万能模式）===");
        final int port = 15353;
        DnsServer srv = new DnsServer();
        srv.setUniversalMode(true);
        srv.setTcpEnabled(true);
        boolean started = srv.start(Arrays.asList(InetAddress.getByName("127.0.0.1")), port);
        ok &= check(started, "DNS 服务启动 127.0.0.1:" + port);
        if (started) {
            Thread.sleep(300);
            try (DatagramSocket c = new DatagramSocket()) {
                c.setSoTimeout(2500);
                byte[] query = buildQuery("anything.not-in-whitelist.com", 1);
                c.send(new DatagramPacket(query, query.length, InetAddress.getByName("127.0.0.1"), port));
                byte[] buf = new byte[1024];
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                c.receive(r);
                byte[] ip = rrIp(Arrays.copyOf(r.getData(), r.getLength()));
                boolean ipOk = ip != null && (ip[0]&0xFF)==192 && (ip[1]&0xFF)==168 && (ip[2]&0xFF)==137 && (ip[3]&0xFF)==1;
                ok &= check(ipOk, "UDP: 非白名单域名也被劫持到本机");
            }
            // TCP 查询
            try (Socket s = new Socket("127.0.0.1", port)) {
                s.setSoTimeout(2500);
                byte[] query = buildQuery("tcp.example.org", 1);
                DataOutputStream out = new DataOutputStream(s.getOutputStream());
                out.writeShort(query.length); out.write(query); out.flush();
                DataInputStream in = new DataInputStream(s.getInputStream());
                int len = in.readUnsignedShort();
                byte[] resp = new byte[len];
                in.readFully(resp);
                byte[] ip = rrIp(resp);
                boolean ipOk = ip != null && (ip[0]&0xFF)==192 && (ip[1]&0xFF)==168 && (ip[2]&0xFF)==137 && (ip[3]&0xFF)==1;
                ok &= check(ipOk, "TCP: 域名也被劫持到本机（UDP+TCP双协议）");
                ok &= check(!srv.tcpBindAddresses().isEmpty(), "TCP 监听已建立");
            }
            srv.stop();
        }
        System.out.println(ok ? "\n===== ALL PASS =====" : "\n===== SOME FAILED =====");
        System.exit(ok ? 0 : 1);
    }
}
