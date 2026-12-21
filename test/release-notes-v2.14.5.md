## v2.14.5

修复「列表由本地返回，但书籍下载仍走官方服务器」的问题。

### 现象

设备日志里可以看到：

```
17:31:41  127.0.0.1  GET  [LOCAL] /wms/wait/download   200
```

列表接口确实由本机应答了，但设备随后并没有向本机请求 `/book/v1/*.hd`。

### 抓包实证

分析 `请求列表、下载.pcapng`：

1. 官方 `/wms/wait/download` 返回的 `url` 只是**相对路径**：

```json
{"url":"/book/v1/10034_1700645311461.hd","size":6810036,"name":"富爸爸，穷爸爸"}
```

2. 设备随后发出的下载请求是：

```http
GET /book/v1/10034_1700645311461.hd HTTP/1.1
Host: p.s3.tuwa.starot.com
```

3. 对应的 DNS 查询与应答：

```
prod.study.tuwa.starot.com → 39.107.79.193
p.s3.tuwa.starot.com       → 54.222.112.59
```

也就是说，固件会把列表里的相对路径拼到一个**下载 base** 上。这个 base 不是写死在列表接口里，而是来自 `/wms/token` 响应。

### 根因

在固件镜像 `xr_system_gen2.img` 中找到了以下字符串：

```
base
get baseurl failed
http://p.s3.tuwa.starot.com
http://prod.study.tuwa.starot.com
/wms/token?sn=
/wms/token/refresh
```

固件启动时会调用 `/wms/token`，从 `data.base` 读取下载地址前缀；读不到就回退到 `http://p.s3.tuwa.starot.com`。

而 v2.14.4 的 PC 服务端**根本没有实现 `/wms/token` 路由**，设备拿到 404 后就用了官方默认值。于是：

- `wait/download` 列表 → 本地返回（正常）
- `/book/v1/xxx.hd` 下载 → `p.s3.tuwa.starot.com`（官方服务器）

这也是为什么日志里能看到列表 200，却看不到本地文件下载请求。

### 修复

**1. 补齐 `/wms/token` 与 `/wms/token/refresh`**

GET / POST 都接受，返回：

```json
{
  "code": 200,
  "message": "请求成功",
  "data": {
    "token": "<study_v1 JWT>",
    "expired": 1800447680,
    "base": "http://192.168.137.1",
    "access_token": "<study_v1 JWT>",
    "refresh_token": "<study_v1 JWT>",
    "expires_in": 2592000,
    "created_at": 1797855680
  }
}
```

`base` 取自设置页的「热点 IP」，默认 `http://192.168.137.1`。设备拿到后会把 `/book/v1/xxx.hd` 直接拼成本机地址。

两套字段都返回：`token/expired` 对齐安卓端实现，`access_token/refresh_token/expires_in/created_at` 对齐固件 token 模块的字符串定义，兼容不同固件版本。

**2. 登录响应附带 base 作为兜底**

`/Apiv/Users/jgcodeLogin` 也加上 `base`，防止部分固件从登录响应读取。

**3. 新增 study_v1 JWT 生成**

`TokenGenerator` 补上 `generateStudyToken()`，payload 带真实 SN，服务端能正确识别设备。

**4. 阻断列表补入实测 IP**

静态官方 IP 列表新增 `54.222.112.3`、`54.222.112.59`（抓包中 `p.s3.tuwa.starot.com` 的 DNS 应答与下载目标），减少缓存 IP 直连时真实服务器抢答的概率。

### 验证

对构建产物直接起服务测试：

```
GET /wms/token?sn=B213A730112569&code=x&secret=y
→ 200 {"code":200,"data":{"base":"http://192.168.137.1", ...}}

GET /wms/token/refresh?sn=B213A730112569
→ 200 {"code":200,"data":{"base":"http://192.168.137.1", ...}}
```

jar 内版本校验：`2.14.5`。

### 注意

设备可能缓存了旧的 token 文件（含旧的官方 base）。如果升级后下载仍走官方，请让设备**重新激活/重启一次**，或直接重启服务让设备重新拉取 `/wms/token`。

---

**下载包**：`TuwaServer-PC-v2.14.5.zip`
**大小**：104,252,305 字节
**MD5**：`711aaf656974f46bd10459367a3cdece`

解压后以管理员身份运行 `TuwaServer.exe`，开启 Windows 移动热点并让设备连接即可。首次使用需安装包内附带的 Npcap。
