import com.tuwa.pc.dns.WinNet;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 验证 DnsHijack 日志中的目标 IP 能被解析并动态建阻断规则。 */
public class VerifyDynamicBlock {
    /** 与 DnsHijackManager 中的正则保持一致 */
    private static final Pattern TCP_TARGET_LINE = Pattern.compile(
            "\\[TCP代理\\]\\s+[\\d.]+\\s+→\\s+([\\d.]+):(\\d+)");

    public static void main(String[] a) throws Exception {
        String[] samples = {
                "[TCP代理] 192.168.137.103 → 39.107.79.193:80  已应答SYN-ACK，接管到本地",
                "[TCP代理] 192.168.137.103 → 120.232.129.89:80  已应答SYN-ACK，接管到本地",
                "[TCP代理] 192.168.137.103 → 203.107.1.1:80  已应答SYN-ACK，接管到本地",
                "[TCP代理] 192.168.137.103 → 1.2.3.4:443  已应答SYN-ACK，接管到本地",
                "[DnsHijack] 192.168.137.103 → ntp.aliyun.com → 192.168.137.1",
        };
        for (String s : samples) {
            Matcher m = TCP_TARGET_LINE.matcher(s);
            if (m.find() && "80".equals(m.group(2))) {
                boolean ok = WinNet.ensureBlockIpRule(m.group(1));
                System.out.println((ok ? "  [建规则成功] " : "  [建规则失败] ") + m.group(1) + ":80");
            } else {
                System.out.println("  [跳过，非 80 目标] " + s);
            }
        }
        // 校验新 IP 的规则确实存在
        for (String ip : new String[]{"203.107.1.1"}) {
            Process p = new ProcessBuilder("netsh", "advfirewall", "firewall", "show", "rule",
                    "name=TuwaServer-ProxyBlockIP-" + ip).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), "GBK");
            p.waitFor();
            System.out.println((out.contains("TuwaServer-ProxyBlockIP-" + ip)
                    && !out.contains("没有与指定标准相匹配")
                    ? "  [校验OK] " : "  [校验缺失] ") + ip);
        }
        // 清理测试规则
        WinNet.removeFirewallRules();
        System.out.println("清理完成");
    }
}
