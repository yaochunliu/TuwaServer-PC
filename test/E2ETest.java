import com.tuwa.pc.data.*;
import com.tuwa.pc.dns.DnsServer;
import com.tuwa.pc.model.Book;
import com.tuwa.pc.server.TuwaHttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** 端到端测试：启动服务器 + 发真实 HTTP 请求验证各端点。 */
public class E2ETest {
    static final int PORT = 18080;
    static String base;

    public static void main(String[] args) throws Exception {
        File dir = new File("/root/.codebuddy/artifact/tuwa_pc/e2e_data");
        dir.mkdirs();
        File booksDir = new File(dir, "books");
        File bookV1 = new File(booksDir, "book/v1");
        bookV1.mkdirs();

        Prefs.init(new File(dir, "config.json"));
        Database.init(new File(dir, "tuwa.db"));
        Prefs.get().put("hotspotIp", "192.168.137.1");

        // 生成一本书并入库
        List<HdFileGenerator.PoemItem> poems = new ArrayList<>();
        poems.add(new HdFileGenerator.PoemItem("静夜思","李白","唐","床前明月光，疑是地上霜。"));
        File hd = new File(bookV1, "e2e.hd");
        int fileId = HdFileGenerator.INSTANCE.generate(hd, "测试诗集", poems);
        Database db = Database.get();
        Book b = new Book();
        b.name="测试诗集"; b.fileName="e2e.hd"; b.filePath=hd.getAbsolutePath();
        b.fileSize=hd.length(); b.bookId=fileId; b.pushId=db.nextPushId(); b.count=poems.size();
        db.insertBook(b);
        int pushId = b.pushId;
        System.out.println("入库书籍 pushId=" + pushId + " fileId=" + fileId + " size=" + hd.length());

        // 启动服务器
        TuwaHttpServer srv = new TuwaHttpServer(booksDir);
        if (!srv.start(PORT)) { System.out.println("启动失败"); return; }
        base = "http://127.0.0.1:" + PORT;
        System.out.println("服务器已启动 " + base + "\n");

        // 1. 登录
        System.out.println("【1】登录 /Apiv/Users/jgcodeLogin");
        String login = post("/Apiv/Users/jgcodeLogin", "yunstudy.koo6.cn",
            "Account=testuser&jgcode=TESTSN123");
        System.out.println("  → " + truncate(login));
        String token = extractToken(login);
        System.out.println("  token提取: " + (token.isEmpty()?"FAIL":"OK ("+token.length()+" chars)"));

        // 2. 固件配置
        System.out.println("\n【2】固件配置 /wms/firm/config/info");
        System.out.println("  → " + truncate(get("/wms/firm/config/info?cur=1.2.5", "prod.study.tuwa.starot.com", token)));

        // 3. 待下载列表
        System.out.println("\n【3】待下载列表 /wms/wait/download");
        System.out.println("  → " + truncate(get("/wms/wait/download", "prod.study.tuwa.starot.com", token)));

        // 4. 推送信息列表
        System.out.println("\n【4】推送列表 /wms/book/push/info/list");
        System.out.println("  → " + truncate(get("/wms/book/push/info/list", "prod.app.tuwa.starot.com", token)));

        // 5. 书本计划
        System.out.println("\n【5】书本计划 /wms/book/plan?pushId=" + pushId);
        System.out.println("  → " + truncate(get("/wms/book/plan?pushId="+pushId, "prod.study.tuwa.starot.com", token)));

        // 6. 宝贝信息
        System.out.println("\n【6】宝贝信息 /wms/baby");
        System.out.println("  → " + truncate(get("/wms/baby", "prod.study.tuwa.starot.com", token)));

        // 7. 下载 .hd 文件
        System.out.println("\n【7】下载书籍 /book/v1/e2e.hd");
        byte[] data = getBytes("/book/v1/e2e.hd", "p.s3.tuwa.starot.com");
        System.out.println("  → 收到 " + data.length + " 字节 (原文件 " + hd.length() + ")");
        System.out.println("  内容一致: " + (Arrays.equals(data, java.nio.file.Files.readAllBytes(hd.toPath())) ? "OK":"FAIL"));

        // 8. Range 请求
        System.out.println("\n【8】Range 请求 bytes=0-15");
        byte[] part = getBytesRange("/book/v1/e2e.hd", "p.s3.tuwa.starot.com", "bytes=0-15");
        System.out.println("  → 收到 " + part.length + " 字节 " + (part.length==16?"OK":"FAIL"));

        // 9. 上报学习时长
        System.out.println("\n【9】上报学习时长 /wms/report/time/length");
        System.out.println("  → " + truncate(postJson("/wms/report/time/length", "prod.study.tuwa.starot.com", token,
            "{\"pushId\":"+pushId+",\"timeLength\":120}")));

        // 10. 功能配置
        System.out.println("\n【10】功能配置 /wms/config/info/function?functionId=6");
        System.out.println("  → " + truncate(get("/wms/config/info/function?functionId=6", "prod.study.tuwa.starot.com", token)));

        // 11. 专题电台
        System.out.println("\n【11】专题电台 /Apiv/Zhuanti/getIdRadioData");
        System.out.println("  → " + truncate(postJson("/Apiv/Zhuanti/getIdRadioData", "yunstudy.koo6.cn", token, "{}")));

        // 12. 404
        System.out.println("\n【12】未知路由（应 404）");
        System.out.println("  → " + truncate(get("/wms/unknown", "prod.study.tuwa.starot.com", token)));

        // DNS 服务器测试
        System.out.println("\n【13】DNS 劫持报文构造测试");
        byte[] q = buildDnsQuery("prod.study.tuwa.starot.com");
        String domain = DnsServer.parseQueryDomain(q);
        System.out.println("  解析出域名: " + domain + (domain.equals("prod.study.tuwa.starot.com")?" OK":" FAIL"));
        byte[] resp = DnsServer.buildResponse(q, "192.168.137.1");
        System.out.println("  响应长度: " + resp.length + " (查询=" + q.length + ")");
        System.out.println("  QR位=" + ((resp[2]>>7)&1) + " (应为1)  ANCOUNT=" + ((resp[6]&0xFF)*256+(resp[7]&0xFF)) + " (应为1)");
        int rdataOff = resp.length - 4;
        System.out.println("  RDATA=" + (resp[rdataOff]&0xFF)+"."+(resp[rdataOff+1]&0xFF)+"."+(resp[rdataOff+2]&0xFF)+"."+(resp[rdataOff+3]&0xFF)
            + " (应为 192.168.137.1)");

        srv.stop();
        System.out.println("\n=== 端到端测试完成 ===");
    }

    static String extractToken(String json) {
        int i = json.indexOf("\"token\"");
        if (i < 0) return "";
        int s = json.indexOf('"', i + 7);
        int e = json.indexOf('"', s + 1);
        return (s>0 && e>s) ? json.substring(s+1, e) : "";
    }

    static String truncate(String s) {
        if (s == null) return "null";
        s = s.replace("\n"," ");
        return s.length() > 260 ? s.substring(0,260) + "…" : s;
    }

    static HttpURLConnection conn(String path, String host) throws Exception {
        URL u = new URL(base + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestProperty("Host", host);
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        return c;
    }

    static String get(String path, String host, String token) throws Exception {
        HttpURLConnection c = conn(path, host);
        if (token != null && !token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
        int code = c.getResponseCode();
        return "[" + code + "] " + read(c);
    }

    static byte[] getBytes(String path, String host) throws Exception {
        HttpURLConnection c = conn(path, host);
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    static byte[] getBytesRange(String path, String host, String range) throws Exception {
        HttpURLConnection c = conn(path, host);
        c.setRequestProperty("Range", range);
        InputStream in = c.getInputStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return bo.toByteArray();
    }

    static String post(String path, String host, String body) throws Exception {
        HttpURLConnection c = conn(path, host);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        c.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        int code = c.getResponseCode();
        return "[" + code + "] " + read(c);
    }

    static String postJson(String path, String host, String token, String json) throws Exception {
        HttpURLConnection c = conn(path, host);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        if (token != null && !token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Content-Type", "application/json");
        c.getOutputStream().write(json.getBytes(StandardCharsets.UTF_8));
        int code = c.getResponseCode();
        return "[" + code + "] " + read(c);
    }

    static String read(HttpURLConnection c) throws Exception {
        InputStream in = (c.getResponseCode() >= 400) ? c.getErrorStream() : c.getInputStream();
        if (in == null) return "";
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        in.close();
        return new String(bo.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 手工构造一个标准 DNS A 记录查询报文。 */
    static byte[] buildDnsQuery(String domain) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x12); o.write(0x34);   // ID
        o.write(0x01); o.write(0x00);   // Flags: 标准查询
        o.write(0); o.write(1);         // QDCOUNT=1
        o.write(0); o.write(0);
        o.write(0); o.write(0);
        o.write(0); o.write(0);
        for (String label : domain.split("\\.")) {
            o.write(label.length());
            for (char ch : label.toCharArray()) o.write((int) ch);
        }
        o.write(0);                     // 结束
        o.write(0); o.write(1);         // QTYPE=A
        o.write(0); o.write(1);         // QCLASS=IN
        return o.toByteArray();
    }
}
