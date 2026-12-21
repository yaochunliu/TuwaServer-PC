package com.tuwa.pc.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.Random;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 登录令牌生成器 —— 从 Android 版移植。
 * 用 java.util.Base64 替代 android.util.Base64。
 */
public final class TokenGenerator {

    public static final TokenGenerator INSTANCE = new TokenGenerator();

    private TokenGenerator() {
    }

    public String generateLoginToken(String jgcode, String account) {
        if (jgcode == null) jgcode = "";
        if (account == null) account = "";
        JSONObject payload = new JSONObject();
        try {
            payload.put("api_uid", 1457);
            payload.put("expiretime", 0);
            payload.put("jgcode", jgcode);
            payload.put("id", 20838897);
            payload.put("token", md5(account + jgcode + System.currentTimeMillis()));
            payload.put("scope", "product");
            payload.put("expires_in", 1782959101);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
        String payloadB64 = base64UrlEncode(payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String headerPart = "API" + UUID.randomUUID().toString().replace("-", "").substring(0, 32);
        byte[] randomBytes = new byte[18];
        new Random().nextBytes(randomBytes);
        String signaturePart = base64UrlEncode(randomBytes);
        return headerPart + '.' + signaturePart + '.' + payloadB64;
    }

    /**
     * 生成 study_v1 JWT（对齐安卓端）。设备激活 /wms/token 与本地接口鉴权都用它，
     * 关键是 payload 里带 sn，resolveDeviceSn 才能识别真实设备。
     */
    public String generateStudyToken(String sn, int days) {
        if (sn == null) sn = "";
        try {
            long nowMs = System.currentTimeMillis();
            long expSec = (nowMs / 1000) + (days * 86400L);
            JSONObject header = new JSONObject();
            header.put("alg", "HS512");
            header.put("typ", "JWT");
            JSONObject payload = new JSONObject();
            payload.put("created", nowMs);
            payload.put("id", 14858);
            payload.put("sn", sn);
            payload.put("rid", 16737);
            payload.put("type", "study_v1");
            payload.put("exp", expSec);
            String h = base64UrlEncode(header.toString().getBytes(StandardCharsets.UTF_8));
            String p = base64UrlEncode(payload.toString().getBytes(StandardCharsets.UTF_8));
            String signingInput = h + "." + p;
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec("local_tuwa_fake_key".getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            String s = base64UrlEncode(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));
            return h + "." + p + "." + s;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public boolean isValidToken(String token) {
        return token != null && token.length() > 0 && token.contains(".");
    }

    public String extractToken(String authHeader) {
        if (authHeader == null || authHeader.length() == 0) {
            return "";
        }
        return authHeader.replaceAll("(?i)Bearer ", "").replace("'", "").trim();
    }

    /** 从 token 解析出设备 SN（jgcode）。 */
    public String resolveDeviceSn(String token) {
        if (token == null || token.trim().isEmpty()) {
            return "";
        }
        for (String part : token.split("\\.")) {
            try {
                byte[] decoded = Base64.getUrlDecoder().decode(part);
                JSONObject json = new JSONObject(new String(decoded, java.nio.charset.StandardCharsets.UTF_8));
                String sn = "";
                if (json.has("sn")) {
                    sn = json.getString("sn");
                } else if (json.has("jgcode")) {
                    sn = json.getString("jgcode");
                }
                if (!sn.isEmpty()) {
                    return sn;
                }
            } catch (Exception ignored) {
                // 继续尝试下一段
            }
        }
        return "";
    }

    private String md5(String input) {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException(e);
        }
        byte[] digest = md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Android Base64.NO_WRAP(2) | URL_SAFE(8) = 10/11 → URL encoder without padding. */
    private String base64UrlEncode(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }
}
