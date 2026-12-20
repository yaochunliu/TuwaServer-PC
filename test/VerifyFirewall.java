import com.tuwa.pc.dns.WinNet;

import java.lang.reflect.Method;

/** 验证 WinNet 的防火墙规则创建是否成功（直接调用真实实现）。 */
public class VerifyFirewall {
    public static void main(String[] a) throws Exception {
        String hotspotIp = a.length > 0 ? a[0] : "192.168.137.1";
        String err = WinNet.ensureFirewallRules(hotspotIp);
        System.out.println("ensureFirewallRules 返回: " + (err == null ? "null(成功)" : err));
        System.out.println("lastError: " + WinNet.lastError);

        // 逐条核对规则是否真的存在
        check("TuwaServer-DNS53");
        check("TuwaServer-HTTP80");
        check("TuwaServer-ProxyBlock80");
        check("TuwaServer-ProxyBlock80Subnet");
        check("TuwaServer-ProxyBlockIP-39.107.79.193");
        check("TuwaServer-ProxyBlockIP-120.232.129.89");
        check("TuwaServer-ProxyBlockIP-47.98.116.42");
    }

    private static void check(String name) {
        try {
            Process p = new ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule",
                    "name=" + name).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), "GBK");
            p.waitFor();
            boolean exists = out.contains(name) && !out.contains("没有与指定标准相匹配");
            System.out.println((exists ? "  [OK]   " : "  [缺失] ") + name);
        } catch (Exception e) {
            System.out.println("  [错误] " + name + ": " + e.getMessage());
        }
    }
}
