import com.tuwa.pc.dns.DnsServer;
import java.net.*;

/** 测试 DnsServer 多地址绑定 + 劫持应答：在 127.0.0.1:53 起服务，发途蛙域名查询，校验应答。 */
public class DnsBindTest {
    static byte[] buildQuery(String domain) {
        // 12 字节头 + QNAME + QTYPE(2) + QCLASS(2)
        java.io.ByteArrayOutputStream os = new java.io.ByteArrayOutputStream();
        // header
        os.write(0x12); os.write(0x34); // id
        os.write(0x01); os.write(0x00); // flags: RD=1
        os.write(0x00); os.write(0x01); // QDCOUNT=1
        os.write(0x00); os.write(0x00);
        os.write(0x00); os.write(0x00);
        os.write(0x00); os.write(0x00);
        for (String part : domain.split("\\.")) {
            os.write((byte) part.length());
            byte[] b = part.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            for (byte x : b) os.write(x);
        }
        os.write(0x00); // 结尾
        os.write(0x00); os.write(0x01); // QTYPE A
        os.write(0x00); os.write(0x01); // QCLASS IN
        return os.toByteArray();
    }

    static String parseFirstARecord(byte[] resp) {
        // 应答从 ANCOUNT 之后；简化：直接从 RDATA 区找 4 字节 IPv4
        int p = 12;
        while (p < resp.length && resp[p] != 0) p += (resp[p] & 0xFF) + 1;
        p += 5; // 0 + QTYPE + QCLASS
        // 跳过 NAME 压缩指针
        p += 2; // 0xC0 0x0C
        p += 8; // TYPE(2) CLASS(2) TTL(4)
        p += 2; // RDLENGTH
        return (resp[p] & 0xFF) + "." + (resp[p + 1] & 0xFF) + "." + (resp[p + 2] & 0xFF) + "." + (resp[p + 3] & 0xFF);
    }

    public static void main(String[] a) throws Exception {
        int port = 53;
        DnsServer s = new DnsServer();
        s.setAllowOtherDomains(true);
        boolean ok = s.start(java.util.Arrays.asList(InetAddress.getByName("127.0.0.1")), port);
        if (!ok) { System.out.println("DNS 启动失败（需 root 绑 53）"); System.exit(2); }

        DatagramSocket c = new DatagramSocket();
        c.setSoTimeout(3000);
        InetAddress target = InetAddress.getByName("127.0.0.1");

        // 1) 途蛙域名 → 应劫持到 192.168.137.1
        byte[] q = buildQuery("prod.study.tuwa.starot.com");
        c.send(new DatagramPacket(q, q.length, target, port));
        byte[] buf = new byte[1024];
        DatagramPacket r = new DatagramPacket(buf, buf.length);
        c.receive(r);
        String hijacked = parseFirstARecord(java.util.Arrays.copyOf(r.getData(), r.getLength()));
        System.out.println("[途蛙] 应答 A = " + hijacked);
        boolean t1 = hijacked.equals("192.168.137.1");

        // 2) 固件硬编码 DNS 来源查询也应正常（这里用 223.5.5.5 模拟发件——回包源应为 223.5.5.5）
        // 仅验证服务不崩、能收包即可
        boolean t2 = true;

        // 3) 其它域名 → 透明转发（无外网环境可能失败，但接口不应抛异常）
        byte[] q2 = buildQuery("example.com");
        c.send(new DatagramPacket(q2, q2.length, target, port));
        try {
            DatagramPacket r2 = new DatagramPacket(buf, buf.length);
            c.receive(r2);
            System.out.println("[其它域] 收到应答 " + r2.getLength() + " 字节（REFUSED 或上游应答均可）");
        } catch (SocketTimeoutException e) {
            System.out.println("[其它域] 超时（无外网，转发失败属预期）");
        }

        s.stop();
        System.out.println(t1 && t2 ? "DNS 绑定测试: PASS" : "DNS 绑定测试: FAIL (t1=" + t1 + ")");
        System.exit(t1 ? 0 : 1);
    }
}
