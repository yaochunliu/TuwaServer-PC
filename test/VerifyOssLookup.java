import com.tuwa.pc.data.Database;
import com.tuwa.pc.model.Book;

import java.io.File;
import java.util.List;

/**
 * 端到端验证 /book/v1/ 文件查找逻辑：
 * 模拟学习机请求「/book/v1/使用说明」，确认能回退到「使用说明 - 副本.hd」。
 */
public class VerifyOssLookup {
    public static void main(String[] a) throws Exception {
        String dataDir = System.getProperty("tuwa.dataDir", "D:/tuwa-download-site/TuwaServer/data");
        Database.init(new File(dataDir, "tuwa.db"));
        Database db = Database.get();
        System.out.println("数据库: " + (db != null ? "已连接" : "null"));

        System.out.println("\n--- 按 fileName 查 ---");
        Book b1 = db.getBookByFileName("使用说明 - 副本.hd");
        System.out.println("  getBookByFileName(\"使用说明 - 副本.hd\") = "
                + (b1 == null ? "null" : b1.name + " @ " + b1.filePath));

        System.out.println("\n--- 按 name 查 ---");
        Book b2 = db.getBookByName("使用说明 - 副本");
        System.out.println("  getBookByName(\"使用说明 - 副本\") = "
                + (b2 == null ? "null" : b2.name + " @ " + b2.filePath));

        System.out.println("\n--- 模拟设备请求 /book/v1/使用说明 的回退链 ---");
        String fileName = "使用说明";
        File file = null;

        // 1. fileName 精确查
        Book b = db.getBookByFileName(fileName);
        if (b != null && b.filePath != null && new File(b.filePath).exists()) file = new File(b.filePath);
        System.out.println("  1) getBookByFileName(\"" + fileName + "\") → " + (file != null));

        // 2. booksDir/book/v1/<fileName>
        String booksDir = System.getProperty("tuwa.booksDir", "D:/tuwa-download-site/TuwaServer/data/books");
        if (file == null) {
            File f = new File(booksDir, "book/v1/" + fileName);
            if (f.exists()) file = f;
        }
        System.out.println("  2) book/v1/" + fileName + " → " + (file != null));

        // 3. 按书名查
        if (file == null) {
            Book bb = db.getBookByName(fileName);
            if (bb != null && bb.filePath != null && new File(bb.filePath).exists()) file = new File(bb.filePath);
            System.out.println("  3) getBookByName(\"" + fileName + "\") → " + (file != null));
        }

        // 4. 前缀匹配
        if (file == null) {
            List<Book> all = db.getAllBooks();
            for (Book b3 : all) {
                if (b3.name == null || b3.filePath == null) continue;
                if (b3.name.startsWith(fileName)) {
                    File f = new File(b3.filePath);
                    if (f.exists()) { file = f; break; }
                }
            }
            System.out.println("  4) 前缀匹配 \"" + fileName + "\" → " + (file != null));
        }

        System.out.println("\n最终命中: " + (file == null ? "未找到（仍会 404）" : file.getAbsolutePath()));
        if (file != null) System.out.println("大小: " + file.length() + " 字节");
    }
}
