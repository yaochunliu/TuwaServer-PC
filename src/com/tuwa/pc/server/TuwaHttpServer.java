package com.tuwa.pc.server;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.json.JSONArray;
import org.json.JSONObject;

import com.tuwa.pc.data.Database;
import com.tuwa.pc.data.Prefs;
import com.tuwa.pc.model.Book;
import com.tuwa.pc.model.Device;

/**
 * 途蛙本地 HTTP 服务器 —— 从 Android 版移植全部端点。
 *
 * 固件固定访问「热点网关 IP:80」，本服务器直接监听 80 端口即可，
 * 不需要像 Android 那样走 VPN TUN 层做 TCP 代理。
 */
public class TuwaHttpServer {

    public static final int BUFFER_SIZE = 8192;
    public static final String DOMAIN_API = "prod.study.tuwa.starot.com";
    public static final String DOMAIN_API_APP = "prod.app.tuwa.starot.com";
    public static final String DOMAIN_AUDIO = "t.s3.tuwa.starot.com";
    public static final String DOMAIN_LOGIN = "yunstudy.koo6.cn";
    public static final String DOMAIN_OSS = "p.s3.tuwa.starot.com";
    private static final String TAG = "TuwaHttpServer";

    private final File booksDir;
    private final long[] crc64Table;
    private final ConcurrentHashMap<String, Integer> currentStudyPushId = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger requestCount = new AtomicInteger(0);
    // 【v2.2】工作线程设为 daemon：stop() 里 shutdownNow() 的 interrupt 打不断
    // 阻塞在 socket 读取上的 handleClient（SO_TIMEOUT 30 秒），非 daemon 线程会拖住
    // JVM 退出约 30 秒。daemon 线程则随 JVM 一起结束，关窗口/退出不再被挂起。
    // 【v2.14.8】keep-alive 后连接长期占用线程，从 8 扩到 32，
    // 避免设备连接池（约 12 个并发端口）占满线程池导致新连接无人处理。
    private final ExecutorService threadPool = Executors.newFixedThreadPool(32, r -> {
        Thread t = new Thread(r, "TuwaServer-Worker");
        t.setDaemon(true);
        return t;
    });
    private final List<LogListener> logListeners = new ArrayList<>();
    private ServerSocket serverSocket;
    private long startTime;

    public interface LogListener {
        void onLog(String ip, String method, String msg, int status, String host, String source);
    }

    public void addLogListener(LogListener l) {
        synchronized (logListeners) {
            logListeners.add(l);
        }
    }

    private void fireLog(String ip, String method, String msg, int status, String host, String source) {
        synchronized (logListeners) {
            for (LogListener l : logListeners) {
                try {
                    l.onLog(ip, method, msg, status, host, source);
                } catch (Exception ignored) {
                }
            }
        }
    }

    public TuwaHttpServer(File booksDir) {
        this.booksDir = booksDir;
        // CRC64 表（ECMA 多项式）
        long[] jArr = new long[256];
        for (int i = 0; i < 256; i++) {
            long crc = i;
            for (int j = 0; j < 8; j++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ (-3932672073523589310L) : crc >>> 1;
            }
            jArr[i] = crc;
        }
        this.crc64Table = jArr;
    }

    public boolean isRunning() {
        return running.get();
    }

    public int getTotalRequests() {
        return requestCount.get();
    }

    public long getUptimeMs() {
        return running.get() ? System.currentTimeMillis() - startTime : 0L;
    }

    public boolean start(int port) {
        try {
            serverSocket = new ServerSocket(port);
            running.set(true);
            startTime = System.currentTimeMillis();
            requestCount.set(0);
            System.out.println("[" + TAG + "] 服务器启动成功，端口: " + port);
            Thread t = new Thread(this::acceptLoop, "TuwaServer-Acceptor");
            t.setDaemon(true);
            t.start();
            return true;
        } catch (Exception e) {
            System.err.println("[" + TAG + "] 服务器启动失败: " + e.getMessage());
            running.set(false);
            return false;
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            Socket client = null;
            try {
                client = serverSocket.accept();
            } catch (Exception e) {
                if (running.get()) {
                    // 正常停止时会抛异常
                }
                client = null;
            }
            if (client != null) {
                if (!threadPool.isShutdown()) {
                    final Socket captured = client;
                    try {
                        threadPool.execute(() -> handleClient(captured));
                    } catch (java.util.concurrent.RejectedExecutionException re) {
                        try {
                            captured.close();
                        } catch (Exception ignored) {
                        }
                    }
                } else {
                    try {
                        client.close();
                    } catch (Exception ignored) {
                    }
                }
            } else {
                return;
            }
        }
    }

    public void stop() {
        running.set(false);
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (Exception ignored) {
        }
        threadPool.shutdownNow();
    }

    // ------------------------------------------------------------------
    // 请求处理
    // ------------------------------------------------------------------

    private void handleClient(Socket socket) {
        // 【v2.14.8】keep-alive：在同一个 socket 上循环处理多个请求。
        // 设备（okhttp）连接池会复用连接；此前每次响应后 C 层发 FIN、服务端 close，
        // 导致设备每次刷新列表都要新建 TCP 连接、每次都重新触发 SYN-ACK 竞态。
        // 保持连接后，第一条成功落到本地的连接被设备持续复用，后续请求全程 [LOCAL]。
        try {
            socket.setSoTimeout(30000);
            BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            OutputStream output = socket.getOutputStream();
            String clientIp = socket.getInetAddress() != null
                    ? socket.getInetAddress().getHostAddress() : null;

            while (running.get()) {
                String requestLine = input.readLine();
                if (requestLine == null) break;             // 对端关闭
                if (requestLine.isEmpty()) continue;        // 空闲探测/伪唤醒，继续等
                String[] parts = requestLine.split(" ");
                if (parts.length < 2) break;
                String method = parts[0];
                String rawPath = parts[1];

                Map<String, String> headers = new LinkedHashMap<>();
                String line;
                while ((line = input.readLine()) != null && line.length() > 0) {
                    int colonIndex = line.indexOf(':');
                    if (colonIndex > 0) {
                        headers.put(line.substring(0, colonIndex).trim(), line.substring(colonIndex + 1).trim());
                    }
                }

                int contentLength = 0;
                String clStr = headers.get("Content-Length");
                if (clStr != null) {
                    try {
                        contentLength = Integer.parseInt(clStr.trim());
                    } catch (Exception ignored) {
                    }
                }
                String body = "";
                if (contentLength > 0) {
                    char[] buffer = new char[contentLength];
                    int read = 0;
                    while (read < contentLength) {
                        int r = input.read(buffer, read, contentLength - read);
                        if (r == -1) break;
                        read += r;
                    }
                    body = new String(buffer, 0, read);
                }

                String hostHeader = headers.get("Host");
                String host = "";
                if (hostHeader != null) {
                    int ci = hostHeader.indexOf(':');
                    host = ci > 0 ? hostHeader.substring(0, ci) : hostHeader;
                }

                requestCount.incrementAndGet();
                // 【v2.14.4】记录来源 IP：SN 识别失败时用于按 IP 关联推送队列
                Database.setClientIp(clientIp);
                int statusCode = routeRequest(method, rawPath, host, headers, body, output);

                String pathOnly = rawPath.contains("?") ? rawPath.substring(0, rawPath.indexOf('?')) : rawPath;
                fireLog(clientIp != null ? clientIp : "",
                        method, "[LOCAL] " + pathOnly, statusCode, host, "local");
                output.flush();

                // 客户端显式要求 close 时不再复用
                String connHeader = headers.get("Connection");
                if (connHeader != null && "close".equalsIgnoreCase(connHeader.trim())) break;
            }
        } catch (java.net.SocketTimeoutException ignored) {
            // 空闲超时：正常结束（设备轮询间隔内有复用则不会触发）
        } catch (Exception e) {
            try {
                String errMsg = e.getMessage() != null ? e.getMessage().replace("\"", "'") : "unknown";
                String errBody = "{\"code\":500,\"message\":\"server error: " + errMsg + "\",\"data\":null}";
                byte[] bytes = errBody.getBytes(StandardCharsets.UTF_8);
                OutputStream out = socket.getOutputStream();
                out.write(("HTTP/1.1 500 Internal Server Error\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                        + bytes.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.write(bytes);
                out.flush();
            } catch (Exception ignored) {
            }
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private int routeRequest(String method, String rawPath, String host,
                             Map<String, String> headers, String body, OutputStream output) {
        try {
            String path = rawPath;
            String queryStr = "";
            int qi = rawPath.indexOf('?');
            if (qi >= 0) {
                path = rawPath.substring(0, qi);
                queryStr = rawPath.substring(qi + 1);
            }
            Map<String, String> query = parseQuery(queryStr);

            if (host.equals(DOMAIN_LOGIN)) {
                return handleLogin(method, path, body, output);
            }
            if (host.equals(DOMAIN_API) || host.equals(DOMAIN_API_APP)) {
                return handleApi(method, path, query, headers, body, output);
            }
            if (host.equals(DOMAIN_OSS) || host.equals(DOMAIN_AUDIO)) {
                return handleOss(method, path, headers, output);
            }
            if (path.startsWith("/Apiv/")) {
                return handleLogin(method, path, body, output);
            }
            if (path.startsWith("/book/v1/") || path.startsWith("/book/custom_v1/")) {
                return handleOss(method, path, headers, output);
            }
            if (path.startsWith("/wms/") || path.startsWith("/ums/")) {
                return handleApi(method, path, query, headers, body, output);
            }
            return sendJsonResponse(output, 404, new JSONObject().put("error", "Not Found"));
        } catch (Exception e) {
            e.printStackTrace();
            try {
                return sendJsonResponse(output, 500,
                        new JSONObject().put("code", 500).put("message", "server error: " + e.getMessage()).put("data", JSONObject.NULL));
            } catch (Exception ignored) {
                return 500;
            }
        }
    }

    private Map<String, String> parseQuery(String q) {
        Map<String, String> map = new LinkedHashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) {
                String key, val;
                try {
                    key = URLDecoder.decode(pair.substring(0, i), "UTF-8");
                    val = URLDecoder.decode(pair.substring(i + 1), "UTF-8");
                } catch (Exception e) {
                    key = pair.substring(0, i);
                    val = pair.substring(i + 1);
                }
                map.put(key, val);
                // 【v2.14.4】参数名大小写不敏感：设备上报的键名可能是 jgcode / Jgcode /
                // JGCode 等任意大小写形式，原实现大小写敏感会取不到值，
                // 导致设备注册成占位 SN（AAAA00000000），推送队列按 SN 查不到书，
                // 表现为"设备连资源列表都加载不出来"。
                map.putIfAbsent(key.toLowerCase(Locale.ROOT), val);
            } else if (!pair.isEmpty()) {
                map.put(pair, "");
                map.putIfAbsent(pair.toLowerCase(Locale.ROOT), "");
            }
        }
        return map;
    }

    /** 取参数，先按原名再按小写名找（大小写不敏感）。 */
    private static String param(Map<String, String> params, String name) {
        String v = params.get(name);
        if (v != null) return v;
        return params.get(name.toLowerCase(Locale.ROOT));
    }

    private Map<String, String> parseFormBody(String body) {
        return parseQuery(body);
    }

    private static int parseInt(String s, int def) {
        if (s == null || s.trim().isEmpty()) return def;
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static int parseIntDef(String s, int def) {
        return parseInt(s, def);
    }

    // ------------------------------------------------------------------
    // 登录
    // ------------------------------------------------------------------

    private int handleLogin(String method, String path, String body, OutputStream output) throws Exception {
        if ("POST".equals(method) && "/Apiv/Zhuanti/getIdRadioData".equals(path)) {
            return handleZhuantiRadio(output);
        }
        if ("POST".equals(method) && "/Apiv/Users/jgcodeLogin".equals(path)) {
            Map<String, String> params = parseFormBody(body);
            String account = param(params, "Account");
            if (account == null) account = Prefs.get().getAccountHash();
            String jgcode = param(params, "jgcode");
            if (jgcode == null || jgcode.trim().isEmpty()) jgcode = Prefs.get().getDeviceSn();

            Database db = Database.get();
            if (db != null) {
                db.upsertDevice(jgcode, 0, Prefs.get().getBabyName(), 0, Prefs.get().getProductName());
                // 【v2.14.4】记录来源 IP，SN 识别失败时可按 IP 关联推送队列
                db.updateDeviceClientIp(jgcode, Database.getClientIp());
                // 【v2.10.1】抓包实证：设备登录上报 Account=ACC<32位hex>，旧版只用于生成 token、
                // 未落库，导致设备页"账号"永远显示假默认值 tuwa_pc_user。这里保存真实账号。
                db.updateDeviceAccount(jgcode, account);
                System.out.println("[jgcodeLogin] sn=" + jgcode + " 账号=" + account
                        + " 来源IP=" + Database.getClientIp());
            }
            String token = TokenGenerator.INSTANCE.generateLoginToken(jgcode, account);
            JSONObject response = new JSONObject();
            response.put("code", 9);
            response.put("message", "登录成功");
            response.put("token", token);
            // 【v2.14.5】部分固件直接从登录响应读 base；同时给出本地地址作为兜底。
            response.put("base", "http://" + (Prefs.get() != null
                    ? Prefs.get().getHotspotIp() : "192.168.137.1"));
            return sendJsonResponse(output, 200, response);
        }
        return sendJsonResponse(output, 404, new JSONObject().put("error", "Not Found"));
    }

    /**
     * 【v2.14.5】设备激活/刷新 token 接口。
     *
     * <p>固件从响应的 data.base 读取书籍下载服务器地址（见固件字符串
     * "base" / "get baseurl failed" / "http://p.s3.tuwa.starot.com"）。
     * 旧版 PC 服务端没有这个路由，设备拿到 404 后使用固件默认官方 OSS，
     * 于是 wait/download 列表虽然是本地返回的，后续 /book/v1/*.hd 却跑去官方服务器。
     * 这里把 base 明确指向热点网关，设备会直接连本机 80 端口下载。</p>
     *
     * <p>同时返回两套字段名：安卓端来源用 token/expired；固件 token 模块用
     * access_token/refresh_token/expires_in/created_at。全部填本地值以兼容不同固件。</p>
     */
    private int handleToken(Map<String, String> query, OutputStream output) throws Exception {
        String sn = query != null ? query.get("sn") : null;
        if (sn == null || sn.trim().isEmpty()) sn = "";
        long now = System.currentTimeMillis() / 1000;
        long ttl = 30 * 86400L;
        long expired = now + ttl;
        String token = TokenGenerator.INSTANCE.generateStudyToken(sn, 30);
        String base = "http://" + (Prefs.get() != null ? Prefs.get().getHotspotIp() : "192.168.137.1");

        JSONObject data = new JSONObject();
        data.put("token", token);
        data.put("expired", expired);
        data.put("base", base);
        data.put("access_token", token);
        data.put("refresh_token", token);
        data.put("expires_in", ttl);
        data.put("created_at", now);

        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        System.out.println("[wms/token] sn=" + sn + " base=" + base);
        return sendJsonResponse(output, 200, resp);
    }

    private String resolveDeviceSn(String token) {
        String sn = TokenGenerator.INSTANCE.resolveDeviceSn(token);
        if (!sn.isEmpty() && !Database.isPlaceholderSn(sn)) {
            Database db = Database.get();
            if (db != null) {
                db.updateDeviceSeen(sn);
                // 【v2.14.4】记录来源 IP，SN 解析失败时可按 IP 关联推送队列
                db.updateDeviceClientIp(sn, Database.getClientIp());
            }
            return sn;
        }
        Database db = Database.get();
        // 【v2.14.4】token 里没解出可用 SN 时，用最近活跃的真实设备（跳过占位 SN），
        // 不能把占位值当设备身份，否则推送队列按 SN 查不到书，设备加载不出资源列表。
        if (db != null) {
            String real = db.realDeviceSn();
            if (!real.isEmpty()) return real;
        }
        return db != null ? db.defaultDeviceSn() : Prefs.get().getDeviceSn();
    }

    // ------------------------------------------------------------------
    // API 路由
    // ------------------------------------------------------------------

    private int handleApi(String method, String path, Map<String, String> query,
                          Map<String, String> headers, String body, OutputStream output) throws Exception {
        // 【v2.14.5】token 接口在设备鉴权之前调用，不能依赖 Authorization/Prefs，
        // 放在最前面处理，避免未登录的激活请求被 resolveDeviceSn 误伤。
        if ("/wms/token".equals(path) || "/wms/token/refresh".equals(path)) {
            return handleToken(query, output);
        }

        String token = TokenGenerator.INSTANCE.extractToken(headers.get("Authorization"));
        String deviceSn = resolveDeviceSn(token);

        if ("GET".equals(method) && "/wms/firm/config/info".equals(path)) {
            return handleFirmConfig(query, output, deviceSn);
        }
        if ("GET".equals(method) && "/wms/book/plan".equals(path)) {
            return handleBookPlan(query, output, deviceSn);
        }
        if ("GET".equals(method) && "/wms/wait/download".equals(path)) {
            return handleWaitDownload(query, output, deviceSn);
        }
        if ("GET".equals(method) && "/wms/book/push/info/list".equals(path)) {
            return handlePushInfoList(query, output);
        }
        if ("GET".equals(method) && ("/wms/notify".equals(path) || "/ums/notify".equals(path))) {
            return handleNotify(query, output, deviceSn);
        }
        if ("GET".equals(method) && "/wms/push/detail".equals(path)) {
            return handlePushDetail(query, output);
        }
        if ("GET".equals(method) && "/wms/baby".equals(path)) {
            return handleBaby(output, deviceSn);
        }
        if ("POST".equals(method) && "/wms/report/download".equals(path)) {
            return handleReportDownload(query, output, deviceSn);
        }
        if ("POST".equals(method) && "/wms/report/delete".equals(path)) {
            return handleReportDelete(query, output, deviceSn);
        }
        if ("POST".equals(method) && "/wms/report/time/length".equals(path)) {
            return handleReportTimeLength(body, output, deviceSn);
        }
        if ("POST".equals(method) && "/wms/report/day".equals(path)) {
            return handleReportDay(query, output, deviceSn);
        }
        if ("POST".equals(method) && "/wms/config/update/function".equals(path)) {
            return handleConfigUpdateFunction(query, body, output, deviceSn);
        }
        if ("GET".equals(method) && "/wms/config/info/function".equals(path)) {
            return handleConfigInfoFunction(query, output, deviceSn);
        }
        if ("GET".equals(method) && "/wms/function/info".equals(path)) {
            return handleFunctionInfo(query, output, deviceSn);
        }
        if ("POST".equals(method) && "/Apiv/Zhuanti/getIdRadioData".equals(path)) {
            return handleZhuantiRadio(output);
        }
        System.out.println("[WARN] 404 未匹配路由: " + method + " " + path);
        return sendJsonResponse(output, 404, new JSONObject().put("error", "Not Found"));
    }

    // ---- 设备配置读取（先查设备级，再查全局默认） ----

    private String devStr(String sn, String key, String def) {
        Database db = Database.get();
        if (db != null) {
            String v = db.getDeviceConfig(sn, key);
            if (v != null) return v;
        }
        return def;
    }

    private int devInt(String sn, String key, int def) {
        String v = devStr(sn, key, null);
        if (v != null) {
            try {
                return Integer.parseInt(v.trim());
            } catch (Exception ignored) {
            }
        }
        return def;
    }

    private boolean devBool(String sn, String key, boolean def) {
        String v = devStr(sn, key, null);
        if (v == null) return def;
        return v.equals("1") || v.equalsIgnoreCase("true");
    }

    // ---- 固件配置 ----

    private int handleFirmConfig(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        String sn = (deviceSn == null || deviceSn.trim().isEmpty())
                ? (Database.get() != null ? Database.get().defaultDeviceSn() : Prefs.get().getDeviceSn())
                : deviceSn;
        Prefs p = Prefs.get();
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        JSONObject data = new JSONObject();
        data.put("ver", devStr(sn, "ver", p.getFirmwareVersion()));
        data.put("force", devInt(sn, "force", p.getFirmwareForce()));
        data.put("firmInfo", devStr(sn, "firmInfo", p.getFirmwareInfo()));
        data.put("gameInfo", devStr(sn, "gameInfo", p.getGameInfo()));
        data.put("firm", firmComp(sn, "firm", "/firmware/study_v2_channel/{ver}/xr_system_gen2.img"));
        JSONArray games = new JSONArray();
        games.put(firmComp(sn, "game0", "/firmware/study_v2_channel/{ver}/game_psram.bin"));
        games.put(firmComp(sn, "game1", "/firmware/study_v2_channel/{ver}/ts.bin"));
        data.put("game", games);
        data.put("dict", firmComp(sn, "dict", "/firmware/study_v2/dict/dict01020005.tc"));
        data.put("res", firmComp(sn, "res", "/firmware/study_v2/res/res01020002.bin"));
        data.put("train", firmComp(sn, "train", "/firmware/study_v2/train/train01020001.bin"));
        data.put("duel", firmComp(sn, "duel", "/firmware/study_v2/duel/duel01020000.bin"));
        data.put("trails", firmComp(sn, "trails", "/firmware/study_v2/trails/trails01020002.bin"));
        data.put("fontlib", firmComp(sn, "fontlib", "/firmware/study_v2/font/ttf_upg_04.bin"));
        data.put("forceVer", devStr(sn, "forceVer", p.getFirmwareForceVer()));

        JSONObject cfg = new JSONObject();
        cfg.put("aiLock", devBool(sn, "aiLock", p.getAiLocked()) ? 1 : 0);
        cfg.put("aiStatus", devBool(sn, "aiStatus", p.getAiStatus()) ? 1 : 0);
        cfg.put("gameLock", devBool(sn, "gameLock", p.getGameLock()) ? 1 : 0);
        cfg.put("gameStatus", devBool(sn, "gameStatus", p.getGameStatus()) ? 1 : 0);
        cfg.put("gameRecreationStatus", devBool(sn, "gameRecreationStatus", p.getGameRecreationStatus()) ? 1 : 0);
        cfg.put("wordCutLock", devBool(sn, "wordCutLock", p.getWordCutLocked()) ? 1 : 0);
        cfg.put("wordCutStatus", devBool(sn, "wordCutStatus", p.getWordCutStatus()) ? 1 : 0);
        cfg.put("wordCutStudyStatus", devBool(sn, "wordCutStudyStatus", p.getWordCutStudyStatus()) ? 1 : 0);
        cfg.put("wordCutBattleStatus", devBool(sn, "wordCutBattleStatus", p.getWordCutBattleStatus()) ? 1 : 0);
        cfg.put("memoryLock", devBool(sn, "memoryLock", p.getMemoryLocked()) ? 1 : 0);
        cfg.put("memoryStatus", devBool(sn, "memoryStatus", p.getMemoryStatus()) ? 1 : 0);
        cfg.put("focusLock", devBool(sn, "focusLock", p.getFocusLocked()) ? 1 : 0);
        cfg.put("focusStatus", devBool(sn, "focusStatus", p.getFocusStatus()) ? 1 : 0);
        cfg.put("arithmeticLock", devBool(sn, "arithmeticLock", p.getArithmeticLocked()) ? 1 : 0);
        cfg.put("arithmeticStatus", devBool(sn, "arithmeticStatus", p.getArithmeticStatus()) ? 1 : 0);
        cfg.put("arithmeticBattleStatus", devBool(sn, "arithmeticBattleStatus", p.getArithmeticBattleStatus()) ? 1 : 0);
        cfg.put("arithmeticGrade", devInt(sn, "arithmeticGrade", p.getArithmeticGrade()));
        cfg.put("arithmeticType", devStr(sn, "arithmeticType", p.getArithmeticType()));
        cfg.put("arithmeticTimeLimit", devInt(sn, "arithmeticTimeLimit", p.getArithmeticTimeLimit()));
        cfg.put("arithmeticErrLimit", devInt(sn, "arithmeticErrLimit", p.getArithmeticErrLimit()));
        cfg.put("themeLock", devBool(sn, "themeLock", p.getThemeLocked()) ? 1 : 0);
        cfg.put("themeInterestModeStatus", devBool(sn, "themeInterestModeStatus", p.getThemeInterestModeStatus()) ? 1 : 0);
        cfg.put("themeInterestModeDayCount", devInt(sn, "themeInterestModeDayCount", p.getThemeInterestModeDayCount()));
        cfg.put("themeFieldDayCount", devInt(sn, "themeFieldDayCount", p.getThemeFieldDayCount()));
        cfg.put("themeFieldGrade", devInt(sn, "themeFieldGrade", p.getThemeFieldGrade()));
        cfg.put("themeFieldType", devStr(sn, "themeFieldType", p.getThemeFieldType()));
        cfg.put("themeFeedDayCount", devInt(sn, "themeFeedDayCount", p.getThemeFeedDayCount()));
        cfg.put("themeFeedGrade", devInt(sn, "themeFeedGrade", p.getThemeFeedGrade()));
        cfg.put("todayScore", devInt(sn, "todayScore", p.getTodayScore()));
        cfg.put("coin", devInt(sn, "coin", p.getCoin()));
        cfg.put("totalScore", devInt(sn, "coin", p.getCoin()));
        cfg.put("point", devInt(sn, "coin", p.getCoin()));
        cfg.put("gold", devInt(sn, "coin", p.getCoin()));
        cfg.put("balance", devInt(sn, "coin", p.getCoin()));
        data.put("config", cfg);
        resp.put("data", data);
        return sendJsonResponse(output, 200, resp);
    }

    private JSONObject firmComp(String sn, String component, String urlTemplate) throws Exception {
        JSONObject o = new JSONObject();
        o.put("name", devStr(sn, component + "_name", ""));
        o.put("size", Long.parseLong(devStr(sn, component + "_size", "0")));
        o.put("md5", devStr(sn, component + "_md5", ""));
        String url = devStr(sn, component + "_url", urlTemplate);
        url = url.replace("{ver}", devStr(sn, "ver", Prefs.get().getFirmwareVersion()));
        o.put("url", url);
        return o;
    }

    // ---- 书本计划 ----

    private int handleBookPlan(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        Database db = Database.get();
        Book book = null;
        // 【v2.10.1】原版设备发的是 ?pId=xxx（抓包实证），旧版只读 pushId 导致返回空计划
        String pushIdStr = query.get("pId");
        if (pushIdStr == null) pushIdStr = query.get("pushId");
        if (pushIdStr != null) {
            try {
                book = db.getBookByPushId(Integer.parseInt(pushIdStr.trim()));
            } catch (Exception ignored) {
            }
        }
        JSONObject planData;
        if (book != null) {
            planData = new JSONObject();
            planData.put("pushId", book.pushId);
            planData.put("id", book.planId);
            planData.put("study", book.study == null ? 0 : book.study);
            planData.put("review", book.review == null ? 0 : book.review);
            planData.put("updateTime", book.updateTime);
            planData.put("downloadUrl", book.getDownloadUrl());
        } else {
            int pId = 0;
            if (pushIdStr != null) {
                try {
                    pId = Integer.parseInt(pushIdStr.trim());
                } catch (Exception ignored) {
                }
            }
            planData = new JSONObject();
            planData.put("pushId", pId);
            planData.put("id", 0);
            planData.put("study", 0);
            planData.put("review", 0);
            planData.put("updateTime", 0);
            planData.put("downloadUrl", "");
        }
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", planData);
        return sendJsonResponse(output, 200, resp);
    }

    // ---- 待下载列表（v2.8：按 cId 分类 + 推送状态过滤 + 分页，对齐原版） ----

    private int handleWaitDownload(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        Database db = Database.get();
        int cId = parseIntDef(query.get("cId"), 1);
        int offset = parseInt(query.get("offset"), 0);
        int size = parseInt(query.get("size"), 3);
        String sn = (deviceSn == null || deviceSn.trim().isEmpty())
                ? (db != null ? db.defaultDeviceSn() : "") : deviceSn;

        // 对齐原版 getPushedBooksByCategory：按分类 + 已推送未下载 + 本地有文件
        List<Book> candidates = db != null ? db.getPushedBooksByCategory(sn, cId) : new java.util.ArrayList<>();
        // 【兼容回退】若从未推送过任何书（新装/老用户），则把本地有文件的书按分类兜底返回，
        // 保证"导入即能读"。一旦用户用过推送按钮（push_state 有记录），则严格按推送队列走。
        // 【v2.10.1】原用 getPushQueue().isEmpty() 判断：书被删除/全部下载后该队列会变空，
        // 兜底又把本地书全量吐回，造成"删掉的书复活"。改为判断"是否曾有任何推送记录"。
        if (candidates.isEmpty() && db != null && !db.hasAnyPushState(sn)) {
            List<Book> all = db.getAllBooks();
            candidates = new java.util.ArrayList<>();
            for (Book b : all) {
                if (b.categoryId == cId && b.filePath != null && !b.filePath.isEmpty()) candidates.add(b);
            }
        }
        int total = candidates.size();
        int from = Math.min(Math.max(offset, 0), total);
        int to = Math.min(from + Math.max(size, 1), total);
        List<Book> page = candidates.subList(from, to);

        JSONArray list = new JSONArray();
        for (Book b : page) {
            list.put(toResponseMap(b));
        }
        JSONObject data = new JSONObject();
        data.put("total", total);
        data.put("list", list);
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        System.out.println("[wait/download] cId=" + cId + " sn=" + sn + " 候选" + total + " 本, 返回" + page.size() + " 本");
        return sendJsonResponse(output, 200, resp);
    }

    /** wait/download 单条响应字段（对齐原版 Book.toResponseMap）。 */
    private JSONObject toResponseMap(Book b) throws Exception {
        JSONObject o = new JSONObject();
        o.put("pushId", b.pushId);
        o.put("bookId", b.bookId);
        o.put("url", b.getDownloadUrl());
        o.put("size", b.fileSize);
        String md5 = (b.md5 == null || b.md5.trim().isEmpty()) ? "" : b.md5.toUpperCase(java.util.Locale.ROOT);
        o.put("md5", md5);
        o.put("planId", b.planId);
        o.put("study", b.study == null ? JSONObject.NULL : b.study);
        o.put("review", b.review == null ? JSONObject.NULL : b.review);
        o.put("updateTime", b.updateTime);
        o.put("pressId", b.pressId);
        o.put("press", b.press == null ? "" : b.press);
        o.put("time", System.currentTimeMillis() / 1000);
        o.put("type", b.type);
        o.put("name", b.name);
        o.put("count", b.count);
        o.put("studyMode", b.studyMode);
        return o;
    }

    // ---- 推送信息列表（v2.8：按 pushIds 返回书详情，对齐原版） ----

    private int handlePushInfoList(Map<String, String> query, OutputStream output) throws Exception {
        String pushIdsStr = query.get("pushIds");
        if (pushIdsStr == null) pushIdsStr = "";
        JSONArray list = new JSONArray();
        Database db = Database.get();
        for (String part : pushIdsStr.split(",")) {
            int pushId = parseInt(part.trim(), 0);
            if (pushId <= 0) continue;
            Book b = db != null ? db.getBookByPushId(pushId) : null;
            JSONObject o = new JSONObject();
            o.put("pushId", pushId);
            o.put("id", JSONObject.NULL);
            o.put("study", JSONObject.NULL);
            o.put("review", JSONObject.NULL);
            o.put("updateTime", b != null ? b.updateTime : 0);
            o.put("downloadUrl", b != null ? b.getDownloadUrl() : "");
            String md5 = (b == null || b.md5 == null || b.md5.isEmpty()) ? "" : b.md5.toUpperCase(java.util.Locale.ROOT);
            o.put("md5", md5);
            o.put("size", b != null ? b.fileSize : 0);
            list.put(o);
        }
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", list);
        return sendJsonResponse(output, 200, resp);
    }

    // ---- 推送详情（v2.8：按 pId 返回通知详情，对齐原版） ----

    private int handlePushDetail(Map<String, String> query, OutputStream output) throws Exception {
        int pId = parseInt(query.get("pId"), parseInt(query.get("pushId"), 0));
        Database db = Database.get();
        Database.Notification n = db != null ? db.getNotificationById(pId) : null;
        // 【v2.10.1】按通知 id 查不到时，再按书的 pushId 反查通知（设备点通知传的是 pushId）
        if (n == null && db != null) n = db.getNotificationByPushId(pId);
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        if (n != null) {
            JSONObject o = new JSONObject();
            int realPushId = (n.pushId > 0) ? n.pushId : (int) n.id;
            o.put("id", n.id);
            o.put("pId", realPushId);
            o.put("pushId", realPushId);
            o.put("title", n.title);
            o.put("name", n.title);
            o.put("content", n.content);
            o.put("desc", n.content);
            o.put("description", n.content);
            o.put("type", n.type);
            o.put("create", n.createTime);
            o.put("time", n.createTime);
            o.put("createTime", n.createTime);
            o.put("isRead", n.isRead);
            o.put("download", 1);
            o.put("del", 0);
            resp.put("data", o);
            if (db != null) db.markNotificationRead(n.id);
        } else {
            resp.put("data", JSONObject.NULL);
        }
        return sendJsonResponse(output, 200, resp);
    }

    // ---- 通知（v2.8：返回真实通知列表，对齐原版） ----

    private int handleNotify(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        Database db = Database.get();
        int page = parseInt(query.get("page"), 1);
        int size = parseInt(query.get("size"), 10);
        int offset = parseInt(query.get("offset"), (page - 1) * size);
        String sn = (deviceSn == null || deviceSn.trim().isEmpty())
                ? (db != null ? db.defaultDeviceSn() : "") : deviceSn;
        java.util.List<Database.Notification> notes = db != null ? db.getDeviceNotifications(offset, size, sn) : new java.util.ArrayList<>();
        int total = db != null ? db.getNotificationCount(sn) : 0;
        JSONArray list = new JSONArray();
        for (Database.Notification n : notes) {
            JSONObject o = new JSONObject();
            // 【v2.10.1】pushId 必须是书的推送 id（原版 notify.pushId≠id）；
            // 旧库通知没存 pushId 时为 0，回退到 n.id，避免把通知 id 当书 id 传给设备
            int realPushId = (n.pushId > 0) ? n.pushId : (int) n.id;
            o.put("id", n.id);
            o.put("pId", realPushId);
            o.put("pushId", realPushId);
            o.put("title", n.title);
            o.put("name", n.title);
            o.put("content", n.content);
            o.put("desc", n.content);
            o.put("type", n.type);
            o.put("create", n.createTime);
            o.put("time", n.createTime);
            o.put("isRead", n.isRead);
            o.put("download", 1);
            o.put("del", 0);
            list.put(o);
        }
        JSONObject data = new JSONObject();
        data.put("total", total);
        data.put("list", list);
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        return sendJsonResponse(output, 200, resp);
    }

    // ---- 宝贝信息（对齐原版 baby 字段） ----

    private int handleBaby(OutputStream output, String deviceSn) throws Exception {
        Database db = Database.get();
        String sn = (deviceSn == null || deviceSn.trim().isEmpty())
                ? (db != null ? db.defaultDeviceSn() : Prefs.get().getDeviceSn()) : deviceSn;
        // 【v2.9】对齐原版：从设备表读真实资料（昵称/性别/出生年月/年级/核酸码），
        // 设备页编辑后学习机下次请求 /wms/baby 即拿到新值并显示。
        Device dev = (db != null) ? db.getDeviceBySn(sn) : null;
        String babyName = dev != null ? dev.babyName : (db != null ? db.getDeviceBabyName(sn) : Prefs.get().getBabyName());
        if (babyName == null || babyName.isEmpty()) babyName = "小朋友";
        int babyId  = dev != null ? dev.babyId : 0;
        int gender  = dev != null ? dev.gender : 1;
        int year    = dev != null ? dev.year : 0;
        int month   = dev != null ? dev.month : 0;
        int grade   = dev != null ? dev.grade : 0;
        String covid = (dev != null && dev.testingCovidUrl != null) ? dev.testingCovidUrl : "";
        JSONObject data = new JSONObject();
        data.put("id", babyId);
        data.put("gender", gender);
        data.put("year", year);
        data.put("month", month);
        data.put("grade", grade);
        data.put("nickname", babyName);
        data.put("babyName", babyName);
        data.put("sn", sn);
        data.put("testingCovidUrl", covid);
        data.put("avatar", "");
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        return sendJsonResponse(output, 200, resp);
    }

    // ---- 上报类 ----

    private int handleReportDownload(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        int pushId = parseInt(query.get("pId"), parseInt(query.get("pushId"), 0));
        if (pushId != 0) {
            currentStudyPushId.put(deviceSn, pushId);
            Database db = Database.get();
            String sn = (deviceSn == null || deviceSn.trim().isEmpty())
                    ? (db != null ? db.defaultDeviceSn() : "") : deviceSn;
            if (db != null) db.markDownloaded(sn, pushId);
        }
        return ok(output);
    }

    private int handleReportDelete(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        // 【v2.10.1】抓包实证：设备删除电子书后上报 POST /wms/report/delete?pId=<pushId>。
        // 原版会把该书从该设备待下载队列移除；旧版这里是空实现，只回 ok 不清状态，
        // 导致设备下次同步 wait/download 时"删掉的书又复活"。这里按 pushId 清推送状态。
        String pIdStr = query.get("pId");
        if (pIdStr == null) pIdStr = query.get("pushId");
        int pushId = parseInt(pIdStr, 0);
        Database db = Database.get();
        if (db != null && pushId > 0) {
            Book b = db.getBookByPushId(pushId);
            String sn = (deviceSn == null || deviceSn.trim().isEmpty())
                    ? db.defaultDeviceSn() : deviceSn;
            if (b != null) {
                // 标记 downloaded=1（而非删除整行）：书从待下载列表消失，但保留"曾推送过"记录，
                // 避免兜底逻辑把本地书全量吐回造成复活。
                db.markDownloaded(sn, pushId);
                System.out.println("[report/delete] 已标记删除 sn=" + sn
                        + " pushId=" + pushId + " 《" + b.name + "》");
            } else {
                System.out.println("[report/delete] pushId=" + pushId + " 未找到对应书，忽略");
            }
        }
        return ok(output);
    }

    private int handleReportTimeLength(String body, OutputStream output, String deviceSn) throws Exception {
        if (body != null && !body.trim().isEmpty()) {
            try {
                JSONObject o = new JSONObject(body);
                int pushId = o.optInt("pushId", 0);
                int timeLength = o.optInt("timeLength", 0);
                Database db = Database.get();
                if (db != null && pushId != 0) {
                    Book b = db.getBookByPushId(pushId);
                    if (b != null) {
                        b.totalTime += timeLength;
                        db.updateBook(b);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return ok(output);
    }

    private int handleReportDay(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        return ok(output);
    }

    private int ok(OutputStream output) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", JSONObject.NULL);
        return sendJsonResponse(output, 200, resp);
    }

    // ---- 功能开关 ----

    private int handleConfigUpdateFunction(Map<String, String> query, String body, OutputStream output, String deviceSn) throws Exception {
        Database db = Database.get();
        String sn = (deviceSn == null || deviceSn.trim().isEmpty()) ? db.defaultDeviceSn() : deviceSn;
        if (body != null && !body.trim().isEmpty()) {
            JSONObject obj = new JSONObject(body);
            String[] boolKeys = {
                    "aiStatus", "wordCutStatus", "wordCutStudyStatus", "wordCutBattleStatus",
                    "memoryStatus", "focusStatus", "arithmeticStatus", "arithmeticBattleStatus",
                    "themeInterestModeStatus", "aiLock", "wordCutLock", "memoryLock",
                    "focusLock", "arithmeticLock", "themeLock"};
            for (String k : boolKeys) {
                if (obj.has(k)) db.setDeviceConfig(sn, k, String.valueOf(obj.getInt(k)));
            }
            String[] intKeys = {"arithmeticGrade", "arithmeticTimeLimit", "arithmeticErrLimit",
                    "themeInterestModeDayCount", "themeFieldDayCount", "themeFieldGrade",
                    "themeFeedDayCount", "themeFeedGrade"};
            for (String k : intKeys) {
                if (obj.has(k)) db.setDeviceConfig(sn, k, String.valueOf(obj.getInt(k)));
            }
            String[] strKeys = {"arithmeticType", "themeFieldType"};
            for (String k : strKeys) {
                if (obj.has(k)) db.setDeviceConfig(sn, k, obj.getString(k));
            }
        }
        return ok(output);
    }

    private int handleConfigInfoFunction(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        int functionId = 0;
        String s = query.get("functionId");
        if (s != null) {
            try {
                functionId = Integer.parseInt(s.trim());
            } catch (Exception ignored) {
            }
        }
        JSONObject data = buildFunctionConfigData(functionId, deviceSn);
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        return sendJsonResponse(output, 200, resp);
    }

    private int handleFunctionInfo(Map<String, String> query, OutputStream output, String deviceSn) throws Exception {
        JSONArray list = new JSONArray();
        int[] ids = {1, 3, 4, 5, 6, 7};
        for (int id : ids) {
            list.put(buildFunctionConfigData(id, deviceSn));
        }
        JSONObject data = new JSONObject();
        data.put("list", list);
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        return sendJsonResponse(output, 200, resp);
    }

    private JSONObject buildFunctionConfigData(int functionId, String sn) throws Exception {
        Prefs p = Prefs.get();
        JSONObject result = new JSONObject();
        result.put("id", 9062);
        switch (functionId) {
            case 1:
                result.put("aiLock", devBool(sn, "aiLock", p.getAiLocked()) ? 1 : 0);
                result.put("aiStatus", devBool(sn, "aiStatus", p.getAiStatus()) ? 1 : 0);
                break;
            case 3:
                result.put("wordCutLock", devBool(sn, "wordCutLock", p.getWordCutLocked()) ? 1 : 0);
                result.put("wordCutStatus", devBool(sn, "wordCutStatus", p.getWordCutStatus()) ? 1 : 0);
                result.put("wordCutStudyStatus", devBool(sn, "wordCutStudyStatus", p.getWordCutStudyStatus()) ? 1 : 0);
                result.put("wordCutBattleStatus", devBool(sn, "wordCutBattleStatus", p.getWordCutBattleStatus()) ? 1 : 0);
                break;
            case 4:
                result.put("memoryLock", devBool(sn, "memoryLock", p.getMemoryLocked()) ? 1 : 0);
                result.put("memoryStatus", devBool(sn, "memoryStatus", p.getMemoryStatus()) ? 1 : 0);
                break;
            case 5:
                result.put("focusLock", devBool(sn, "focusLock", p.getFocusLocked()) ? 1 : 0);
                result.put("focusStatus", devBool(sn, "focusStatus", p.getFocusStatus()) ? 1 : 0);
                break;
            case 6:
                result.put("list", arithmeticGradeList());
                result.put("arithmeticLock", devBool(sn, "arithmeticLock", p.getArithmeticLocked()) ? 1 : 0);
                result.put("arithmeticStatus", devBool(sn, "arithmeticStatus", p.getArithmeticStatus()) ? 1 : 0);
                result.put("arithmeticBattleStatus", devBool(sn, "arithmeticBattleStatus", p.getArithmeticBattleStatus()) ? 1 : 0);
                result.put("arithmeticGrade", devInt(sn, "arithmeticGrade", p.getArithmeticGrade()));
                result.put("arithmeticType", devStr(sn, "arithmeticType", p.getArithmeticType()));
                result.put("arithmeticTimeLimit", devInt(sn, "arithmeticTimeLimit", p.getArithmeticTimeLimit()));
                result.put("arithmeticErrLimit", devInt(sn, "arithmeticErrLimit", p.getArithmeticErrLimit()));
                break;
            case 7:
                result.put("list", arithmeticGradeList());
                result.put("themeLock", devBool(sn, "themeLock", p.getThemeLocked()) ? 1 : 0);
                result.put("themeInterestModeStatus", devBool(sn, "themeInterestModeStatus", p.getThemeInterestModeStatus()) ? 1 : 0);
                result.put("themeInterestModeDayCount", devInt(sn, "themeInterestModeDayCount", p.getThemeInterestModeDayCount()));
                result.put("themeFieldDayCount", devInt(sn, "themeFieldDayCount", p.getThemeFieldDayCount()));
                result.put("themeFieldGrade", devInt(sn, "themeFieldGrade", p.getThemeFieldGrade()));
                result.put("themeFieldType", devStr(sn, "themeFieldType", p.getThemeFieldType()));
                result.put("themeFeedDayCount", devInt(sn, "themeFeedDayCount", p.getThemeFeedDayCount()));
                result.put("themeFeedGrade", devInt(sn, "themeFeedGrade", p.getThemeFeedGrade()));
                break;
        }
        return result;
    }

    private JSONArray arithmeticGradeList() throws Exception {
        JSONArray arr = new JSONArray();
        arr.put(new JSONObject().put("grade", "一年级上").put("options", new JSONArray()
                .put("20内加法").put("20内连加").put("20内连减").put("20内加减混合")));
        arr.put(new JSONObject().put("grade", "一年级下").put("options", new JSONArray()
                .put("20内加法").put("20内减法").put("100内加法").put("100内减法")));
        arr.put(new JSONObject().put("grade", "二年级上").put("options", new JSONArray()
                .put("100内加法").put("100内减法").put("100内连加").put("100内连减").put("100内加减混合").put("表内乘法").put("表内乘减混合")));
        arr.put(new JSONObject().put("grade", "二年级下").put("options", new JSONArray()
                .put("表内除法").put("有括号四则运算").put("有余数除法").put("无括号四则运算")));
        arr.put(new JSONObject().put("grade", "三年级上").put("options", new JSONArray()
                .put("万内加法").put("万内减法").put("多位乘一位").put("分式加减运算")));
        arr.put(new JSONObject().put("grade", "三年级下").put("options", new JSONArray()
                .put("多位除一位").put("大数乘法").put("四则运算")));
        arr.put(new JSONObject().put("grade", "四年级上").put("options", new JSONArray()
                .put("大数乘法").put("大数除法")));
        arr.put(new JSONObject().put("grade", "四年级下").put("options", new JSONArray()
                .put("四则运算").put("小数加法").put("小数减法").put("小数加减混合")));
        arr.put(new JSONObject().put("grade", "五年级上").put("options", new JSONArray()
                .put("小数乘法").put("小数除法")));
        arr.put(new JSONObject().put("grade", "五年级下").put("options", new JSONArray()
                .put("分母不同加减").put("分数加减混合")));
        arr.put(new JSONObject().put("grade", "六年级").put("options", new JSONArray()
                .put("分数乘法").put("分数除法").put("分数乘除混合").put("百分式运算")));
        return arr;
    }

    // ---- 专题电台 ----

    private int handleZhuantiRadio(OutputStream output) throws Exception {
        JSONObject data = new JSONObject();
        data.put("list", new JSONArray());
        data.put("total", 0);
        JSONObject resp = new JSONObject();
        resp.put("code", 200);
        resp.put("message", "请求成功");
        resp.put("data", data);
        return sendJsonResponse(output, 200, resp);
    }

    // ------------------------------------------------------------------
    // 文件下载（OSS）
    // ------------------------------------------------------------------

    private int handleOss(String method, String path, Map<String, String> headers, OutputStream output) {
        if ((!"GET".equals(method) && !"HEAD".equals(method))
                || (!path.startsWith("/book/v1/") && !path.startsWith("/book/custom_v1/"))) {
            try {
                return sendJsonResponse(output, 404, new JSONObject().put("error", "Not Found"));
            } catch (Exception e) {
                return 404;
            }
        }
        // 提取文件名
        String fileName = path.substring(path.lastIndexOf('/') + 1);
        try {
            fileName = URLDecoder.decode(fileName, "UTF-8");
        } catch (Exception ignored) {
        }

        File file = null;
        // 1. 先查数据库记录的文件路径
        Database db = Database.get();
        if (db != null) {
            Book b = db.getBookByFileName(fileName);
            if (b != null && b.filePath != null && !b.filePath.isEmpty()) {
                File f = new File(b.filePath);
                if (f.exists()) file = f;
            }
        }
        // 2. 回退到 booksDir 下的 book/v1/
        if (file == null) {
            File f = new File(booksDir, "book/v1/" + fileName);
            if (f.exists()) file = f;
        }
        // 3. 直接在 booksDir 下找
        if (file == null) {
            File f = new File(booksDir, fileName);
            if (f.exists()) file = f;
        }
        // 4. 【v2.14.3】按书名回退：学习机请求的 URL 可能只带了书名
        //    （如「/book/v1/使用说明」），而磁盘文件名是「使用说明 - 副本.hd」——
        //    学习机解析含空格的 URL 时会截断。此时按书名在数据库里找对应书籍。
        if (file == null && db != null) {
            Book b = db.getBookByName(fileName);
            if (b != null && b.filePath != null && !b.filePath.isEmpty()) {
                File f = new File(b.filePath);
                if (f.exists()) file = f;
            }
            if (file == null) {
                // 书名完全匹配不到时，去掉扩展名再试一次
                String bare = stripExtension(fileName);
                if (!bare.equals(fileName)) {
                    Book b2 = db.getBookByName(bare);
                    if (b2 != null && b2.filePath != null && !b2.filePath.isEmpty()) {
                        File f = new File(b2.filePath);
                        if (f.exists()) file = f;
                    }
                }
            }
            // 5. 前缀匹配：请求的是书名的一部分（如「使用说明」对应「使用说明 - 副本」）
            if (file == null) {
                List<Book> all = db.getAllBooks();
                for (Book b3 : all) {
                    if (b3.name == null || b3.filePath == null || b3.filePath.isEmpty()) continue;
                    if (b3.name.equals(fileName) || b3.name.startsWith(fileName)) {
                        File f = new File(b3.filePath);
                        if (f.exists()) { file = f; break; }
                    }
                }
            }
        }

        if (file == null || !file.exists()) {
            try {
                return sendJsonResponse(output, 404, new JSONObject().put("error", "File Not Found"));
            } catch (Exception e) {
                return 404;
            }
        }
        long fileSize = file.length();
        if (fileSize == 0) {
            try {
                return sendJsonResponse(output, 404, new JSONObject().put("error", "File Empty"));
            } catch (Exception e) {
                return 404;
            }
        }

        // Range 支持
        long start = 0;
        long end = fileSize - 1;
        String rangeHeader = headers.get("Range");
        boolean isRange = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            try {
                String r = rangeHeader.substring(6);
                int dash = r.indexOf('-');
                if (dash >= 0) {
                    String s1 = r.substring(0, dash).trim();
                    String s2 = r.substring(dash + 1).trim();
                    if (!s1.isEmpty()) start = Long.parseLong(s1);
                    if (!s2.isEmpty()) end = Long.parseLong(s2);
                    if (end >= fileSize) end = fileSize - 1;
                    if (start > end) start = 0;
                    isRange = true;
                }
            } catch (Exception ignored) {
                isRange = false;
            }
        }
        long contentLength = end - start + 1;

        try {
            SimpleDateFormat df = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
            df.setTimeZone(TimeZone.getTimeZone("GMT"));
            String dateStr = df.format(new Date());

            StringBuilder h = new StringBuilder();
            h.append(isRange ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            h.append("Content-Type: application/octet-stream\r\n");
            h.append("Content-Length: ").append(contentLength).append("\r\n");
            if (isRange) {
                h.append("Content-Range: bytes ").append(start).append('-').append(end)
                        .append('/').append(fileSize).append("\r\n");
            }
            h.append("Accept-Ranges: bytes\r\n");
            h.append("Server: AliyunOSS\r\n");
            h.append("Date: ").append(dateStr).append("\r\n");
            // 【v2.14.8】keep-alive：Content-Length 已明确，回复后保持连接供设备复用
            h.append("Connection: keep-alive\r\n\r\n");
            output.write(h.toString().getBytes(StandardCharsets.UTF_8));

            if (!"HEAD".equals(method)) {
                try (InputStream fis = new FileInputStream(file)) {
                    if (start > 0) fis.skip(start);
                    byte[] buf = new byte[BUFFER_SIZE];
                    long remaining = contentLength;
                    int n;
                    while (remaining > 0 && (n = fis.read(buf, 0, (int) Math.min(buf.length, remaining))) > 0) {
                        output.write(buf, 0, n);
                        remaining -= n;
                    }
                }
            }
            output.flush();
            return isRange ? 206 : 200;
        } catch (IOException e) {
            return 500;
        }
    }

    // ------------------------------------------------------------------
    // 响应工具
    // ------------------------------------------------------------------

    /** 去掉扩展名（只去最后一段）。 */
    private static String stripExtension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private int sendJsonResponse(OutputStream output, int statusCode, JSONObject json) {
        try {
            String statusText = statusText(statusCode);
            byte[] body = json.toString().getBytes(StandardCharsets.UTF_8);
            StringBuilder sb = new StringBuilder();
            sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n");
            sb.append("Content-Type: application/json; charset=utf-8\r\n");
            sb.append("Content-Length: ").append(body.length).append("\r\n");
            // 【v2.14.8】keep-alive：JSON 响应保持连接，供设备连接池复用，避免每次新建连接触发 SYN-ACK 竞态
            sb.append("Connection: keep-alive\r\n");
            sb.append("Server: AliyunOSS\r\n");
            sb.append("\r\n");
            output.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            output.write(body);
            output.flush();
            return statusCode;
        } catch (IOException e) {
            return statusCode;
        }
    }

    private static String statusText(int code) {
        switch (code) {
            case 200: return "OK";
            case 206: return "Partial Content";
            case 404: return "Not Found";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            default: return "OK";
        }
    }

    /** 计算 CRC64（OSS 风格，供后续使用）。 */
    public String crc64(byte[] data) {
        long crc = 0;
        for (byte b : data) {
            crc = (crc >>> 8) ^ crc64Table[(int) ((crc ^ (b & 0xFF)) & 0xFF)];
        }
        return Long.toHexString(crc);
    }
}
