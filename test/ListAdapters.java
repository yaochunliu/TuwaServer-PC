import java.io.InputStream;

/** 列出 PowerShell 看到的网卡别名（Get-NetAdapter）。 */
public class ListAdapters {
    public static void main(String[] a) throws Exception {
        String ps = "Get-NetAdapter | ForEach-Object { $_.Name + ' | ' + $_.InterfaceAlias + ' | ' + $_.Status }";
        Process p = new ProcessBuilder("powershell", "-NoProfile", "-Command", ps)
                .redirectErrorStream(true).start();
        byte[] b = p.getInputStream().readAllBytes();
        p.waitFor();
        System.out.println(new String(b, "GBK"));
    }
}
