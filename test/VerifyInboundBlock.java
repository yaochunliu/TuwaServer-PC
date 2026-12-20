import com.tuwa.pc.dns.WinNet;

/** 验证入站阻断规则：方向、源/目的 IP、端口是否都正确。 */
public class VerifyInboundBlock {
    public static void main(String[] a) throws Exception {
        WinNet.removeFirewallRules();
        System.out.println("已清理旧规则");

        String err = WinNet.ensureFirewallRules("192.168.137.1");
        System.out.println("ensureFirewallRules: " + (err == null ? "成功" : err));
        System.out.println("域名预建规则数: " + WinNet.getLastPreblockedCount());

        // 抽查几个关键 IP 的规则内容
        for (String ip : new String[]{"39.107.79.193", "120.232.129.89", "101.67.62.109"}) {
            System.out.println("\n--- " + ip + " ---");
            Process p = new ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), "GBK");
            p.waitFor();
            if (out.contains("没有与指定标准相匹配")) {
                System.out.println("  规则缺失！");
                continue;
            }
            for (String line : out.split("\r?\n")) {
                String t = line.trim();
                if (t.startsWith("方向") || t.startsWith("操作") || t.startsWith("本地 IP")
                        || t.startsWith("远程 IP") || t.startsWith("远程端口") || t.startsWith("协议")) {
                    System.out.println("  " + t);
                }
            }
        }
        WinNet.removeFirewallRules();
        System.out.println("\n已清理");
    }
}
