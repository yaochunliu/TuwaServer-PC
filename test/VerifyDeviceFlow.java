import com.tuwa.pc.data.Database;
import com.tuwa.pc.model.Book;
import com.tuwa.pc.server.TuwaHttpServer;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 端到端验证设备侧流程：
 *   1) jgcodeLogin（各种大小写的 jgcode 参数名）
 *   2) wait/download（用返回的 token 请求，看能否拿到书列表）
 */
public class VerifyDeviceFlow {
    static int port = 18098;

    public static void main(String[] a) throws Exception {
        String dataDir = "D:/tuwa-download-site/TuwaServer/data";
        Database.init(new java.io.File(dataDir, "tuwa.db"));
        com.tuwa.pc.data.Prefs.init(new java.io.File(dataDir, "config.json"));
        TuwaHttpServer server = new TuwaHttpServer(new java.io.File(dataDir, "books"));
        server.start(port);
        Thread.sleep(1200);

        System.out.println("=== 1) 登录（参数名用 JGCode 大写，验证大小写不敏感）===");
        String body = "jgcode=B213A730112569&Account=ACCTEST123";
        String loginResp = raw("POST", "/Apiv/Users/jgcodeLogin", "yunstudy.koo6.cn", body, null);
        printHead(loginResp);
        String token = extract(loginResp, "token");

        System.out.println("\n=== 2) wait/download（带 token）===");
        String resp = raw("GET", "/wms/wait/download?cId=6&offset=0&size=3",
                "prod.study.tuwa.starot.com", null, token);
        printHead(resp);
        String body2 = bodyOf(resp);
        System.out.println("  响应正文前 400 字: " + body2.substring(0, Math.min(400, body2.length())));

        System.out.println("\n=== 3) 按返回的 url 下载书籍（Range 请求）===");
        String url = extract(body2, "url");
        System.out.println("  url = " + url);
        String dl = raw("GET", url, "p.s3.tuwa.starot.com", null, null);
        printHead(dl);

        System.out.println("\n=== 4) 查数据库确认设备 SN ====");
        List<String> sns = Database.get().getAllDeviceSns();
        System.out.println("  devices 表 SN 列表: " + sns);
        Book b = Database.get().getBookByName("使用说明 - 副本");
        System.out.println("  书: " + (b == null ? "无" : b.name + " fileName=" + b.fileName));

        System.exit(0);
    }

    static String extract(String resp, String key) {
        int i = resp.indexOf("\"" + key + "\"");
        if (i < 0) return null;
        int s = resp.indexOf(":", i) + 1;
        while (s < resp.length() && (resp.charAt(s) == ' ' || resp.charAt(s) == '"')) s++;
        int e = s;
        while (e < resp.length() && resp.charAt(e) != '"' && resp.charAt(e) != ',') e++;
        return resp.substring(s, e);
    }

    static void printHead(String resp) {
        String[] lines = resp.split("\r\n");
        for (int i = 0; i < Math.min(lines.length, 4); i++) {
            if (lines[i].isEmpty()) break;
            System.out.println("  " + lines[i]);
        }
    }

    static String bodyOf(String resp) {
        int i = resp.indexOf("\r\n\r\n");
        return i > 0 ? resp.substring(i + 4) : "";
    }

    static String raw(String method, String path, String host, String body, String token) throws Exception {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(8000);
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(" ").append(path).append(" HTTP/1.1\r\n");
        sb.append("Host: ").append(host).append("\r\n");
        sb.append("User-Agent: IOT\r\n");
        if (token != null) sb.append("Authorization: ").append(token).append("\r\n");
        if (body != null) {
            sb.append("Content-Type: application/x-www-form-urlencoded\r\n");
            sb.append("Content-Length: ").append(body.getBytes(StandardCharsets.UTF_8).length).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        if (body != null) sb.append(body);
        s.getOutputStream().write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        s.getOutputStream().flush();
        BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "UTF-8"));
        StringBuilder out = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while ((n = r.read(buf)) > 0) out.append(buf, 0, n);
        s.close();
        return out.toString();
    }
}
