package com.tuwa.pc.data;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.tuwa.pc.model.Book;
import com.tuwa.pc.model.Device;

/**
 * SQLite 数据库 —— 用 JDBC 替代 Android 的 android.database.sqlite。
 * 单文件数据库，位于应用数据目录 tuwa.db。
 */
public class Database {

    private static Database instance;
    private final Connection conn;

    private Database(File dbFile) throws SQLException {
        File parent = dbFile.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA journal_mode=WAL");
        }
        createTables();
    }

    public static synchronized void init(File dbFile) throws SQLException {
        if (instance == null) {
            instance = new Database(dbFile);
        }
    }

    public static Database get() {
        return instance;
    }

    private void createTables() throws SQLException {
        try (Statement st = conn.createStatement()) {
            // 书籍表
            st.execute("CREATE TABLE IF NOT EXISTS books (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "bookId INTEGER," +
                    "pushId INTEGER," +
                    "name TEXT," +
                    "fileName TEXT," +
                    "filePath TEXT," +
                    "fileSize INTEGER," +
                    "fileExt TEXT," +
                    "categoryId INTEGER," +
                    "category TEXT," +
                    "pressId INTEGER," +
                    "press TEXT," +
                    "planId INTEGER," +
                    "study INTEGER," +
                    "review INTEGER," +
                    "updateTime INTEGER," +
                    "count INTEGER," +
                    "studyMode INTEGER," +
                    "timestamp INTEGER," +
                    "isDownloaded INTEGER," +
                    "pushedToDevice INTEGER," +
                    "totalTime INTEGER," +
                    "totalStudy INTEGER," +
                    "todayStudy INTEGER," +
                    "todayReview INTEGER," +
                    "cover TEXT," +
                    "status INTEGER," +
                    "type INTEGER," +
                    "md5 TEXT," +
                    "grade TEXT," +
                    "url TEXT," +
                    "l1CategoryId INTEGER DEFAULT 0," +
                    "l1CategoryName TEXT DEFAULT ''," +
                    "l2StageId INTEGER DEFAULT 0," +
                    "l2StageName TEXT DEFAULT ''," +
                    "l3GroupId INTEGER DEFAULT 0," +
                    "l3GroupName TEXT DEFAULT ''," +
                    "l4PressId INTEGER DEFAULT 0," +
                    "l4PressName TEXT DEFAULT '')");
            // 【v2.8】兼容旧库：缺列则补
            addColumnIfMissing("books", "l1CategoryId", "INTEGER DEFAULT 0");
            addColumnIfMissing("books", "l1CategoryName", "TEXT DEFAULT ''");
            addColumnIfMissing("books", "l2StageId", "INTEGER DEFAULT 0");
            addColumnIfMissing("books", "l2StageName", "TEXT DEFAULT ''");
            addColumnIfMissing("books", "l3GroupId", "INTEGER DEFAULT 0");
            addColumnIfMissing("books", "l3GroupName", "TEXT DEFAULT ''");
            addColumnIfMissing("books", "l4PressId", "INTEGER DEFAULT 0");
            addColumnIfMissing("books", "l4PressName", "TEXT DEFAULT ''");

            // 设备表
            st.execute("CREATE TABLE IF NOT EXISTS devices (" +
                    "sn TEXT PRIMARY KEY," +
                    "babyId INTEGER," +
                    "babyName TEXT," +
                    "rid INTEGER," +
                    "productName TEXT," +
                    "lastSeen INTEGER," +
                    "accountHash TEXT," +
                    "gender INTEGER DEFAULT 1," +
                    "year INTEGER DEFAULT 0," +
                    "month INTEGER DEFAULT 0," +
                    "grade INTEGER DEFAULT 0," +
                    "testingCovidUrl TEXT DEFAULT ''," +
                    "clientIp TEXT DEFAULT '')");
            // 【v2.9】兼容旧库：设备资料字段缺列则补
            addColumnIfMissing("devices", "gender", "INTEGER DEFAULT 1");
            addColumnIfMissing("devices", "year", "INTEGER DEFAULT 0");
            addColumnIfMissing("devices", "month", "INTEGER DEFAULT 0");
            addColumnIfMissing("devices", "grade", "INTEGER DEFAULT 0");
            addColumnIfMissing("devices", "testingCovidUrl", "TEXT DEFAULT ''");
            addColumnIfMissing("devices", "accountHash", "TEXT");
            // 【v2.14.4】记录设备来源 IP：SN 识别失败时（占位 SN）仍能定位到真实设备
            addColumnIfMissing("devices", "clientIp", "TEXT DEFAULT ''");

            // 设备配置表（每设备的功能开关）
            st.execute("CREATE TABLE IF NOT EXISTS device_config (" +
                    "sn TEXT," +
                    "key TEXT," +
                    "value TEXT," +
                    "PRIMARY KEY (sn, key))");

            // 【v2.8】推送状态表（对齐原版 push_state：一设备一书一条）
            st.execute("CREATE TABLE IF NOT EXISTS push_state (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "sn TEXT NOT NULL," +
                    "bookId INTEGER NOT NULL," +
                    "pushId INTEGER DEFAULT 0," +
                    "pushed INTEGER DEFAULT 0," +
                    "downloaded INTEGER DEFAULT 0," +
                    "pushTime INTEGER DEFAULT 0," +
                    "UNIQUE(sn, bookId))");

            // 【v2.8】通知表（对齐原版 NotificationDatabase）
            st.execute("CREATE TABLE IF NOT EXISTS notifications (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "title TEXT," +
                    "content TEXT," +
                    "type INTEGER DEFAULT 1," +
                    "priority INTEGER DEFAULT 0," +
                    "isRead INTEGER DEFAULT 0," +
                    "createTime INTEGER DEFAULT 0," +
                    "expireTime INTEGER DEFAULT 0," +
                    "actionType INTEGER DEFAULT 0," +
                    "actionData TEXT DEFAULT ''," +
                    "pushId INTEGER DEFAULT 0," +
                    "sn TEXT DEFAULT '')");
            // 【兼容旧库】早期 notifications 表没有 pushId 列，缺则补，避免升级后崩溃
            ensureColumn(st, "notifications", "pushId", "INTEGER DEFAULT 0");
        }
    }

    /** 若表缺少某列则 ALTER 补上（SQLite 兼容升级）。 */
    private void ensureColumn(Statement st, String table, String col, String def) throws SQLException {
        boolean exists = false;
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (col.equalsIgnoreCase(rs.getString("name"))) { exists = true; break; }
            }
        }
        if (!exists) st.execute("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
    }

    private void addColumnIfMissing(String table, String col, String def) {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            boolean found = false;
            while (rs.next()) {
                if (col.equalsIgnoreCase(rs.getString("name"))) { found = true; break; }
            }
            if (!found) st.execute("ALTER TABLE " + table + " ADD COLUMN " + col + " " + def);
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    // ------------------------------------------------------------------
    // 书籍
    // ------------------------------------------------------------------

    public List<Book> getAllBooks() {
        List<Book> list = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM books ORDER BY id")) {
            while (rs.next()) {
                list.add(bookFrom(rs));
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    public Book getBookByName(String name) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM books WHERE name=?")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return bookFrom(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    public Book getBookByFileName(String fileName) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM books WHERE fileName=?")) {
            ps.setString(1, fileName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return bookFrom(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    public Book getBookByPushId(int pushId) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM books WHERE pushId=?")) {
            ps.setInt(1, pushId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return bookFrom(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    public long insertBook(Book b) {
        String sql = "INSERT INTO books (bookId,pushId,name,fileName,filePath,fileSize,fileExt," +
                "categoryId,category,pressId,press,planId,study,review,updateTime,count,studyMode," +
                "timestamp,isDownloaded,pushedToDevice,totalTime,totalStudy,todayStudy,todayReview," +
                "cover,status,type,md5,grade,url," +
                "l1CategoryId,l1CategoryName,l2StageId,l2StageName,l3GroupId,l3GroupName,l4PressId,l4PressName) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            int i = 1;
            ps.setInt(i++, b.bookId);
            ps.setInt(i++, b.pushId);
            ps.setString(i++, b.name);
            ps.setString(i++, b.fileName);
            ps.setString(i++, b.filePath);
            ps.setLong(i++, b.fileSize);
            ps.setString(i++, b.fileExt);
            ps.setInt(i++, b.categoryId);
            ps.setString(i++, b.category);
            ps.setInt(i++, b.pressId);
            ps.setString(i++, b.press);
            ps.setInt(i++, b.planId);
            setNullableInt(ps, i++, b.study);
            setNullableInt(ps, i++, b.review);
            ps.setLong(i++, b.updateTime);
            ps.setInt(i++, b.count);
            ps.setInt(i++, b.studyMode);
            ps.setLong(i++, b.timestamp);
            ps.setInt(i++, b.isDownloaded ? 1 : 0);
            ps.setInt(i++, b.pushedToDevice ? 1 : 0);
            ps.setInt(i++, b.totalTime);
            ps.setInt(i++, b.totalStudy);
            ps.setInt(i++, b.todayStudy);
            ps.setInt(i++, b.todayReview);
            ps.setString(i++, b.cover);
            ps.setInt(i++, b.status);
            ps.setInt(i++, b.type);
            ps.setString(i++, b.md5);
            ps.setString(i++, b.grade);
            ps.setString(i++, b.url);
            ps.setInt(i++, b.l1CategoryId);
            ps.setString(i++, nz(b.l1CategoryName));
            ps.setInt(i++, b.l2StageId);
            ps.setString(i++, nz(b.l2StageName));
            ps.setInt(i++, b.l3GroupId);
            ps.setString(i++, nz(b.l3GroupName));
            ps.setInt(i++, b.l4PressId);
            ps.setString(i++, nz(b.l4PressName));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) return keys.getLong(1);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return -1;
    }

    public void updateBook(Book b) {
        String sql = "UPDATE books SET bookId=?,pushId=?,name=?,fileName=?,filePath=?,fileSize=?," +
                "fileExt=?,categoryId=?,category=?,pressId=?,press=?,planId=?,study=?,review=?," +
                "updateTime=?,count=?,studyMode=?,timestamp=?,isDownloaded=?,pushedToDevice=?," +
                "totalTime=?,totalStudy=?,todayStudy=?,todayReview=?,cover=?,status=?,type=?," +
                "md5=?,grade=?,url=?," +
                "l1CategoryId=?,l1CategoryName=?,l2StageId=?,l2StageName=?,l3GroupId=?,l3GroupName=?,l4PressId=?,l4PressName=? WHERE id=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setInt(i++, b.bookId);
            ps.setInt(i++, b.pushId);
            ps.setString(i++, b.name);
            ps.setString(i++, b.fileName);
            ps.setString(i++, b.filePath);
            ps.setLong(i++, b.fileSize);
            ps.setString(i++, b.fileExt);
            ps.setInt(i++, b.categoryId);
            ps.setString(i++, b.category);
            ps.setInt(i++, b.pressId);
            ps.setString(i++, b.press);
            ps.setInt(i++, b.planId);
            setNullableInt(ps, i++, b.study);
            setNullableInt(ps, i++, b.review);
            ps.setLong(i++, b.updateTime);
            ps.setInt(i++, b.count);
            ps.setInt(i++, b.studyMode);
            ps.setLong(i++, b.timestamp);
            ps.setInt(i++, b.isDownloaded ? 1 : 0);
            ps.setInt(i++, b.pushedToDevice ? 1 : 0);
            ps.setInt(i++, b.totalTime);
            ps.setInt(i++, b.totalStudy);
            ps.setInt(i++, b.todayStudy);
            ps.setInt(i++, b.todayReview);
            ps.setString(i++, b.cover);
            ps.setInt(i++, b.status);
            ps.setInt(i++, b.type);
            ps.setString(i++, b.md5);
            ps.setString(i++, b.grade);
            ps.setString(i++, b.url);
            ps.setInt(i++, b.l1CategoryId);
            ps.setString(i++, nz(b.l1CategoryName));
            ps.setInt(i++, b.l2StageId);
            ps.setString(i++, nz(b.l2StageName));
            ps.setInt(i++, b.l3GroupId);
            ps.setString(i++, nz(b.l3GroupName));
            ps.setInt(i++, b.l4PressId);
            ps.setString(i++, nz(b.l4PressName));
            ps.setLong(i++, b.id);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    public void deleteBook(long id) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM books WHERE id=?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 分配新的 pushId（取当前最大值 +1）。 */
    public int nextPushId() {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(pushId),0) FROM books")) {
            if (rs.next()) return rs.getInt(1) + 1;
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return 1;
    }

    // ------------------------------------------------------------------
    // 设备
    // ------------------------------------------------------------------

    public void upsertDevice(String sn, int babyId, String babyName, int rid, String productName) {
        // 【v2.9】只在插入时写默认资料；更新时只动 lastSeen，保留用户在设备页编辑的资料
        String sql = "INSERT INTO devices (sn,babyId,babyName,rid,productName,lastSeen,accountHash," +
                "gender,year,month,grade,testingCovidUrl) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?,?,?) " +
                "ON CONFLICT(sn) DO UPDATE SET productName=excluded.productName,lastSeen=excluded.lastSeen";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            long now = System.currentTimeMillis();
            ps.setString(1, sn);
            ps.setInt(2, babyId);
            ps.setString(3, babyName);
            ps.setInt(4, rid);
            ps.setString(5, productName);
            ps.setLong(6, now);
            ps.setString(7, "");
            ps.setInt(8, 1);              // gender 默认男
            ps.setInt(9, 0);              // year
            ps.setInt(10, 0);             // month
            ps.setInt(11, 0);             // grade
            ps.setString(12, "");         // testingCovidUrl
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 【v2.9】对齐原版 updateDeviceBabyInfo：保存设备页编辑的昵称/性别/出生年月/年级/核酸码。 */
    public void updateDeviceBabyInfo(String sn, String babyName, int gender, int year, int month,
                                     int grade, String testingCovidUrl) {
        String sql = "UPDATE devices SET babyName=?,gender=?,year=?,month=?,grade=?,testingCovidUrl=? WHERE sn=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, babyName);
            ps.setInt(2, gender);
            ps.setInt(3, year);
            ps.setInt(4, month);
            ps.setInt(5, grade);
            ps.setString(6, testingCovidUrl == null ? "" : testingCovidUrl);
            ps.setString(7, sn);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 【v2.10.1】保存设备登录时上报的真实账号（jgcodeLogin 的 Account 参数）。 */
    public void updateDeviceAccount(String sn, String accountHash) {
        if (sn == null || sn.trim().isEmpty() || accountHash == null || accountHash.trim().isEmpty()) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE devices SET accountHash=? WHERE sn=?")) {
            ps.setString(1, accountHash.trim());
            ps.setString(2, sn);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 【v2.9】读取单个设备完整资料。 */
    public Device getDeviceBySn(String sn) {
        if (sn == null || sn.trim().isEmpty()) return null;
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM devices WHERE sn=?")) {
            ps.setString(1, sn);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return deviceFrom(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    /** 【v2.9】读取全部设备（按最近活动倒序）。 */
    public java.util.List<Device> getAllDevices() {
        java.util.List<Device> list = new java.util.ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM devices ORDER BY lastSeen DESC")) {
            while (rs.next()) list.add(deviceFrom(rs));
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    private Device deviceFrom(ResultSet rs) throws SQLException {
        Device d = new Device();
        d.sn            = rs.getString("sn");
        d.babyId        = rs.getInt("babyId");
        d.babyName      = nvl(rs.getString("babyName"), "");
        d.rid           = rs.getInt("rid");
        d.productName   = nvl(rs.getString("productName"), "");
        d.lastSeen      = rs.getLong("lastSeen");
        d.gender        = rs.getInt("gender");
        d.year          = rs.getInt("year");
        d.month         = rs.getInt("month");
        d.grade         = rs.getInt("grade");
        d.testingCovidUrl = nvl(rs.getString("testingCovidUrl"), "");
        d.accountHash   = nvl(rs.getString("accountHash"), "");
        return d;
    }

    private static String nvl(String s, String def) {
        return (s == null || s.isEmpty()) ? def : s;
    }

    public void updateDeviceSeen(String sn) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE devices SET lastSeen=? WHERE sn=?")) {
            ps.setLong(1, System.currentTimeMillis());
            ps.setString(2, sn);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    public List<String> getAllDeviceSns() {
        List<String> list = new ArrayList<>();
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT sn FROM devices ORDER BY lastSeen DESC")) {
            while (rs.next()) list.add(rs.getString(1));
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    public String defaultDeviceSn() {
        List<String> sns = getAllDeviceSns();
        return sns.isEmpty() ? "" : sns.get(0);
    }

    /**
     * 【v2.14.4】取"真实"设备 SN：跳过占位 SN（AAAA00000000）。
     *
     * <p>占位 SN 是本机在没有真实设备信息时用的默认值，绝不能当成设备身份，
     * 否则推送队列会按 SN=A AAA00000000 关联，设备侧就取不到任何书。</p>
     */
    public String realDeviceSn() {
        for (String sn : getAllDeviceSns()) {
            if (sn != null && !sn.trim().isEmpty() && !isPlaceholderSn(sn)) return sn;
        }
        return "";
    }

    /** 是否是占位 SN。 */
    public static boolean isPlaceholderSn(String sn) {
        if (sn == null) return true;
        String s = sn.trim();
        return s.isEmpty() || s.equals("AAAA00000000") || s.equalsIgnoreCase("tuwa_pc_user");
    }

    public String getDeviceBabyName(String sn) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT babyName FROM devices WHERE sn=?")) {
            ps.setString(1, sn);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String n = rs.getString(1);
                    return n == null ? "" : n;
                }
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return "";
    }

    public String getDeviceProductName(String sn) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT productName FROM devices WHERE sn=?")) {
            ps.setString(1, sn);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String n = rs.getString(1);
                    return (n == null || n.isEmpty()) ? "AI记忆卡" : n;
                }
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return "AI记忆卡";
    }

    // ------------------------------------------------------------------
    // 设备配置
    // ------------------------------------------------------------------

    public String getDeviceConfig(String sn, String key) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT value FROM device_config WHERE sn=? AND key=?")) {
            ps.setString(1, sn);
            ps.setString(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getString(1);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    public void setDeviceConfig(String sn, String key, String value) {
        String sql = "INSERT INTO device_config (sn,key,value) VALUES (?,?,?) " +
                "ON CONFLICT(sn,key) DO UPDATE SET value=?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sn);
            ps.setString(2, key);
            ps.setString(3, value);
            ps.setString(4, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    public Map<String, String> getAllDeviceConfig(String sn) {
        Map<String, String> map = new HashMap<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT key,value FROM device_config WHERE sn=?")) {
            ps.setString(1, sn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) map.put(rs.getString(1), rs.getString(2));
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return map;
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static void setNullableInt(PreparedStatement ps, int idx, Integer v) throws SQLException {
        if (v == null) ps.setNull(idx, java.sql.Types.INTEGER);
        else ps.setInt(idx, v);
    }

    private static Book bookFrom(ResultSet rs) throws SQLException {
        Book b = new Book();
        b.id = rs.getLong("id");
        b.bookId = rs.getInt("bookId");
        b.pushId = rs.getInt("pushId");
        b.name = rs.getString("name");
        b.fileName = rs.getString("fileName");
        b.filePath = rs.getString("filePath");
        b.fileSize = rs.getLong("fileSize");
        b.fileExt = rs.getString("fileExt");
        b.categoryId = rs.getInt("categoryId");
        b.category = rs.getString("category");
        b.pressId = rs.getInt("pressId");
        b.press = rs.getString("press");
        b.planId = rs.getInt("planId");
        int s = rs.getInt("study");
        b.study = rs.wasNull() ? null : s;
        int r = rs.getInt("review");
        b.review = rs.wasNull() ? null : r;
        b.updateTime = rs.getLong("updateTime");
        b.count = rs.getInt("count");
        b.studyMode = rs.getInt("studyMode");
        b.timestamp = rs.getLong("timestamp");
        b.isDownloaded = rs.getInt("isDownloaded") == 1;
        b.pushedToDevice = rs.getInt("pushedToDevice") == 1;
        b.totalTime = rs.getInt("totalTime");
        b.totalStudy = rs.getInt("totalStudy");
        b.todayStudy = rs.getInt("todayStudy");
        b.todayReview = rs.getInt("todayReview");
        b.cover = rs.getString("cover");
        b.status = rs.getInt("status");
        b.type = rs.getInt("type");
        b.md5 = rs.getString("md5");
        b.grade = rs.getString("grade");
        b.url = rs.getString("url");
        b.l1CategoryId = rs.getInt("l1CategoryId");
        b.l1CategoryName = nz(rs.getString("l1CategoryName"));
        b.l2StageId = rs.getInt("l2StageId");
        b.l2StageName = nz(rs.getString("l2StageName"));
        b.l3GroupId = rs.getInt("l3GroupId");
        b.l3GroupName = nz(rs.getString("l3GroupName"));
        b.l4PressId = rs.getInt("l4PressId");
        b.l4PressName = nz(rs.getString("l4PressName"));
        return b;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 安全读取整型列：旧库缺列时返回 0，不抛异常。 */
    private static int getIntSafe(ResultSet rs, String col) {
        try { return rs.getInt(col); } catch (SQLException e) { return 0; }
    }

    // ------------------------------------------------------------------
    // 【v2.8】推送状态（对齐原版 push_state）
    // ------------------------------------------------------------------

    /** 把某书推送到某设备（pushed=1）。 */
    public void markPushed(String sn, int bookId, int pushId) {
        if (sn == null || sn.trim().isEmpty() || bookId <= 0) return;
        String sql = "INSERT INTO push_state (sn,bookId,pushId,pushed,downloaded,pushTime) VALUES (?,?,?,1,0,?) " +
                "ON CONFLICT(sn,bookId) DO UPDATE SET pushId=excluded.pushId, pushed=1, pushTime=excluded.pushTime";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sn);
            ps.setInt(2, bookId);
            ps.setInt(3, pushId);
            ps.setLong(4, System.currentTimeMillis() / 1000);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 取消推送（删除状态行）。 */
    public void removeFromPushQueue(String sn, int bookId) {
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM push_state WHERE sn=? AND bookId=?")) {
            ps.setString(1, sn);
            ps.setInt(2, bookId);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 标记某设备已下载该书（对齐原版 markDownloaded）。 */
    public void markDownloaded(String sn, int pushId) {
        Book b = getBookByPushId(pushId);
        int bookId = b != null ? b.bookId : pushId;
        if (sn == null || sn.trim().isEmpty() || bookId <= 0) return;
        String sql = "INSERT INTO push_state (sn,bookId,pushId,pushed,downloaded,pushTime) VALUES (?,?,?,1,1,?) " +
                "ON CONFLICT(sn,bookId) DO UPDATE SET pushed=1, downloaded=1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sn);
            ps.setInt(2, bookId);
            ps.setInt(3, pushId);
            ps.setLong(4, System.currentTimeMillis() / 1000);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 该设备是否已推送某书。 */
    public boolean isPushed(String sn, int bookId) {
        if (sn == null || sn.trim().isEmpty()) return false;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT pushed FROM push_state WHERE sn=? AND bookId=?")) {
            ps.setString(1, sn);
            ps.setInt(2, bookId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return false;
    }

    /**
     * 【核心】按分类取该设备已推送、未下载、且本地有文件的书。
     * 对齐原版 getPushedBooksByCategory 的 SQL 语义。
     *
     * <p>【v2.14.4】新增按来源 IP 回退：设备上报的 SN 若与推送队列记录的 SN 不一致
     * （常见于 SN 解析失败、被注册成占位值 AAAA00000000 的情况），
     * 严格按 SN 过滤就会查不到任何书，表现为"设备连资源列表都加载不出来"。
     * 此时按设备来源 IP 关联推送记录；仍查不到再回退到全局推送队列。</p>
     */
    public List<Book> getPushedBooksByCategory(String sn, int categoryId) {
        List<Book> list = new ArrayList<>();
        if (sn == null || sn.trim().isEmpty()) sn = defaultDeviceSn();
        String sql = "SELECT b.* FROM books b JOIN push_state p ON b.bookId = p.bookId " +
                "WHERE b.categoryId = ? AND p.sn = ? AND p.pushed = 1 AND p.downloaded = 0 " +
                "AND (b.isDownloaded = 1 OR b.filePath != '') ORDER BY b.bookId DESC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, categoryId);
            ps.setString(2, sn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(bookFrom(rs));
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        if (!list.isEmpty()) return list;

        // 【v2.14.4】按来源 IP 回退：SN 对不上时，用同一 IP 的设备推送记录
        if (clientIp != null && !clientIp.trim().isEmpty()) {
            List<Book> byIp = queryPushedByIp(categoryId);
            if (!byIp.isEmpty()) {
                System.out.println("[wait/download] SN=" + sn + " 查不到，改按设备IP "
                        + clientIp + " 匹配到 " + byIp.size() + " 本");
                return byIp;
            }
        }
        // 仍未匹配到：若全局只有一台设备在推送，就按该设备的队列返回
        List<String> pushSns = getPushStateSns();
        if (pushSns.size() == 1 && !pushSns.get(0).equals(sn)) {
            List<Book> byOther = queryPushedBySn(pushSns.get(0), categoryId);
            if (!byOther.isEmpty()) {
                System.out.println("[wait/download] SN=" + sn + " 查不到，改用唯一推送设备 "
                        + pushSns.get(0) + " 的队列（" + byOther.size() + " 本）");
                return byOther;
            }
        }
        return list;
    }

    /** 按 SN 查该设备已推送未下载的书。 */
    private List<Book> queryPushedBySn(String sn, int categoryId) {
        List<Book> list = new ArrayList<>();
        String sql = "SELECT b.* FROM books b JOIN push_state p ON b.bookId = p.bookId " +
                "WHERE b.categoryId = ? AND p.sn = ? AND p.pushed = 1 AND p.downloaded = 0 " +
                "AND (b.isDownloaded = 1 OR b.filePath != '') ORDER BY b.bookId DESC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, categoryId);
            ps.setString(2, sn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(bookFrom(rs));
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    /**
     * 【v2.14.4】按设备来源 IP 查推送记录：devices.clientIp 记录了最近一次请求该设备的
     * 来源 IP，push_state 里的设备 SN 若能在 devices 表按 clientIp 匹配上，就用那个 SN 查。
     */
    private List<Book> queryPushedByIp(int categoryId) {
        List<Book> list = new ArrayList<>();
        String sql = "SELECT b.* FROM books b JOIN push_state p ON b.bookId = p.bookId " +
                "WHERE b.categoryId = ? AND p.sn IN " +
                "(SELECT sn FROM devices WHERE clientIp = ?) " +
                "AND p.pushed = 1 AND p.downloaded = 0 " +
                "AND (b.isDownloaded = 1 OR b.filePath != '') ORDER BY b.bookId DESC";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, categoryId);
            ps.setString(2, clientIp);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(bookFrom(rs));
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    /** 所有存在推送记录的设备 SN。 */
    private List<String> getPushStateSns() {
        List<String> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT DISTINCT sn FROM push_state");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String s = rs.getString(1);
                if (s != null && !s.trim().isEmpty()) list.add(s);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    /** 【v2.14.4】记录当前请求的来源 IP（用于 SN 识别失败时按 IP 关联设备）。 */
    private static volatile String clientIp = null;

    /** 设置当前请求的来源 IP。 */
    public static void setClientIp(String ip) {
        if (ip != null && !ip.trim().isEmpty()) clientIp = ip.trim();
    }

    /** 取当前请求的来源 IP。 */
    public static String getClientIp() { return clientIp; }

    /** 记录设备来源 IP 到 devices 表。 */
    public void updateDeviceClientIp(String sn, String ip) {
        if (sn == null || sn.trim().isEmpty() || ip == null || ip.trim().isEmpty()) return;
        try (PreparedStatement ps = conn.prepareStatement(
                "UPDATE devices SET clientIp=? WHERE sn=?")) {
            ps.setString(1, ip.trim());
            ps.setString(2, sn.trim());
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 该设备是否曾经有过任何推送记录（不管是否已下载/已删除）。
     *  【v2.10.1】用于区分"新装从未推送"与"推送过但已全部下载/删除"，
     *  后者不能再走兜底把本地书全量吐回，否则设备删掉的书会复活。 */
    public boolean hasAnyPushState(String sn) {
        if (sn == null || sn.trim().isEmpty()) sn = defaultDeviceSn();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM push_state WHERE sn=? LIMIT 1")) {
            ps.setString(1, sn);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return false;
    }

    /** 某设备推送队列（已推送未下载）。 */
    public List<Book> getPushQueue(String sn) {
        List<Book> list = new ArrayList<>();
        if (sn == null || sn.trim().isEmpty()) sn = defaultDeviceSn();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT b.* FROM books b JOIN push_state p ON b.bookId = p.bookId " +
                        "WHERE p.sn=? AND p.pushed=1 AND p.downloaded=0 ORDER BY p.pushTime DESC")) {
            ps.setString(1, sn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) list.add(bookFrom(rs));
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    // ------------------------------------------------------------------
    // 【v2.8】通知
    // ------------------------------------------------------------------

    public long addNotification(String title, String content, int type, String sn) {
        return addNotification(title, content, type, sn, 0);
    }

    /** 【v2.10.1】带真实 pushId 的通知：设备点通知后按此 id 找书。 */
    public long addNotification(String title, String content, int type, String sn, int pushId) {
        String sql = "INSERT INTO notifications (title,content,type,priority,isRead,createTime,expireTime,actionType,actionData,pushId,sn) " +
                "VALUES (?,?,?,0,0,?,0,0,'',?,?)";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, title);
            ps.setString(2, content);
            ps.setInt(3, type);
            ps.setLong(4, System.currentTimeMillis());
            ps.setInt(5, pushId);
            ps.setString(6, sn == null ? "" : sn);
            return ps.executeUpdate() > 0 ? 1 : -1;
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return -1;
    }

    /** 轻量通知数据。 */
    public static class Notification {
        public long id;
        public String title = "";
        public String content = "";
        public int type;
        public int priority;
        public int isRead;
        public long createTime;
        public String sn = "";
        public int pushId;   // 真实书的推送 id（对齐原版 notify.pushId）
    }

    public List<Notification> getDeviceNotifications(int offset, int size, String sn) {
        List<Notification> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM notifications WHERE sn=? OR sn='' ORDER BY createTime DESC LIMIT ? OFFSET ?")) {
            ps.setString(1, sn == null ? "" : sn);
            ps.setInt(2, size);
            ps.setInt(3, offset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Notification n = new Notification();
                    n.id = rs.getLong("id");
                    n.title = nz(rs.getString("title"));
                    n.content = nz(rs.getString("content"));
                    n.type = rs.getInt("type");
                    n.priority = rs.getInt("priority");
                    n.isRead = rs.getInt("isRead");
                    n.createTime = rs.getLong("createTime");
                    n.sn = nz(rs.getString("sn"));
                    n.pushId = getIntSafe(rs, "pushId");
                    list.add(n);
                }
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return list;
    }

    public int getNotificationCount(String sn) {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*) FROM notifications WHERE sn=? OR sn=''")) {
            ps.setString(1, sn == null ? "" : sn);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return 0;
    }

    public Notification getNotificationById(long id) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM notifications WHERE id=?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return notificationFrom(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    /** 【v2.10.1】按书的 pushId 反查最近一条通知。 */
    public Notification getNotificationByPushId(int pushId) {
        if (pushId <= 0) return null;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM notifications WHERE pushId=? ORDER BY createTime DESC LIMIT 1")) {
            ps.setInt(1, pushId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) return notificationFrom(rs);
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    private static Notification notificationFrom(ResultSet rs) throws SQLException {
        Notification n = new Notification();
        n.id = rs.getLong("id");
        n.title = nz(rs.getString("title"));
        n.content = nz(rs.getString("content"));
        n.type = rs.getInt("type");
        n.priority = rs.getInt("priority");
        n.isRead = rs.getInt("isRead");
        n.createTime = rs.getLong("createTime");
        n.sn = nz(rs.getString("sn"));
        n.pushId = getIntSafe(rs, "pushId");
        return n;
    }

    public void markNotificationRead(long id) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE notifications SET isRead=1 WHERE id=?")) {
            ps.setLong(1, id);
            ps.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    /** 一键把某设备所有本地书标记为已推送（未下载），便于快速开箱。 */
    public int pushAllToDevice(String sn) {
        int n = 0;
        for (Book b : getAllBooks()) {
            if (b.bookId <= 0) continue;
            if (b.filePath == null || b.filePath.isEmpty()) continue;
            markPushed(sn, b.bookId, b.pushId);
            n++;
        }
        return n;
    }

    public void close() {
        try {
            if (conn != null && !conn.isClosed()) conn.close();
        } catch (SQLException ignored) {
        }
    }
}
