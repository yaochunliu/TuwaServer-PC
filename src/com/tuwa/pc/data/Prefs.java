package com.tuwa.pc.data;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;

import org.json.JSONObject;

/**
 * 应用设置 —— 替代 Android SharedPreferences，用 JSON 文件持久化。
 */
public class Prefs {

    private static Prefs instance;
    private final File file;
    private final Map<String, Object> map = new HashMap<>();

    private Prefs(File file) {
        this.file = file;
        boolean existed = file != null && file.exists();
        load();
        // 首次运行时落盘默认配置，方便用户直接编辑 config.json
        if (!existed) save();
    }

    public static synchronized void init(File file) {
        if (instance == null) instance = new Prefs(file);
    }

    public static Prefs get() {
        return instance;
    }

    private void load() {
        map.clear();
        try {
            if (file.exists()) {
                String txt = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(txt);
                for (String k : o.keySet()) map.put(k, o.get(k));
            }
        } catch (Exception ignored) {
        }
        applyDefaults();
    }

    private void applyDefaults() {
        def("deviceSn", "AAAA00000000");
        def("accountHash", "tuwa_pc_user");
        def("hotspotIp", "192.168.137.1");
        def("httpPort", 80);
        def("dnsPort", 53);
        def("universalMode", true);   // 万能 DNS 劫持：所有域名指向本机（参考 WanNengDns）
        def("allowOtherDomains", true);
        def("proxyMode", 0);          // 0=LOCAL 劫持到本地
        def("firmwareVersion", "1.2.5");
        def("firmwareForce", 0);
        def("firmwareInfo", "");
        def("gameInfo", "");
        def("firmwareForceVer", "");
        def("babyName", "小朋友");
        def("productName", "AI记忆卡");
        // 功能开关默认值
        def("aiLocked", false);
        def("aiStatus", true);
        def("gameLock", false);
        def("gameStatus", true);
        def("gameRecreationStatus", true);
        def("wordCutLocked", false);
        def("wordCutStatus", true);
        def("wordCutStudyStatus", true);
        def("wordCutBattleStatus", true);
        def("memoryLocked", false);
        def("memoryStatus", true);
        def("focusLocked", false);
        def("focusStatus", true);
        def("arithmeticLocked", false);
        def("arithmeticStatus", true);
        def("arithmeticBattleStatus", true);
        def("arithmeticGrade", 0);
        def("arithmeticType", "20内加法");
        def("arithmeticTimeLimit", 300);
        def("arithmeticErrLimit", 3);
        def("themeLocked", false);
        def("themeInterestModeStatus", true);
        def("themeInterestModeDayCount", 0);
        def("themeFieldDayCount", 0);
        def("themeFieldGrade", 0);
        def("themeFieldType", "");
        def("themeFeedDayCount", 0);
        def("themeFeedGrade", 0);
        def("todayScore", 0);
        def("coin", 0);
    }

    private void def(String key, Object val) {
        if (!map.containsKey(key)) map.put(key, val);
    }

    public void save() {
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            JSONObject o = new JSONObject(map);
            Files.write(file.toPath(), o.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public String getString(String key, String defVal) {
        Object v = map.get(key);
        return v == null ? defVal : String.valueOf(v);
    }

    public int getInt(String key, int defVal) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v));
            } catch (Exception ignored) {
            }
        }
        return defVal;
    }

    public long getLong(String key, long defVal) {
        Object v = map.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        return defVal;
    }

    public boolean getBool(String key, boolean defVal) {
        Object v = map.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) return ((Number) v).intValue() != 0;
        if (v instanceof String) {
            String s = (String) v;
            return s.equals("1") || s.equalsIgnoreCase("true");
        }
        return defVal;
    }

    public void put(String key, Object value) {
        map.put(key, value);
    }

    // ---- 便捷访问器 ----

    public String getDeviceSn() { return getString("deviceSn", "AAAA00000000"); }
    public String getAccountHash() { return getString("accountHash", "tuwa_pc_user"); }
    public String getHotspotIp() { return getString("hotspotIp", "192.168.137.1"); }
    public int getHttpPort() { return getInt("httpPort", 80); }
    public int getDnsPort() { return getInt("dnsPort", 53); }
    public int getProxyMode() { return getInt("proxyMode", 0); }
    public String getFirmwareVersion() { return getString("firmwareVersion", "1.2.5"); }
    public int getFirmwareForce() { return getInt("firmwareForce", 0); }
    public String getFirmwareInfo() { return getString("firmwareInfo", ""); }
    public String getGameInfo() { return getString("gameInfo", ""); }
    public String getFirmwareForceVer() { return getString("firmwareForceVer", ""); }
    public String getBabyName() { return getString("babyName", "小朋友"); }
    public String getProductName() { return getString("productName", "AI记忆卡"); }

    public boolean getAiLocked() { return getBool("aiLocked", false); }
    public boolean getAiStatus() { return getBool("aiStatus", true); }
    public boolean getGameLock() { return getBool("gameLock", false); }
    public boolean getGameStatus() { return getBool("gameStatus", true); }
    public boolean getGameRecreationStatus() { return getBool("gameRecreationStatus", true); }
    public boolean getWordCutLocked() { return getBool("wordCutLocked", false); }
    public boolean getWordCutStatus() { return getBool("wordCutStatus", true); }
    public boolean getWordCutStudyStatus() { return getBool("wordCutStudyStatus", true); }
    public boolean getWordCutBattleStatus() { return getBool("wordCutBattleStatus", true); }
    public boolean getMemoryLocked() { return getBool("memoryLocked", false); }
    public boolean getMemoryStatus() { return getBool("memoryStatus", true); }
    public boolean getFocusLocked() { return getBool("focusLocked", false); }
    public boolean getFocusStatus() { return getBool("focusStatus", true); }
    public boolean getArithmeticLocked() { return getBool("arithmeticLocked", false); }
    public boolean getArithmeticStatus() { return getBool("arithmeticStatus", true); }
    public boolean getArithmeticBattleStatus() { return getBool("arithmeticBattleStatus", true); }
    public int getArithmeticGrade() { return getInt("arithmeticGrade", 0); }
    public String getArithmeticType() { return getString("arithmeticType", "20内加法"); }
    public int getArithmeticTimeLimit() { return getInt("arithmeticTimeLimit", 300); }
    public int getArithmeticErrLimit() { return getInt("arithmeticErrLimit", 3); }
    public boolean getThemeLocked() { return getBool("themeLocked", false); }
    public boolean getThemeInterestModeStatus() { return getBool("themeInterestModeStatus", true); }
    public int getThemeInterestModeDayCount() { return getInt("themeInterestModeDayCount", 0); }
    public int getThemeFieldDayCount() { return getInt("themeFieldDayCount", 0); }
    public int getThemeFieldGrade() { return getInt("themeFieldGrade", 0); }
    public String getThemeFieldType() { return getString("themeFieldType", ""); }
    public int getThemeFeedDayCount() { return getInt("themeFeedDayCount", 0); }
    public int getThemeFeedGrade() { return getInt("themeFeedGrade", 0); }
    public int getTodayScore() { return getInt("todayScore", 0); }
    public int getCoin() { return getInt("coin", 0); }
}
