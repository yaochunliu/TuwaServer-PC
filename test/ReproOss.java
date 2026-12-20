import java.net.URLDecoder;

/** 复现 /book/v1/ 使用说明 的 404：文件名提取与查找过程。 */
public class ReproOss {
    public static void main(String[] a) throws Exception {
        // 设备实际请求（中文被 URL 编码）
        String rawPath = "/book/v1/%E4%BD%A0%E7%94%A8%E8%AF%B4%E6%98%8E.hd";
        System.out.println("rawPath = " + rawPath);
        System.out.println("startsWith(/book/v1/) = " + rawPath.startsWith("/book/v1/"));

        String fileName = rawPath.substring(rawPath.lastIndexOf('/') + 1);
        System.out.println("取到的 fileName(未解码) = " + fileName);
        String decoded = URLDecoder.decode(fileName, "UTF-8");
        System.out.println("解码后 = " + decoded);

        // 数据库里的 fileName
        System.out.println("数据库 fileName = 使用说明 - 副本.hd");
        System.out.println("匹配? " + decoded.equals("使用说明 - 副本.hd"));

        // 试试设备可能用的其它形式
        String[] tries = {
                "/book/v1/使用说明",
                "/book/v1/%E4%BD%A0%E7%94%A8%E8%AF%B4%E6%98%8E",
                "/book/custom_v1/14858/使用说明.hd",
        };
        for (String t : tries) {
            String fn = t.substring(t.lastIndexOf('/') + 1);
            try { fn = URLDecoder.decode(fn, "UTF-8"); } catch (Exception ignored) { }
            System.out.println("  " + t + "  → fileName=[" + fn + "]");
        }
    }
}
