# 千面 Persona 自建账号同步 Worker（Cloudflare）

把千面 Persona 的多端同步数据存在**你自己的** Cloudflare 账号里：一个 Worker + 一个 D1 数据库，免费额度对个人使用绰绰有余。

**零知识设计**：App 在本地用你的同步密码加密数据，服务端只保存密文（`blob`）和鉴权 token 的 SHA-256 哈希。即使有人拿到数据库，也看不到你的环境、Cookie、代理等任何明文；服务端永远接触不到你的密码。

---

## 部署步骤（命令行，推荐）

### ① 注册 Cloudflare 账号

打开 <https://dash.cloudflare.com/sign-up> 注册并验证邮箱。免费计划即可，不需要绑卡、不需要自有域名（会用 `*.workers.dev` 地址）。

### ② 安装 Node.js 与 wrangler，登录

1. 安装 Node.js LTS（<https://nodejs.org>，装好后终端里 `node -v` 能输出版本号）。
2. 在本目录安装依赖（wrangler 是 Cloudflare 官方命令行工具）：

   ```bash
   cd cloudflare-sync-worker
   npm install
   ```

3. 登录 Cloudflare（会打开浏览器授权）：

   ```bash
   npx wrangler login
   ```

### ③ 创建 D1 数据库

```bash
npx wrangler d1 create persona-sync
```

输出里会有一段配置，记下其中的 `database_id`（一串 UUID）。也可以用 `npm run db:create`。

### ④ 把 database_id 填入 wrangler.toml

打开 `wrangler.toml`，把占位符换成上一步的真实值：

```toml
[[d1_databases]]
binding = "DB"
database_name = "persona-sync"
database_id = "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"   # ← 换成你的
```

### ⑤ 执行 schema.sql 建表

远程（正式库，必做）：

```bash
npx wrangler d1 execute persona-sync --remote --file=./schema.sql
# 或 npm run db:init
```

本地调试库（可选，只有 `wrangler dev` 本地运行时才需要）：

```bash
npx wrangler d1 execute persona-sync --local --file=./schema.sql
# 或 npm run db:init:local
```

### ⑥ 部署 Worker

```bash
npx wrangler deploy
# 或 npm run deploy
```

部署成功后会打印地址，形如：

```
https://persona-sync.<你的子域>.workers.dev
```

在浏览器打开这个地址，应看到：

```json
{"ok":true,"service":"persona-sync","version":1}
```

看到这行就说明部署成功。

### ⑦ 在千面 App 里填入

打开千面 Persona → 设置 → 账号同步：

- **服务器地址**：填第 ⑥ 步的地址，例如 `https://persona-sync.<你的子域>.workers.dev`（只填到域名为止，不要带 `/v1/...` 路径，末尾斜杠有无均可）。
- **同步 ID**：自己起一个，8–64 位字母/数字/`-`/`_`。建议用一段随机字符串（如密码管理器生成的），不要用生日、手机号这类好猜的。
- **同步密码**：设一个强密码。安卓与电脑端填**完全相同**的服务器地址、同步 ID 和密码，即可互相同步。

首次在任一端点「上传」即创建记录；另一端点「下载」即可拉取。

---

## 备选：纯网页控制台部署（不装 Node）

1. 登录 <https://dash.cloudflare.com> → 左侧 **存储和数据库 → D1** → 创建数据库，名称填 `persona-sync`。
2. 进入该数据库的 **控制台（Console）** 页，把本目录 `schema.sql` 的内容整段粘贴执行，建好两张表。
3. 左侧 **Workers 和 Pages** → 创建 Worker，名称填 `persona-sync`，部署后点 **编辑代码**，把 `src/index.js` 的内容整段粘贴覆盖，保存并部署。
4. 进入该 Worker 的 **设置 → 绑定（Bindings）** → 添加 **D1 数据库** 绑定：变量名填 `DB`，数据库选 `persona-sync`，保存。
5. Worker 的访问地址就是 `https://persona-sync.<你的子域>.workers.dev`，其余同上第 ⑦ 步。

---

## 协议速览

| 请求 | 说明 |
| --- | --- |
| `GET /` | 健康检查，返回 `{"ok":true,"service":"persona-sync","version":1}` |
| `PUT /v1/sync/{syncId}` | 上传。头 `Authorization: Bearer <token>`，body `{"blob":"<base64 密文>","updatedAt":<epoch 毫秒>,"device":"android"\|"desktop"}`。首次 PUT 创建记录，后续覆盖更新。返回 `{"ok":true,"updatedAt":...}` |
| `GET /v1/sync/{syncId}` | 下载，返回 `{"blob":...,"updatedAt":...,"device":...}`；不存在返回 404 `{"error":"not_found"}` |
| `DELETE /v1/sync/{syncId}` | 删除记录与全部分片，返回 `{"ok":true}` |

- `syncId` 须匹配 `^[A-Za-z0-9_-]{8,64}$`，不合规返回 400。
- token 长度至少 32；客户端约定 `token = hex(SHA-256("persona-sync-token:" + syncId + ":" + password))`，服务端只存 `hex(SHA-256(token))` 并在每次请求时比对，不一致返回 401。
- blob 上限 16MB，超限返回 413；服务端按每片 ≤900KB 字符分片存入 D1，PUT 时事务性替换全部分片。
- 已开启 CORS（`Access-Control-Allow-Origin: *`），方便浏览器调试。

## 安全说明（重要）

- **服务端只存密文**：数据库里是加密后的 blob 分片 + token 哈希，没有明文、没有密码。能看到的只有元数据：更新时间、设备类型、数据大小。
- **密码丢失 = 数据不可恢复**：密码只存在于你的设备上，服务端无法帮你找回或重置。忘记密码只能换一个新的同步 ID 重新开始（旧密文可通过 DELETE 或在 D1 控制台删掉）。请把同步密码存进密码管理器。
- **同步 ID + 密码不要泄露**：两者齐全就能下载并解密你的全部同步数据。不要把它们发给任何人，也不要截图外传。同步 ID 尽量随机、密码尽量长。
- **换密码/换 ID 的注意**：token 由同步 ID 和密码共同派生。改了密码（或 ID）就等于换了一把钥匙：旧记录仍在服务端，但新 token 对不上会被 401 拒绝——这是正常的防串改保护。想换密码时，先在旧设置下确认数据已在本地，再改成新密码重新上传到**新同步 ID**（或先用旧设置删除服务端记录，再用新密码对同一 ID 首次上传）。
- 只用 `https://` 地址，不要用 http 明文传输。

## 可选加固：SETUP_SECRET（默认不要设）

Worker 支持一个可选环境变量 `SETUP_SECRET`：设置后，**首次创建**记录的请求必须带匹配的 `X-Setup-Secret` 头，防止陌生人抢先占用你的 syncId（记录创建之后，后续上传/下载/删除只认 token，不再需要该头）。

> ⚠️ **当前千面 App 不发送 `X-Setup-Secret` 头。** 一旦设置了 `SETUP_SECRET`，App 的首次上传会被服务端以 403 拒绝，导致同步建不起来。**默认请不要设置它**，等客户端支持该头之后再启用。届时用 `npx wrangler secret put SETUP_SECRET` 设置，不要把密钥写进 `wrangler.toml`。
>
> 两种模式对比：未设置（默认）= 任何人知道你的服务器地址都能用新 syncId 创建记录（但没有你的同步 ID+密码就读不到你的数据，syncId 随机化即可防占用）；已设置 = 创建记录多一道门，但当前 App 无法首次上传。

## 本地开发与测试

```bash
npm test          # 本地模拟测试（mock D1），无需联网、无需安装 wrangler
npm run dev       # wrangler dev 本地运行（先按第 ⑤ 步建本地库）
```

测试覆盖：健康检查、CORS 预检、首次 PUT、GET 往返、只存 token 哈希、错 token 401、404、DELETE 后 404、syncId 不合规 400、短 token 401、>2MB 大 blob 分片往返、覆盖更新清旧分片、超 16MB 返回 413、非法 body 400、SETUP_SECRET 两种模式、未知路径/方法。

## 常见问题

- **打开地址不是那行 JSON**：检查 Worker 是否部署成功、地址是否抄对（子域部分是你的 workers.dev 子域）。
- **App 上传报 401**：该同步 ID 已被另一组密码创建（可能你改过密码，或 ID 与别人撞了）。换一个更随机的同步 ID，或核对两端密码是否完全一致（注意空格/大小写）。
- **App 下载报 404**：该同步 ID 在服务端还没有记录，先在另一台设备上上传一次；也检查服务器地址与同步 ID 是否填错。
- **部署报 database_id 相关错误**：`wrangler.toml` 里的占位符还没换成真实 ID，或 D1 还没创建（重做第 ③④ 步）。
- **报 no such table**：schema 还没在远程库执行（重做第 ⑤ 步，注意 `--remote`）。

## 文件清单

```
cloudflare-sync-worker/
├── src/index.js        # Worker 代码（绑定名 DB）
├── schema.sql          # D1 建表
├── wrangler.toml       # 部署配置模板（填 database_id）
├── package.json        # wrangler 依赖与 dev/deploy/db:init/test 脚本
├── tests/worker.test.js# 本地模拟测试（mock D1）
└── README.md           # 本文件
```
