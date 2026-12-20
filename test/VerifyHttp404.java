import com.tuwa.pc.server.TuwaHttpServer;

import java.io.OutputStream;
import java.net.Socket;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 端到端验证：起一个 HTTP 服务，请求 /book/v1/使用说明，
 * 确认返回 200 且内容是本地书籍（而不是 404）。
 */
public class VerifyHttp404 {
    public static void main(String[] a) throws Exception {
        int port = 18099;
        // 用真实数据库，才能验证按书名/前缀的回退
        com.tuwa.pc.data.Database.init(
                new java.io.File("D:/tuwa-download-site/TuwaServer/data/tuwa.db"));
        TuwaHttpServer server = new TuwaHttpServer(
                new java.io.File("D:/tuwa-download-site/TuwaServer/data/books"));
        server.start(port);
        Thread.sleep(1500);

        String[] paths = {
                "/book/v1/" + urlEnc("使用说明"),
                "/book/v1/" + urlEnc("使用说明 - 副本.hd"),
        };
        for (String p : paths) {
            System.out.println("\n=== GET " + p + " ===");
            String resp = rawGet(port, p, "p.s3.tuwa.starot.com");
            String[] lines = resp.split("\r\n");
            for (int i = 0; i < Math.min(lines.length, 12); i++) {
                System.out.println("  " + lines[i]);
                if (lines[i].isEmpty()) break;
            }
        }
        System.out.println("\n完成");
        System.exit(0);
    }

    static String urlEnc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) { return s; }
    }

    static String rawGet(int port, String path, String host) throws Exception {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(8000);
        String req = "GET " + path + " HTTP/1.1\r\nHost: " + host
                + "\r\nUser-Agent: IOT\r\nConnection: close\r\n\r\n";
        s.getOutputStream().write(req.getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        int total = 0;
        while ((n = r.read(buf)) > 0 && total < 8192) {
            sb.append(buf, 0, n);
            total += n;
        }
        s.close();
        String out = sb.toString();
        // 只保留头部（正文可能很大）
        int idx = out.indexOf("\r\n\r\n");
        return idx > 0 ? out.substring(0, idx) + "\r\n[正文 " + (out.length() - idx) + " 字节]" : out;
    }
}
