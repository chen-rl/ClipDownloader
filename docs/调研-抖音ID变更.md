# 调研：博主改抖音号 / 改名后，主页链接与作品会不会变

- 日期：2026-12-24；代码基于 v1.4.2（`1e21a23`）。只调研，未改任何代码。
- 起因：用户在自己的抖音账号上实测「改了抖音号之后，主页的链接确实变了」，进而问：博主改号后怎么知道他改成什么了、作品会不会跟着变、ClipDownloader 受不受影响。
- 方法：读官方文档 + 抓抖音自家页面 / 接口的真实返回 + 测试机（游客态）上看 App 实际调用的接口返回。第三方文章只作旁证。每条事实后面标了证据等级：`【一手·官方文档】` `【一手·实测】` `【旁证】` `【推断】`；第 3 节里的 `【内部】` 指第 2 节的实验记录。
- 调研时的脚本和原始抓取在 `/tmp/opencode/research/`（`id_snapshot.py`、`id_listing_probe.py`、`_raw/` 等），属临时文件，未入库。

---

## 0. 结论先行

1. **主页链接路径里的 `sec_uid` 不因改抖音号而变。** 所有证据都指向这里：路径段是 sec_uid 而不是抖音号；官方文档写明 `sec_uid` 是「加密后的 uid」；2022-04、2022-12、2024-10 分享出去的三条主页短链，今天跳转路径里的 sec_uid 原样有效，按它查资料 `status_code=0`。【一手】**唯一没有的是「同一个账号改号前后」的直接对照**——所以严格说这一条是「证据指向」而不是实测。
2. **用户看到的「链接变了」有现成的解释**：App 里「分享主页 → 复制链接」每次都生成一条新的 `v.douyin.com/<码>/`，它 302 到 `/share/user/<sec_uid>?u_code=…&did=…&iid=…×tamp=…`，`?` 后面是每次分享都不同的追踪参数。改号前复制一次、改号后又复制一次，两条必然不同，与 sec_uid 是否变化无关。【一手·实测跳转结构 + 推断】
3. **会变的只有抖音号（`unique_id`）和昵称；不变的是 `uid` → `sec_uid` → 每件作品的 `aweme_id`。** 作品不跟抖音号走：2021–2023 年的作品今天仍按原 ID 打开；旧作品页显示的是作者**当前**昵称（自然实验：2023-11 的分享口令写「Eva桑」，今天同一作品页是「Eva」，sec_uid 没变）。【一手】
4. **「他改成什么了」的查法（都不需要登录）**：拿旧的 sec_uid 调 `https://www.iesdouyin.com/web/api/v2/user/info/?sec_uid=<sec_uid>`，返回的 `user_info.unique_id` 就是当前抖音号；或者拿他任意一个作品 ID 访问 `https://www.iesdouyin.com/share/video/<aweme_id>/`，内嵌的作者对象里有当前 `sec_uid`、`unique_id`、`nickname`。【一手·实测，两条都复验过】反过来，**只拿旧抖音号找不回人**（旧号搜不到本人，还可能被别人注册）。
5. **对 ClipDownloader：改抖音号是「静默」的，改昵称才是今天就会出问题的地方。** 拉新按 `sec_user_id=<sec_uid>` 请求，sec_uid 不变就照常返回；App 只读 `author.nickname`、从不读抖音号，所以界面完全看不出改号。而作品库「按博主」按**作者名**归并、作品目录也按作者名建——博主改名后，同一个人被拆成两组、新作品落到新名字的目录。【代码事实 + 一手自然实验】
6. **万一 sec_uid 真的失效了（目前无任何一手证据）**，App 现在的表现是「拉新失败」，没有找回逻辑。找回链路已验证可行：已下载作品的 `aweme_id` → 作品分享页 → 当前 `author.sec_uid`。【一手·实测】
7. **修改规则**：官方网页帮助中心没有这个条目；「180 天内只能改一次」是 App 内提示语被教程转述的口径，第三方说法互相矛盾（180 天 / 30 天 / 一年 / 一生）。【旁证】

---

## 1. 对 ClipDownloader 的含义

### 1.1 现状（来源：源码 v1.4.2）

| 事实 | 位置 |
|---|---|
| 博主的唯一键是 `sec_uid`：`SavedProfile.profileId`，键 `DOUYIN:<sec_uid>` | `model/SavedProfile.kt:11, 39, 58` |
| 规范主页链接 = `https://www.douyin.com/user/<sec_uid>` | `model/SavedProfile.kt:50` |
| 链接识别只认 `douyin.com/user/MS4w…` 和 `iesdouyin.com/share/user/<id>`；不接受抖音号 | `download/PlatformParser.kt:138-139` |
| 拉新请求 `/aweme/v1/web/aweme/post/` 用 `sec_user_id=<sec_uid>` | `download/DouyinUserParser.kt:199, 298` |
| 拉新只取 `author.nickname`，**从不读 `uid` / `unique_id`（抖音号）** | `download/DouyinUserParser.kt:246-247`；全局 grep `unique_id` 零命中 |
| 拉新失败时直接报「拉新失败」，没有「换一个标识再找」的逻辑 | `MainActivity.kt:1236-1241` |
| 作品库「按博主」的归并键是 `平台\|作者名`；作品目录也按作者名 | `model/LibraryGroups.kt:45` |

### 1.2 风险

| 场景 | 拉新 | 作品库 / 目录 | 严重度 |
|---|---|---|---|
| 博主改**抖音号** | 不受影响（sec_uid 不变） | 不受影响；但界面看不到抖音号，用户无从得知 | 低（体验缺口） |
| 博主改**昵称** | 不受影响（拿到的是新昵称） | **同一个人被拆成两组，新作品落到新名字的目录** | **中（已有真实案例：Eva）** |
| 账号注销 / 封禁 | `status_code=5`，「拉新失败」 | 已下载的作品还在 | 低（无从找回，属正常） |
| sec_uid 轮换（目前无证据） | `status_code=5`，「拉新失败」 | 已下载的作品还在 | 目前为零；一旦发生则无法自动跟上 |

### 1.3 建议（未落地）

1. **保存博主时多存 `uid` 和上次已知的抖音号**（`unique_id`、`short_id` 都存）。`uid` 是官方定义的全局不变量；抖音号是唯一会变的东西，存下来才能发现变化。注意 `unique_id` 可能是空字符串，空值不算变化。
2. **每次拉新顺手调一次 `user/info`（免登录免签名），比对抖音号和昵称**，变了就提示「TA 的抖音号已从 A 改为 B」「TA 改名了：X → Y」。
3. **拉新拿到 `status_code=5` 时自动找回**：取该博主任一已下载作品的 `aweme_id` → 作品分享页 → `_ROUTER_DATA` 里的 `author.sec_uid` → 与旧值不同则迁移主键并重试。
4. **作品库「按博主」改成按稳定 ID 归并**（sec_uid 或 uid），作者名只做展示；作品目录的博主名沿用首次下载时的名字或改用 ID，避免改名后拆成两个目录。
5. **不要试图从旧抖音号找回**：旧号搜不到本人，且可能已被别人注册。

---

## 2. 实验记录（测试机 `192.168.30.124` 游客态 + 主机直连，2026-12-24）

测试机上为调研装了带临时日志的调试构建（日志只打印接口返回的作者标识和第 1 页原文开头，源码已还原、未提交）。

### 实验 1：作品列表接口返回的作者标识（测试机，游客态）

- 请求：`sec_user_id=MS4wLjABAAAAKoSHpdcrBtD-BLlPR7AgdRhynsJ8U257_t6ONiiopTbYtkichnIYIu_32ba9sF1O`
- 返回：HTTP 200、`status_code=0`、`has_more=1`、`aweme_list=20`；`aweme_list[].author`：`uid=3112030633462218`、`sec_uid=<与请求相同>`、**`unique_id` 为空**、`short_id` 为空、`nickname=nie11`。
- 结论：列表接口带数字 `uid` 和 `sec_uid`，但（游客态下）**不带抖音号**——要查抖音号不能靠这个接口。

### 实验 2：作品列表接口对「不存在的 sec_uid」的返回（基线）

- 把上面 sec_uid 改掉最后一位，在测试机上拉新。
- 返回：HTTP 200、**`status_code=5`**、`aweme_list=null`、顶层字段 `aweme_list, log_pb, status_code, time_list`；App 日志「桌面作品接口失败：HTTP 200 status=5」，界面「拉新失败」。
- 结论：`status_code=5` 就是「按这个 sec_uid 找不到人」的判定信号。

### 实验 3：主机直接抓博主分享页 `/share/user/<X>`

- 数字 uid 与 sec_uid 各请求一次：都是 HTTP 200、72914 字节，内容是反爬壳页（`_$jsvmprt` JS 虚拟机挑战），没有 `_ROUTER_DATA`。
- 结论：一枚 ttwid 从主机走不通这条通道，不能作为「找回博主」的地基（App 里它本来就只是兜底通道）。

### 实验 4：只凭作品 ID 抓作品分享页 `/share/video/<aweme_id>/`（主机，免登录免签名）

- 请求：`https://www.iesdouyin.com/share/video/7542802139219758355/`（移动端 UA）→ HTTP 200、`_ROUTER_DATA` 存在、无反爬壳。
- `videoInfoRes.item_list[0].author`：`nickname='nie11'`、**`unique_id='nieTvTian'`（抖音号）**、`short_id='65542858211'`、`sec_uid='MS4wLjABAAAAKoSHpdcrBtD-BLlPR7AgdRhynsJ8U257_t6ONiiopTbYtkichnIYIu_32ba9sF1O'`（与 App 里存的逐字符一致）；该对象 19 个字段，不含数字 `uid`。作品统计：评论 109 / 点赞 9825 / 分享 660 / 收藏 649。
- 结论：**作品 ID → 当前 sec_uid + 当前抖音号 + 当前昵称**。ClipDownloader 每个作品都存了作品 ID（`WorkIdRegistry`、`DownloadRecord.itemMediaIds`），具备自动找回的数据基础。

### 实验 5：按 sec_uid 查当前资料 `web/api/v2/user/info`（主机，免登录免签名）

- `https://www.iesdouyin.com/web/api/v2/user/info/?sec_uid=<真实 sec_uid>` → HTTP 200、`status_code=0`、`user_info.nickname='nie11'`、**`user_info.unique_id='nieTvTian'`**、`short_id='0'`、返回的 `sec_uid` 与请求一致。
- 不存在的 sec_uid → HTTP 200、`status_code=5`、没有 `user_info`。
- 结论：**拿旧的 sec_uid 就能直接读到当前抖音号**，这是回答「他改成什么了」最短的路。

### 实验 6：按抖音号反查 `live.douyin.com/<抖音号>`（主机，桌面 UA）

- `https://live.douyin.com/nieTvTian` → HTTP 200、956009 字节，页面里恰好 1 个 sec_uid，与已知一致。
- 不存在的抖音号 → HTTP 200、952759 字节、页面里 0 个 sec_uid。
- 结论：**只在抖音号仍是当前值时可用**；改号后对旧号无效。

### 实验 7：三条历史主页短链（复现调研员的证据）

| 短链 | 分享时间（跳转参数 `timestamp`） | 今天 302 的落地路径 | 今天按该 sec_uid 查 `user/info` |
|---|---|---|---|
| `v.douyin.com/NGbgfya/` | 2022-04-08 | `/share/user/MS4wLjABAAAAnq1GbE2P0d…` | `status_code=0`，昵称「TikTok」，抖音号 `WeTikTok`，作品 153 |
| `v.douyin.com/h17aA6H/` | 2022-12（公开出处） | `/share/user/MS4wLjABAAAAfLsItSD2Wi…` | `status_code=0`，昵称「DOU+小助手」，抖音号 `doujiaxzs`，作品 2076 |
| `v.douyin.com/iBbqurfA/` | 2024-10-11 | `/share/user/MS4wLjABAAAA3hti6A55P3…` | `status_code=0`，昵称「DDLink-聚合链接」，抖音号 `46957145657`，作品 5 |

- 三条落地路径都是 `/share/user/<sec_uid>`；`?` 后面是 `did`、`iid`、`timestamp`、`u_code`、`utm_*` 等每次分享各不相同的追踪参数。
- 结论：sec_uid 至少 4 年 8 个月不变；「链接变了」变的是短链和追踪参数。

### 没有验证的

- **同一个账号改抖音号前后的直接对照**（用户改号前后的两条链接没有拿到）。要补这一条只能做一次真实的改号实验，方案见第 4 节；由于 180 天只能改一次，是否做由用户决定。
- 登录态下作品列表接口的 `unique_id` 是否非空（测试机是游客态）。
- 改抖音号之后旧作品页上的 `unique_id` 多久生效（只验证了改昵称是实时的）。

---

## 3. 平台事实与证据

> 以下为平台侧调研笔记原稿。其中 `【内部】` 指本文第 2 节的实验记录；提到的 `/tmp/opencode/research/…` 是调研时的临时路径。
> **注意编号**：本节内部的小节编号（0–6、附录）和交叉引用（如「见 1(d)」「第 3 节 Q5」「第 4 节 7」）都是这份笔记自己的编号，与全文的 0–4 节无关。

- 验证日期：**2026-12-24**（下文所有「实测」均指当天）
- 验证环境：主机直连（未登录、未实现任何签名）+ 本机已有的 chromium（headless，只用于渲染公开页面）。**未操作任何手机 / adb，未改动任何仓库文件。**
- 调研方式：读官方文档、抓抖音自家页面 / 接口的真实返回、跟踪短链 302；第三方文章只作旁证。
- 本文不含任何实现代码建议以外的改动；第 6 节的「可执行结论」只是建议，未落地。

**证据等级标记**

| 标记 | 含义 |
|---|---|
| 【一手·官方文档】 | developer.open-douyin.com 文档、douyin.com 上的官方协议 / 帮助页原文 |
| 【一手·实测】 | 当天直接抓取抖音自家页面 / 接口得到的真实返回（可按附录 A 复现） |
| 【内部】 | 父会话提供的测试机实测（`/tmp/opencode/research/clipdownloader-facts.md`、`实验方案-抖音改号.md`），本文未重复验证 |
| 【旁证】 | 第三方文章、开源项目 README、抖音站内用户评论 / 教程视频文字稿 |
| 【推断】 | 由上面各类证据推出，**来源没有直接写明** |

---

### 0. 结论先行

1. **【用户实测·链接变化】「链接变了」最可能是分享短链 / 追踪参数变了，不是 `/user/<sec_uid>` 的路径变了——但这是证据指向，不是对用户两条链接的直接比对。** 一手事实：主页路径段是 sec_uid 而非抖音号（页面路径 `MS4wLjABAAAAbxfX…`，页面显示「抖音号：yunxizimeiti668」）；主页分享短链 302 → `iesdouyin.com/share/user/<sec_uid>?<每次分享都不同的 u_code/did/iid/timestamp…>`；页面加载后地址栏不追加任何 query；2022 年分享出去的 sec_uid 今天仍然有效；官方文档写明 sec_uid 是「加密后的 uid」。**用户改号前后的两条链接我没有拿到，所以 (a)(b) 未能直接判定**，第 1 节给了 30 秒自检办法。
2. **【作品】作品不跟抖音号走。** `aweme_id` 是作品的独立键：2021 / 2022 / 2023 年分享出去的作品短链今天仍 302 到同一个 19 位 `aweme_id`；旧作品页显示的是作者**当前**昵称（自然实验：2023-11 分享口令写「Eva桑」，今天同一作品页显示「Eva」）；作品分享页内嵌的 `author.sec_uid` 就是作者当前的 sec_uid。
3. **【不变量与找回】不变的是数字 `uid`（官方：注册即生成的全局 ID）和由它加密得到的 `sec_uid`，以及每件作品的 `aweme_id`；会变的只有抖音号（`unique_id`）和昵称。** 找回链：旧 sec_uid → 官方 `user/info` 直接读到**当前**抖音号；任意一个 `aweme_id` → `iesdouyin.com/share/video/<aweme_id>/` → 当前 `author.sec_uid`（免登录、免签名）。**只有旧抖音号时没有可靠的公开找回办法**（旧号搜不到本人，且可能被别人注册）。
4. **【对 ClipDownloader 的表现】只要 sec_uid 不变，`/aweme/v1/web/aweme/post/?sec_user_id=<sec_uid>` 照常返回，改抖音号在 App 里「静默」**——因为 App 只读 `author.nickname`、从不读抖音号。【推断】+【内部】基线：人存在 → `status_code=0`；人不存在 → `status_code=5`、`aweme_list=null`、界面「拉新失败」。真正会出问题的同类场景是**改昵称**（已有真实案例），见 1(d)、6。
5. **【规则】官方网页帮助中心没有「修改抖音号」条目；「180 天内仅能修改一次、最多 16 字符、字母 / 数字 / 下划线 / 点」是 App 内提示语被大量教程转述的口径【旁证】**，第三方之间互相矛盾（180 天 / 30 天 / 一年一次 / 一生一次）。

---

### 1. 用户实测：改抖音号后主页链接变化

> 背景：用户在自己账号上实测「修改抖音号之后，主页的链接确实变了」。这是事实，本节不否定它，只拆解「变的是哪一段」。
> **局限先说清楚：我没有拿到用户改号前后的两条链接，所以 (a)(b) 没有「同一账号前后对照」的直接证据。** 父会话快照里的样本账号（昵称 nie11，抖音号 `nieTvTian`）在 20:22:58 复查时抖音号仍是 `nieTvTian`、sec_uid 未变，**不能**当作改号对照。

#### (a) 变的是哪一段：sec_uid 本身，还是短链 / 追踪参数

**结论：所有一手证据都指向「路径里的 sec_uid 不因改抖音号而变，变的是短链或参数」。【推断】未做同账号前后比对。**

| 证据 | 内容 | 等级 / 验证方式 |
|---|---|---|
| E1 路径段 ≠ 抖音号 | `https://www.douyin.com/user/MS4wLjABAAAAbxfXvU5w-DufBiDYIdWoTIH_Qrb9S5v0QKhhW7keJ3gVoZN-6_syEhBAabi563yV` 渲染后标题「谦376的抖音 - 抖音」，正文「抖音号：yunxizimeiti668」，`<link rel="canonical">` 就是这个 sec_uid 地址。路径放的是 sec_uid，页面上显示的抖音号是另一个独立字段 `unique_id` | 【一手·实测】headless 渲染；主页接口 `user/profile/other` 返回 `unique_id:"yunxizimeiti668"` |
| E2 短链的 302 目标 | 3 条公开主页短链（2022-04、2022-12、2024-10 分享）都 302 到 `https://www.iesdouyin.com/share/user/<sec_uid>?u_code=…&did=…&iid=…&with_sec_did=1&sec_uid=…&timestamp=…&utm_source=copy…`。**路径段是 sec_uid；`timestamp`、`u_code`（分享者码）、`did`/`iid`（设备码 / 安装码）是逐次分享各不相同的追踪参数** | 【一手·实测】`curl -D -` 看 Location，见附录 A。样本：`v.douyin.com/NGbgfya/`（`timestamp=1649410526`）、`v.douyin.com/iBbqurfA/`（`timestamp=1728659283`）、`v.douyin.com/h17aA6H/` |
| E3 页面不会自己加参数 | headless 打开 7 个真实主页，加载完成后 `location.href` 与输入完全一致，**没有追加 `?vid=` 或任何 query** | 【一手·实测】CDP `Runtime.evaluate(location.href)` |
| E4 抖音号当不了路径 | `https://www.douyin.com/user/rmrb`（`rmrb` 是账号「大地之行」的真实抖音号）页面显示「用户不存在」，主页接口返回 `status_code=2, status_msg="UserId不合法", user={}`；不存在的路径同样结果 | 【一手·实测】headless 渲染 + 抓接口 |
| E5 sec_uid 由 uid 派生 | 官方小游戏文档：`sec_uid` = 「加密后的 uid」；`uid` = 「用户用手机号在抖音注册登录后，就会生成全局唯一UID」 | 【一手·官方文档】<https://developer.open-douyin.com/docs/resource/zh-CN/mini-game/develop/api/javascript-api/open-capacity/game-rank/rank-res-item> ；<https://developer.open-douyin.com/docs/resource/zh-CN/local-life/connect/user-identity-verification> |
| E6 时间稳定性 | 2022-04、2022-12、2024-10 三条旧短链里的 sec_uid，今天在官方 `user/info` 上全部 `status_code=0`，返回同一个 sec_uid 和**当前**抖音号 | 【一手·实测】见 (b) 表 |
| E7 分享链接是「生成物」 | 官方「个人页跳转链接获取」接口：按需生成跳转链接，「入参中的过期时间为生产短链的过期时间，实际跳转同样会受用户账号的影响」，返回 `https://open.douyin.com/platform/oauth/slink/?token=…&client_key=…` | 【一手·官方文档】<https://developer.open-douyin.com/docs/resource/zh-CN/dop/develop/openapi/video-management/jump/get-user-profile> |

**对用户观察的解释（【推断】）**：App 里「分享主页 → 复制链接」每次都生成一条新的 `v.douyin.com/<码>/`，其 302 目标带当次分享的 `timestamp/u_code`。所以「改号前复制一次、改号后又复制一次」看到两条不同的链接是必然的，与 sec_uid 是否变化无关。

**没有复现的一点**：父会话提到的 `?vid=` 参数，我在本环境的页面加载与接口里都没有出现（E3）；它的来源未查明（见第 4 节 7）。

**30 秒自检（给用户 / 父会话，按顺序）**

1. 拿出改号前、改号后的两条「主页链接」。
2. 如果是 `v.douyin.com/xxxx/`：各跑一次 `curl -sS -o /dev/null -D - -A '<移动端UA>' 'https://v.douyin.com/xxxx/' | grep -i '^location'`，比较 `/share/user/` 后面的 `MS4w…`（**忽略 `?` 之后的所有内容**）。
3. 如果是 `www.douyin.com/user/MS4w…?…`：只比较 `?` 之前的路径。
4. 用**旧** sec_uid 调 `https://www.iesdouyin.com/web/api/v2/user/info/?sec_uid=<旧sec_uid>`：
   - `status_code=0` 且 `user_info.unique_id` = 新抖音号 → **sec_uid 没变，变的只是抖音号**；
   - `status_code=5`（无 `user_info`）→ 旧 sec_uid 已失效（见 (c) 的找回办法）。
5. 若两条链接的 `MS4w…` 路径段**确实不同**且旧值返回 `status_code=5`，那就是 sec_uid 轮换——目前没有任何一手证据支持这种情况，但若出现，请保留两条链接，这是目前唯一能推翻本节结论的证据。

#### (b) 修改抖音号后，旧的 sec_uid 链接是否还有效

**结论：未找到官方明文。旁证一致认为有效；一手观察证明 sec_uid 至少 4.6 年不变、且与抖音号是同一账号记录上的两个独立字段 → 旧 sec_uid 链接应继续有效【推断】。真正会让旧 sec_uid 链接失效的是账号本身没了（注销 / 封禁）。**

- **一手·实测（时间稳定性）**：3 个账号的旧 sec_uid 今天仍可解析，返回的 sec_uid 与当年逐字符相同：

| 短链（公开来源 / 分享时间） | sec_uid | 今天官方 `user/info` 返回 |
|---|---|---|
| `NGbgfya`（知乎文章 2022-04-22；跳转参数 `timestamp=1649410526`） | `MS4wLjABAAAAnq1GbE2P0d5CJy7t0xEBbLBeInoQDRCCKjS72I_fjKw` | `status_code=0`，昵称「TikTok」，抖音号 `WeTikTok`，作品 153 |
| `h17aA6H`（CSDN 文章 2022-12-03） | `MS4wLjABAAAAfLsItSD2WiJrsji1g_iZv-it6W2CcvBFkdUwMjTeSD4` | `status_code=0`，昵称「DOU+小助手」，抖音号 `doujiaxzs`，作品 2076 |
| `iBbqurfA`（掘金文章 2024-11-09；`timestamp=1728659283`） | `MS4wLjABAAAA3hti6A55P3CEPkEkSgUuPBcb45kuGFNDkPG-G7gjFPNcs_nZsZ5_Q-0l1bqNXLSu` | `status_code=0`，昵称「DDLink-聚合链接」，抖音号 `46957145657`，作品 5 |

- **一手 + 旁证的前后对照（uid / sec_uid）**：那篇 2022-12 的 CSDN 文章同时记了该账号的数字号 `iesdouyin.com/share/user/70258503077`；今天主页接口对同一 sec_uid 返回 `uid:"70258503077"`。即 uid 与 sec_uid 这一对，2022-12 与 2026-12 完全一致。
- **失效的真实样本（不是改号导致）**：2021 年评论区里出现过的 sec_uid `MS4wLjABAAAAQ001dY-k-DAnnheNEAvZbEhqeFOZN0EW-zhOttgab2yxn6fBYuEZF4nG5u4I2`，今天主页接口返回 `status_code=2 "UserId不合法"`，页面「用户不存在」。外部无法判断是注销还是封禁。
- **官方对「账号没了」的规定**【一手·官方文档】：《"抖音"用户服务协议》（更新日期 2026-02-13）3.11：「账号注销后，我们将对账号内的信息做删除或者匿名化等处理……账号注销后，您将无法使用该账号登录抖音，也无法找回账号相关的任何内容或信息。」<https://www.douyin.com/draft/douyin_agreement/douyin_agreement_user.html>
- **旁证（互相矛盾，都不指明是哪种链接）**：
  - 说「失效」：php中文网「更改抖音号后，别人通过旧ID无法搜索到你，分享链接也会失效」<https://www.php.cn/faq/1756224.html>；大胡笔记「修改抖音号后，原ID的链接……会失效……显示"账号不存在"」<http://www.10i.com.cn/zmt/douyin/1440.html>
  - 说「有效」：「老链接访问仍有效」<http://x59je0p4.ibbxtx.net/>；「主页URL基于UID生成，不随昵称、头像、简介修改而变更……仅注销账号或平台政策重大调整才可能失效」<https://www.php.cn/faq/3107787.html>
  - 说 sec_uid 稳定（并自己声明这不是抖音的说明）：SocialToAI「就我们所见它跟着账号不变，不像抖音号本人可以改」<https://socialtoai.com/zh/can-ai-read/douyin-sec-uid.md>

> 判断：「失效」的几篇都没有给出证据，也没有说明指的是 `v.douyin.com` 短链、按抖音号的站内搜索、还是 sec_uid 链接；「旧抖音号搜不到本人」是它们真正描述的现象（与店托易「他人搜索旧抖音号时，会提示"用户不存在"」一致）。

#### (c) 如果 sec_uid 真的轮换了，不变的标识是什么；怎么从旧链接 / 旧抖音号找到新链接

**结论：不变量依次是 `uid` → `sec_uid`（uid 的加密形态）→ 每件作品的 `aweme_id`。从旧链接或旧作品出发都能找回；只从旧抖音号出发找不回。**

| 出发点 | 办法 | 可靠性 / 等级 |
|---|---|---|
| 旧 sec_uid 链接 | 直接调 `user/info`（或让 App 继续按 `sec_user_id` 拉新）；需要新抖音号时读 `user_info.unique_id` | **可靠**。今天对 2022 年的 sec_uid 实测可用【一手·实测】 |
| 任意一个旧 `aweme_id` | `https://www.iesdouyin.com/share/video/<aweme_id>/`（移动端 UA）的 HTML 内嵌 `"author":{…"sec_uid":"MS4w…"…}`，即作者**当前** sec_uid；免登录、免签名 | **可靠**。6 条作品实测全部解析出作者 sec_uid；交叉验证：作品 `7683785097111158257` 页面内嵌的 sec_uid 与作者「星辰剪辑师」主页接口返回的 `sec_uid` 逐字符一致【一手·实测】。父会话在测试机上独立得到同一结论【内部】 |
| 数字 `uid` | 同一账号 uid 与 sec_uid 一一对应（7 对样本）；但未找到「uid → sec_uid」的免登录公开接口 | 只能当校验用，不能当找回入口 |
| 旧抖音号 | `https://live.douyin.com/<抖音号>` 的 HTML 内嵌该用户的 sec_uid——**只在该抖音号仍然有效时可用** | 今天对 2 个账号 + 父会话样本共 3 个验证成功；不存在的抖音号返回 200 但页面里 0 个 sec_uid【一手·实测】。**抖音号改掉后旧值即失效**，且旁证称「改完即刻释放，没有缓冲期，热门 ID 可能几分钟内就被抢走」<https://www.ffbo.cn/news/dyhglzhcfxyldhzbdlbzjzyazzjgbzczjnbjddyhzxzhlzqdzphfsdhz.html> ——旧抖音号甚至可能指向**别人**【推断】 |
| 旧抖音号 / 昵称 → 站内搜索 | 网页搜索未登录只返回空壳；搜索接口无签名返回 HTTP 200 空体 | **不可用**（见第 3 节 Q5）【一手·实测】 |

> 注意：作品页里可能不止一个 `MS4w…`（文案 @ 了别人时会出现第二个；样本 `7051955811635006761` 就有 2 个）。要取 `"author":{…}` 对象内的那一个（父会话的 `id_snapshot.py` 已按 `_ROUTER_DATA` 解析，是对的）。

#### (d) 对「按 sec_uid 保存博主、用 `sec_user_id` 拉 `/aweme/v1/web/aweme/post/`」的应用，博主改号后会表现成什么样

**结论：照常返回，不报错，App 里看不出抖音号变了【推断】。未能在真实改号账号上实测。**

- 前提：sec_uid 不变（(a)(b) 的全部证据都支持；无反例）。`/aweme/v1/web/aweme/post/` 的入参只有 `sec_user_id=<sec_uid>`（页面自己发的请求，参数名已实测），抖音号不参与寻址。
- 【内部】父会话在测试机（游客态）的基线：人存在 → HTTP 200 `status_code=0`；人不存在 → HTTP 200 `status_code=5`、`aweme_list=null`，界面「拉新失败」；列表项 `author` 里有 `uid`、`sec_uid`，**`unique_id` 为空**。
- 【一手·实测】本机对这两个接口的探测全部被风控拦下，**没有拿到它们的真实响应体**：`/aweme/v1/web/aweme/post/`、`/aweme/v1/web/aweme/detail/` 在 headless 里返回 HTTP 200 空体（4 次尝试中的 3 次）或 HTTP 403（首次），页面作品区显示「服务异常，重新刷新拉取数据」；直接 curl 则 403 `Blocked by ArgusSecurityPlugin Uifid Not Found`。主页资料接口 `user/profile/other` 同环境正常。
- 四种候选表现的判定：

| 表现 | 触发条件 | 依据 |
|---|---|---|
| **照常返回** | sec_uid 未变（改抖音号、改昵称、换头像都不影响） | 【推断】+【内部】基线 |
| 空列表 / `status_code=5` | `sec_user_id` 对应的账号不存在（注销 / 封禁）或根本不是合法 sec_uid | 【内部】`status_code=5`；【一手·实测】`user/info` 对无效 sec_uid 返回 `status_code=5`，主页接口返回 `status_code=2 "UserId不合法"` |
| `status_code` 非 0 的其它值 | 请求本身被风控（缺设备指纹 / 签名） | 【一手·实测】本机所见：空体或 403 |
| 403 | 同上 | 同上 |

- **顺带的真实风险是改昵称而不是改抖音号**：App 只读 `author.nickname`【内部】，而作者改名后旧作品页会显示新名字（见 2(h) 的 Eva 案例），拉新拿到的就是新昵称。父会话已指出作品库「按博主」的归并键是作者名【内部】——同一个人会被拆成两组。这个问题**今天就有公开实例**，不需要等一次 180 天的改号实验。
- 另一个细节：`unique_id` 可能为空字符串（样本「李永乐老师」在 `user/info` 里 `unique_id:""`）。若日后用抖音号做「是否改号」的比对，不能把空值当成变化。

#### (e) `uid` 与 `sec_uid` 的关系；`MS4wLjABAAAA` 前缀的含义

**结论：sec_uid 是由 uid 加密得到的，不是独立分配的随机值【一手·官方文档 + 一手·实测的结构观察】；`MS4wLjABAAAA` 解码后是固定头部 `"1.0.0"` + `0x01` + `0x000000`，「版本号 1.0.0」是【推断】，没有官方说明。**

- 【一手·官方文档】`sec_uid`：「加密后的 uid」——小游戏 `RankResItem` 字段表 <https://developer.open-douyin.com/docs/resource/zh-CN/mini-game/develop/api/javascript-api/open-capacity/game-rank/rank-res-item>；`tt.getImRankData` 同样写「加密后的 sec_uid」「加密后的 uid」<https://developer.open-douyin.com/docs/resource/zh-CN/mini-game/develop/api/javascript-api/open-capacity/game-rank/getImRankData>
- 【一手·官方文档】`uid`：「抖音全局用户ID。用户用手机号在抖音注册登录后，就会生成全局唯一UID。注意：UID对开发者不可见，开发者也无需关注。」<https://developer.open-douyin.com/docs/resource/zh-CN/local-life/connect/user-identity-verification>
- 【一手·实测】base64url 解码 15 个有效 sec_uid：
  - 前 **9 字节完全相同**：`31 2e 30 2e 30 01 00 00 00` = ASCII `1.0.0` + `0x01` + 三个 `0x00`；
  - 其后是 **32 字节或 48 字节的不透明数据**（16 的整数倍）；uid 的字节在解码结果里**不可见**（在已知 uid 的样本里按大端搜 uid 字节，命中位置均为 -1）→ 是加密，不是可逆编码；
  - 载荷长度与 uid 大小相关（7 对样本，字段来自主页接口 `user/profile/other`）：

| 账号 | 抖音号（`unique_id`） | uid | uid 位数 | sec_uid 长度 | 载荷字节 |
|---|---|---|---|---|---|
| 谦376 | yunxizimeiti668 | 7615301173351859259 | 63 | 76 | 48 |
| 无味 | tccmj18181818 | 3456507108136763 | 52 | 76 | 48 |
| 星辰剪辑师 | 41466715388 | 100429063225 | 37 | 55 | 32 |
| Stanger | Stanger0716 | 62532897874 | 36 | 55 | 32 |
| 卓玛声影集（大） | cz04020104 | 78715930737 | 37 | 55 | 32 |
| 大地之行 | rmrb | 95890867381 | 37 | 55 | 32 |
| DOU+小助手 | doujiaxzs | 70258503077 | 37 | 55 | 32 |

  → 载荷长度跟着 uid 的位数走，符合「由 uid 派生后加密」，不符合「定长随机串」【推断】。
- 【一手·实测】同一种 `MS4wLjABAAAA…` 信封也用在设备号、安装号上：短链 302 目标里 `did=MS4wLjABAAAA…`、`iid=MS4wLjABAAAA…`。所以它是通用的「加密编号」容器格式，不是用户专属【推断】。
- 【旁证】SocialToAI：「`MS4wLjABAAAA` 是格式的固定前缀，区分账号的是后面的部分。这是我们从编号里看到的，不是抖音的说明。」
- **没查清的**：明文里除 uid 外是否还有别的内容（时间戳 / 随机数）；因此「同一账号是否存在多个同时有效的 sec_uid」无法排除，也没有任何样本显示存在。这是 (a)(b) 结论背后唯一的结构性未知。

---

### 2. 博主改号后作品是否变化

#### (f) 作品 ID 是否与抖音号 / sec_uid 无关；改号后旧作品 ID 是否仍有效

**结论：`aweme_id` 是作品的独立键，发布时分配、长期不变（2021 / 2022 / 2023 年的作品今天仍按原 ID 打开）；改抖音号不影响它【推断——没有「同账号改号前后」的直接观察】，旁证一致。**

- 【一手·实测】3 条 2021–2023 年的旧作品今天仍可打开，`aweme_id` 不变：

| `aweme_id` | 发布 | 今天的分享页 | 作者（今天的资料） |
|---|---|---|---|
| `7271869157971397944` | 2023-08-27 | 标题「真没拉腿#05 - 抖音」，点赞 608110 | Eva |
| `7051955811635006761` | 2022 年前后（短链见于 2022-07 的 README） | 标题「拿好纸巾（有双倍福利呦）…」 | 萌妹.BT |
| `6947278916893592869` | 2021-04-04 | 标题「想改个好记的抖音号怎么操作？官方教你！…」 | 抖音作者会客厅（企业认证主体：北京字跳网络有限公司） |

- 【一手·实测】分享页只凭 `aweme_id` 就能定位作品与作者：页面地址里没有任何作者标识，HTML 内嵌作者对象。
- 【一手·官方文档】开放平台用 `item_id` / `video_id` 指定视频：「video_id与item_id字段至少要传入一个用于指定视频」<https://developer.open-douyin.com/docs/resource/zh-CN/dop/develop/openapi/video-management/jump/item-info>
- 【旁证】「更改抖音号不会影响你的作品、粉丝、点赞和评论等原有数据」<https://www.chuangxiangniao.com/p/220185.html>；「修改仅调整账号的展示信息……作品、粉丝、点赞、评论等核心数据均会完整保留」<http://zhoukan.cc/law/2026/1019/369731.html>
- **反例（不是改号导致）**：作品被作者删除或设为私密后，同一 `aweme_id` 的页面显示「抱歉，作品不见了 / 因作品权限或已被删除，无法观看，去看看其他作品吧」（样本 `7291982175073881398`、`7298386922798468406`）或「抱歉出错了 / 请尝试在抖音内观看」（`7640346585587426212`）【一手·实测】。外部无法区分删除与私密。

#### (g) 作品链接各形态是否稳定；作品短链是「新生成、旧的仍有效」还是「旧的失效」

**结论：三种形态都落在同一个 `aweme_id` 上，稳定。作品短链是「每次分享新生成、旧的仍有效」——2022-07 起的 7 条旧短链今天全部仍 302 到正确地址【一手·实测】；短链失效的唯一 observed 原因是作品本身没了。**

- 【一手·实测】`https://v.douyin.com/<码>/` → **302** → `https://www.iesdouyin.com/share/video/<aweme_id>/?region=CN&mid=…&u_code=…&…`（图文作品是 `/share/note/<aweme_id>/`）。7 条公开旧短链：

| 短链 | 公开出处 | 跳转参数里的分享时间 | 今天落地的 `aweme_id` | 落地页 |
|---|---|---|---|---|
| `23FsM5g` | GitHub lecepin/douyin-downloader README（2022-07） | — | `7051955811635006761` | 可看 |
| `iRdgEGme` | GitHub tiam-bloom/DouyinSpider README | 2023-11-04 | `7291982175073881398` | 作品不见了 |
| `iRBCq7E9` | 同上 | 2023-11-12 | `7298386922798468406` | 作品不见了 |
| `iRdt6DAJ` | 同上 | 2023-11-04 | `7271869157971397944` | 可看 |
| `nvLWFMPTSq0` | 博客园文章（2026-05） | 2026-05-20 | `7640346585587426212` | 抱歉出错了 |
| `Y5eQdvODPfI` | 同上 | 2026-05-20 | `7593894640743501102` | 可看 |
| `lqyNy30XHIk` | keyapi 文档示例 | 2026-08-19 | `7673461771113401615` | 可看 |

- 「每次分享新生成」的依据：302 目标带当次分享的 `ts`、分享者码 `u_code`、设备码、`share_sign` 等逐次不同的参数【一手·实测】；官方开放平台的视频跳转链接接口写明「入参中的过期时间为生产短链的过期时间，实际跳转同样会受用户账号状态的影响」【一手·官方文档】；旁证「同一个视频每次分享出来的短链可能不一样」<https://linkdigest.dev/blog/douyin-share-text-is-not-a-link>。
- `https://www.iesdouyin.com/share/video/<aweme_id>/`：移动端 UA 下直接渲染出作品标题【一手·实测】。`https://www.douyin.com/video/<aweme_id>`：桌面 SPA，路径即 `aweme_id`，详情接口以 `aweme_id` 为入参【一手·实测·请求参数】（本机被风控，未取到响应体）。
- 【一手·官方文档】开放平台 `/video/list/` 返回的 `share_url` 形如 `https://iesdouyin.com/share/video/<加密串>/?region=CN&mid=<aweme_id>&u_code=…`——分享地址是「加密串 + `mid=<aweme_id>`」的生成物 <https://open.douyin.com/platform/resource/docs/openapi/video-management/douyin/search-video/account-video-list>
- **改号后之前分享出去的作品链接还能打开吗**：短链只解析到 `aweme_id`，与作者抖音号无关 → 能【推断】；无同账号改号前后的直接观察。

#### (h) 作品详情 / 作品页里的作者信息是实时还是快照

**结论：是实时取作者当前资料，不是发布时快照【一手·实测·自然实验】。无官方说明。昵称已验证；抖音号按同一机制【推断】。生效延迟未知。**

- **自然实验（Eva）**：
  - 2023-11-04 的分享口令（DouyinSpider README 原文）：「复制打开抖音，看看【**Eva桑**的作品】真没拉腿# 05 https://v.douyin.com/iRdt6DAJ/」
  - 该短链今天 302 到 `/share/video/7271869157971397944/`，即作品「真没拉腿#05」（`create_time=1693113984`，2023-08-27 发布）。
  - 今天这个作品分享页的 SSR HTML：`"author":{"short_id":"68184719877","nickname":"Eva","signature":"祝大家幸福\n无其他平台 谨防被骗",…,"sec_uid":"MS4wLjABAAAAkzvqfrPQnKFz8e7K08oi4e_WY28XLuN8a4tUWxGYjmzLvN1S5jLKkU_mNlVZF8iM"…}`；meta 描述：「真没拉腿#05 - **Eva**于20230827发布在抖音，已经收获了608110个喜欢」。整页「Eva桑」出现 **0 次**。
  - 官方 `user/info` 对同一 sec_uid 返回 `nickname:"Eva"`、`unique_id:"68184719877"`。
  - → 作者在 2023-11 之后改过名；**旧作品页今天显示的是当前昵称**，作者仍是同一个 sec_uid。
- 其余 5 条作品（2021–2026）分享页里的作者昵称都与主页接口的当前昵称一致【一手·实测】。
- 旁证（互相矛盾）：说实时——「修改成功后，你之前发布的视频、在别人视频下的评论，都会自动更新为新名字」<http://m.tech-ex.com/yule/yule/2026/1023/128597.html>；说快照——「之前已经发布的视频，其来源信息依然会显示发布当时的昵称」<https://www.520zimeiti.cn/24034.html>；折中——「昵称是即时生效的，但你在别处看到的可能还是旧名字……这是显示缓存」<https://noobclaw.com/cn/blog/douyin-username-change-frequency-limit-2026>。实测支持「实时」，缓存延迟未测。
- 字段细节（对做比对很重要）：同一个数字抖音号在不同接口面字段名不同——Eva 在作品分享页是 `short_id:"68184719877"`，在 `user/info` 是 `unique_id:"68184719877"`、`short_id:"0"`；父会话样本（自定义抖音号 `nieTvTian`）在作品分享页同时有 `unique_id:'nieTvTian'`、`short_id:'65542858211'`【内部】。即：`unique_id` = 当前抖音号；`short_id` = 平台初始分配的数字号（`user/info` 里恒为 `"0"`，作品分享页里有值）【推断，基于 8 个样本】。

#### (i) 已下载作品本身：点赞 / 评论数、按 `aweme_id` 拉评论是否受影响

**结论：不受影响【推断】。互动数据挂在 `aweme_id` 上，取数入参里没有作者标识；没有「同账号改号前后」的直接观察，评论接口的响应本机未取到。**

- 【一手·实测】2023 年作品「真没拉腿#05」今天页面仍显示「已经收获了608110个喜欢」；父会话样本作品 `7542802139219758355` 在 20:03 与 20:22 两次读取，评论 109 / 点赞 9825 / 分享 660 / 收藏 649 一致，页面 meta「…于20250826发布在抖音，已经收获了9825个喜欢」。
- 【一手·实测·请求参数】作品详情接口入参 `aweme_id=<id>`；互动数接口 `social/count` 不带作者参数；分享页调用的作品接口 `web/api/v2/aweme/post/` 入参是作者的 `sec_uid` + `item_ids=<aweme_id>`，返回体 `status_code:0`、`aweme_list` 15 条、`has_more:true`，每条带 `statistics`、`comment_list` 键，**不带 `author` 对象、不带 `create_time`**。
- **未取得**：评论列表接口（`comment/list`，按 `aweme_id`）的一手响应——详情接口被风控后页面不会去请求评论。

---

### 3. 逐问题证据

#### Q1 用户标识符各是什么、哪些会变

| 标识 | 谁分配 | 用户能否修改 | 改抖音号后是否变 | 依据 |
|---|---|---|---|---|
| `uid` | 平台，注册时生成 | 不能 | **不变**【推断：sec_uid 是它的加密形态，且二者与抖音号是同一条记录上的不同字段】 | 【一手·官方文档】「用户身份识别」页；【一手·实测】7 对样本 |
| `sec_uid`（`MS4wLjABAAAA…`） | 平台，由 uid 加密得到 | 不能 | **不变**【推断】；时间稳定性有一手观察（2022 → 2026） | 【一手·官方文档】「加密后的 uid」 |
| 抖音号（接口字段 `unique_id`） | 初始为平台分配的纯数字，用户可自定义 | **能** | **就是它本身在变** | 【一手·官方文档】用户协议 3.3「您有权自行设置抖音昵称、头像、抖音号、简介等账号信息」；【一手·实测】字段 `unique_id` |
| `short_id` | 平台初始分配的数字号 | 不能 | 不变【推断】 | 【一手·实测】字段值见 2(h)；【旁证】CSDN 称其为「用户没设抖音号时显示的短号」<https://blog.csdn.net/sayyy/article/details/128165412> |
| `open_id` | 开放平台，按「用户 × 应用」生成 | 不能 | 不变【推断】 | 【一手·官方文档】「抖音用户在一个移动应用/网站应用/小程序中的标识……一个抖音用户在不同应用中会产生不同的 OpenID」<https://developer.open-douyin.com/docs/resource/zh-CN/dop/ability/open-data/user-unique-id> |
| `union_id` | 开放平台，按「用户 × 开发者超管账号」生成 | 不能 | 不变【推断】 | 【一手·官方文档】同页；「未绑定开发者帐号没有该字段」<https://developer.open-douyin.com/docs/resource/zh-CN/dop/overview/words-explain> |
| （附）AlliedID | 按「用户 × 公司主体」生成 | 不能 | 不变【推断】 | 同上 |

补充事实：
- 【一手·官方文档】当前版 `/oauth/userinfo/` 的响应示例只有 `open_id`、`union_id`、`nickname`、`description`、`e_account_role`、`avatar`、`client_key`——**没有 `unique_id` / `short_id`**（当天抓取文档 HTML，两个字段名 0 命中）。即开放平台目前不向开发者暴露抖音号 <https://developer.open-douyin.com/docs/resource/zh-CN/dop/develop/openapi/account-permission/get-account-open-info>
- 【一手·官方文档】官方 `uid`「对开发者不可见，开发者也无需关注」。
- 【一手·实测】主页接口 `user/profile/other` 一次返回全部四个：`{"uid":"7615301173351859259","sec_uid":"MS4wLjABAAAAbxfX…","unique_id":"yunxizimeiti668","short_id":"0","nickname":"谦376"}`。
- 【一手·实测】纯数字抖音号确实存在（星辰剪辑师 `41466715388`、Eva `68184719877`）——是平台分配的初始号，不是用户自选。

#### Q2 主页 URL 形态；路径里放的是什么

| 形态 | 放的是什么 | 今天的实测结果 | 等级 |
|---|---|---|---|
| `https://www.douyin.com/user/<sec_uid>` | sec_uid | 规范形态。标题「<昵称>的抖音 - 抖音」，canonical 指向自身，页面显示「抖音号：<unique_id>」 | 【一手·实测】 |
| `https://www.douyin.com/user/<抖音号>` | 抖音号 | **不存在这种形态**：显示「用户不存在」，接口 `status_code=2 "UserId不合法"` | 【一手·实测】 |
| `https://www.douyin.com/user/self?…` | 登录用户自己 | 官方帮助页里指向「我的作品 / 喜欢 / 收藏」的链接用这种写法（需登录） | 【一手·实测】帮助页 HTML |
| `https://v.douyin.com/<码>/`（主页分享短链） | 一次性分享码 | 302 → `www.iesdouyin.com/share/user/<sec_uid>?<追踪参数>` | 【一手·实测】3 条 |
| `https://www.iesdouyin.com/share/user/<sec_uid>` | sec_uid | 移动端 UA 下标题「<昵称>的主页 - 抖音」；桌面 curl 只拿到 SPA 空壳 | 【一手·实测】 |
| `https://www.iesdouyin.com/share/user/<uid>` | 数字 uid | 当天返回 SPA 空壳、无跳转，**未能验证** | 【旁证】CSDN 2022：「手机版抖音可用、web 版不可用」 |
| `https://live.douyin.com/<抖音号>` | 抖音号 | 可用，页面 HTML 内嵌 sec_uid；抖音号失效后页面里 0 个 sec_uid | 【一手·实测】 |
| `open.douyin.com/platform/oauth/slink/?token=…&client_key=…` | 一次性 token | 官方接口按 `open_id` 或 `account` 生成；「`open_id` 与 `account` 字段至少要传入一个用于指定用户，同时传入时会选用 `open_id`」。抓到的文档正文里没有 `account` 的字段说明，`account` = 抖音号属【推断】 | 【一手·官方文档】 |

**博主改抖音号后，`/user/<sec_uid>` 是否仍有效**：见 1(b)——证据指向有效【推断】，无同账号前后对照。

#### Q3 官方对「修改抖音号」的规则

- **官方网页帮助中心未收录该规则**【一手·实测】：`https://www.douyin.com/help` 渲染后 11595 字可见文本，分类为登录注册 / 账号信息查询 / 账号认证及注销 / 封禁处罚 / 举报及账号安全 / 互动操作 / 推荐及流量 / 播放问题；全页「抖音号」只出现一次（「若只需确认抖音号，PC端登录后将鼠标悬停在头像上即可看到」）。
- **官方教程视频存在但无文字稿**【一手·实测】：`https://www.douyin.com/video/6947278916893592869`「想改个好记的抖音号怎么操作？官方教你！」（2021-04-04），作者「抖音作者会客厅」，企业认证主体「北京字跳网络有限公司」，简介「这里是抖音创作者的专属会客厅……实时同步官方政策和最新活动」。视频内容未转写，规则原文未取得。
- **App 内提示语的转述（旁证，含抖音站内教程视频的文字稿）**：
  - 「抖音号……只能包含字母、数字和下划线，还有点，一百八十天，半年之内只能修改一次，最多的话是十六个字符」——`https://www.douyin.com/shipin/7256646922918742051` 的 AI 文稿
  - 「抖音号每180天仅可修改1次，自上次成功修改当日开始计算」「长度4–20位，仅支持字母、数字、下划线」——<https://www.3835.com/douyin/25841.html>
  - 「修改抖音号后……他人搜索旧抖音号时，会提示"用户不存在"」「付费突破 180 天限制都是骗局」——<https://diantuoyi.com/article/7693.html>
  - 2021 年该官方视频下的用户评论（与 180 天口径吻合，也反映 confusion）：「我都等了半年了，还是改不了」「为什么我那显示180天后才能修改」「抖音号只能改一次吧我改了一次，再想改就不行改不了」
- **矛盾点**（均为旁证）：修改频率 180 天一次（多数）/ 30 天一次（<https://insight.xiaoduoai.com/e-commerce-information/douyin-information/guide-to-changing-your-douyin-id-three-es0rr.html>、<https://www.3835.com/douyin/25246.html>）/ 一年一次 / 一生一次（<https://www.webziv.com/archives/62837.html>）；长度 16 字符（站内视频文稿）vs 4–20 位（博客）；是否允许纯数字——有博客称「纯数字是不可以的」，但平台分配的纯数字抖音号大量存在【一手·实测】。

#### Q4 sec_uid 是否可能变化；`aweme_id` 查详情返回的 `author.sec_uid` 是否就是当前值

- **没有找到任何官方说明或一手证据表明同一账号的 sec_uid 会变。** 逐场景：
  - 注销后重新注册：官方协议 3.11 规定注销后信息被删除或匿名化、无法找回；重新注册是「注册」行为，会生成新的全局 uid（官方：注册登录后生成 uid）→ 新账号、新 sec_uid【推断】。
  - 账号迁移 / 换绑手机：**未找到一手证据**。
  - 平台升级 / 格式迁移：**未找到一手证据**；观察到的反面事实是 55 字符与 76 字符两种 sec_uid 同时有效，2022 年的 sec_uid 今天仍有效。
  - 账号消失（注销或封禁，外部不可区分）：旧 sec_uid 返回 `status_code=2 "UserId不合法"`【一手·实测】。
- **`aweme_id` → `author.sec_uid`**：
  - `/aweme/v1/web/aweme/detail/`：本机被风控（HTTP 200 空体 / 403），**未取到一手响应**。
  - 等价的一手面：作品分享页 `iesdouyin.com/share/video/<aweme_id>/` 的 HTML 内嵌 `author.sec_uid`，即作者当前 sec_uid；与主页接口交叉验证一致（星辰剪辑师；Eva 的旧作品在改名后仍指向同一 sec_uid）。
  - 【内部】测试机游客态下列表接口 `author.sec_uid` 与请求的 `sec_user_id` 相同；【旁证】第三方接口文档把作品详情里的 `author.id` 归一化为 sec_uid <https://getanydata.com/zh/answers/douyin-sec-uid>

#### Q5 只知道旧抖音号时的找回途径

| 途径 | 可靠性 | 说明 / 等级 |
|---|---|---|
| 站内按抖音号搜索 | 改号后**搜不到本人** | 【旁证】店托易、xiaoduoai「修改后原抖音号将失效，其他用户需通过新抖音号或昵称搜索」。未在 App 内实测 |
| 站内按昵称搜索 | **不可靠** | 昵称不唯一且可改；【旁证】KOLens「几十个账号可以叫同一个名字，达人随时能改名」<https://kolens.ai/zh-CN/answers/how-to-look-up-a-douyin-account> |
| 网页搜索（`www.douyin.com/search/<词>`） | 未登录不可用 | 【一手·实测】只返回 72914 字节 SPA 空壳；搜索接口无签名返回 HTTP 200 空体 |
| `live.douyin.com/<抖音号>` | 仅当抖音号仍是当前值时可用 | 【一手·实测】成功 3 例、失败 1 例（不存在的抖音号）。**改号后对旧号无效** |
| 官方 `get_user_profile`（传 `account`） | 需要应用鉴权（client_token），不需要用户授权 | 【一手·官方文档】；本文未调用 |
| 从旧作品反查 | 可靠，但需要至少一个 `aweme_id` | 见 1(c) |

**不登录能否把「抖音号 → sec_uid」对上**：能，当且仅当该抖音号仍有效——`live.douyin.com/<抖音号>`（附录 A 第 4 条），不需要签名或登录。其余公开接口（主页、作品列表、搜索）需要 `msToken` + `a_bogus` 签名或登录。

---

### 4. 没查清或存在矛盾的地方

1. **用户实测的前后两条链接未取得** → (a)(b) 没有「同一账号改号前后」的直接比对；结论是证据指向 + 推断。父会话快照账号在 20:22:58 抖音号未变，不能当对照。
2. **官方没有「改抖音号不影响 uid / sec_uid」的明文** → 只能从「sec_uid = 加密后的 uid」+「抖音号是独立可改字段」推出。
3. **sec_uid 明文构成未知** → 无法排除「同一账号存在多个有效 sec_uid」；也无样本显示存在。
4. **修改规则三方口径矛盾**（180 天 / 30 天 / 一年 / 一生；16 字符 / 4–20 位；能否纯数字），官方网页无原文，官方视频无文字稿。
5. **「改号后旧链接失效」的三方说法**不指明链接形态、无证据，与另一部分三方及全部一手证据相反。
6. **`/aweme/v1/web/aweme/post/`、`/aweme/detail/`、评论接口的一手响应本机未取到**（风控：HTTP 200 空体 / 403）→ (d)(i) 的接口层结论依赖【内部】基线与【推断】；`author.sec_uid` 在这两个接口里的字段未亲眼验证。
7. **`?vid=` 参数的来源未复现**：页面加载与 SPA 内跳转（首页重定向到 `/jingxuan`，未找到可点的用户链接）都没有出现该参数。
8. **(h) 的直接证据只覆盖「改昵称」**；改抖音号后旧作品页上的 `unique_id` 如何、多久生效，未观察到（旁证称「刷新缓存后生效」）。
9. **Wayback Machine 不可达**（curl 90 秒超时、webfetch 超时）→ 没有历史快照可做第二组前后对照。
10. **`iesdouyin.com/share/user/<uid>` 形态未验证**（当天只有 SPA 空壳）。
11. **3 条旧短链落到「作品不见了 / 抱歉出错了」**，无法区分作者删除、设为私密还是其它原因。
12. 抖音号改掉后多久被释放、能否被他人注册，只有旁证。

---

### 5. 参考链接

**官方（一手）**

1. 用户身份识别（uid / OpenID / UnionID / AlliedID 定义）— <https://developer.open-douyin.com/docs/resource/zh-CN/local-life/connect/user-identity-verification>
2. 获取用户在同主体应用间的唯一标识 — <https://developer.open-douyin.com/docs/resource/zh-CN/dop/ability/open-data/user-unique-id>
3. 名词解释（open_id / unionid）— <https://developer.open-douyin.com/docs/resource/zh-CN/dop/overview/words-explain>
4. 获取用户公开信息 `/oauth/userinfo/` — <https://developer.open-douyin.com/docs/resource/zh-CN/dop/develop/openapi/account-permission/get-account-open-info>
5. 个人页跳转链接获取 — <https://developer.open-douyin.com/docs/resource/zh-CN/dop/develop/openapi/video-management/jump/get-user-profile>
6. 视频详情页跳转链接获取 — <https://developer.open-douyin.com/docs/resource/zh-CN/dop/develop/openapi/video-management/jump/item-info>
7. 小游戏 `RankResItem`（sec_uid = 加密后的 uid）— <https://developer.open-douyin.com/docs/resource/zh-CN/mini-game/develop/api/javascript-api/open-capacity/game-rank/rank-res-item>
8. 小游戏 `tt.getImRankData` — <https://developer.open-douyin.com/docs/resource/zh-CN/mini-game/develop/api/javascript-api/open-capacity/game-rank/getImRankData>
9. 查询授权账号视频列表 `/video/list/` — <https://open.douyin.com/platform/resource/docs/openapi/video-management/douyin/search-video/account-video-list>
10. 《"抖音"用户服务协议》（更新 2026-02-13，生效 2026-02-20）— <https://www.douyin.com/draft/douyin_agreement/douyin_agreement_user.html>
11. 抖音-常见问题（网页帮助中心）— <https://www.douyin.com/help>
12. 官方账号「抖音作者会客厅」的改抖音号教程视频（2021-04-04）— <https://www.douyin.com/video/6947278916893592869>

**抖音自家页面 / 接口（一手实测对象）**

13. 主页规范形态 — `https://www.douyin.com/user/<sec_uid>`；接口 `/aweme/v1/web/user/profile/other/?sec_user_id=…`、`/aweme/v1/web/aweme/post/?sec_user_id=…`、`/aweme/v1/web/aweme/detail/?aweme_id=…`
14. 用户资料（免登录免签名）— `https://www.iesdouyin.com/web/api/v2/user/info/?sec_uid=<sec_uid>`
15. 作品分享页（免登录免签名，移动端 UA）— `https://www.iesdouyin.com/share/video/<aweme_id>/`
16. 主页分享页 — `https://www.iesdouyin.com/share/user/<sec_uid>`
17. 分享短链 — `https://v.douyin.com/<码>/`
18. 按抖音号 — `https://live.douyin.com/<抖音号>`
19. 抖音站内教程视频文字稿（App 内提示语转述）— <https://www.douyin.com/shipin/7256646922918742051>、<https://www.douyin.com/shipin/7317403907074983972>

**旁证**

20. SocialToAI：sec_uid 是什么 — <https://socialtoai.com/zh/can-ai-read/douyin-sec-uid.md>
21. DataXAPI：sec_uid / uid / 抖音号 — <https://dataxapi.com/zh/answers/douyin-sec-uid.md>
22. AnyData：从主页链接拿 sec_uid — <https://getanydata.com/zh/answers/douyin-sec-uid>
23. KOLens：按抖音号或链接查账号 — <https://kolens.ai/zh-CN/answers/how-to-look-up-a-douyin-account>
24. CSDN sayyy：Web 端主页和视频地址 — <https://blog.csdn.net/sayyy/article/details/128165412>
25. 知乎：主页短链样本 `NGbgfya` — <https://zhuanlan.zhihu.com/p/503062665>
26. 掘金：主页短链样本 `iBbqurfA` — <https://juejin.cn/post/7435202831733080079>
27. GitHub lecepin/douyin-downloader（作品短链 `23FsM5g`）— <https://github.com/lecepin/douyin-downloader>
28. GitHub tiam-bloom/DouyinSpider（作品短链与「Eva桑」分享口令）— <https://github.com/tiam-bloom/DouyinSpider>
29. 博客园 Li_Neo（作品短链 `nvLWFMPTSq0`、`Y5eQdvODPfI`）— <https://www.cnblogs.com/LiNeo/p/20098536>
30. LinkDigest：分享文本与短链 — <https://linkdigest.dev/blog/douyin-share-text-is-not-a-link>、<https://linkdigest.dev/blog/douyin-fenxiang-lianjie-tiao-shouye>
31. 店托易：抖音号可改第二次吗（180 天、旧号搜不到）— <https://diantuoyi.com/article/7693.html>
32. 抖媒推：抖音号多久能改一次 — <https://www.3835.com/douyin/25841.html>
33. 创想鸟：不影响历史数据 — <https://www.chuangxiangniao.com/p/220185.html>
34. php中文网：改后旧链接失效（矛盾方）— <https://www.php.cn/faq/1756224.html>
35. 大胡笔记：原 ID 链接会失效（矛盾方）— <http://www.10i.com.cn/zmt/douyin/1440.html>
36. 游龙殿：UID 永远不变、旧号即刻释放 — <https://www.ffbo.cn/news/dyhglzhcfxyldhzbdlbzjzyazzjgbzczjnbjddyhzxzhlzqdzphfsdhz.html>
37. 科讯网：改名后旧作品显示新名 — <http://m.tech-ex.com/yule/yule/2026/1023/128597.html>
38. 笺卷凌烟阁：旧作品显示发布时昵称（矛盾方）— <https://www.520zimeiti.cn/24034.html>
39. NoobClaw：改名频率与缓存 — <https://noobclaw.com/cn/blog/douyin-username-change-frequency-limit-2026>
40. xiaoduoai：30 天口径（矛盾方）— <https://insight.xiaoduoai.com/e-commerce-information/douyin-information/guide-to-changing-your-douyin-id-three-es0rr.html>
41. 子午笔记：一生一次口径（矛盾方）— <https://www.webziv.com/archives/62837.html>
42. zkassing/record-live（`live.douyin.com/<抖音号>` 反查 sec_uid 的思路来源）— <https://github.com/zkassing/record-live>

**内部（父会话提供，未重复验证）**

43. `/tmp/opencode/research/clipdownloader-facts.md`
44. `/tmp/opencode/research/实验方案-抖音改号.md`
45. `/tmp/opencode/research/snapshots/nie11_test.json`

---

### 6. 给 ClipDownloader 的可执行结论（建议，未落地、未改代码）

1. **主键继续用 `sec_uid`，同时把数字 `uid` 和抖音号（`unique_id` 与 `short_id` 两个都存）落库。** uid 是官方定义的全局不变量；抖音号是唯一会变的东西，存下来才能发现变化。
2. **每次拉新比对一次作者字段**：当前 `unique_id` / `nickname` 与库里的不同 → 提示「博主已改抖音号 / 改名」。`unique_id` 为空字符串不算变化。
3. **拉新拿到 `status_code=5` 时的找回顺序**：任取一条已下载作品的 `aweme_id` → `https://www.iesdouyin.com/share/video/<aweme_id>/`（移动端 UA）→ 解析 `_ROUTER_DATA` 里的 `author.sec_uid` → 与旧值不同则迁移主键。这条链今天对 2021–2026 年的作品都通。
4. **作品库不要按作者名归并。** Eva 的例子说明改名是常态，改名后新作品会落到新名字的目录。应按 `sec_uid`（或 uid）归并，作者名只做展示。
5. **不要试图从旧抖音号找回**：旧号搜不到本人，且可能已被别人注册。

---

### 附录 A：可复现命令（均免登录、免签名；2026-12-24 验证）

```bash
MUA='Mozilla/5.0 (iPhone; CPU iPhone OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.5 Mobile/15E148 Safari/604.1'
DUA='Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'

# 1) 分享短链跳到哪（主页短链 → /share/user/<sec_uid>；作品短链 → /share/video/<aweme_id>）
curl -sS -o /dev/null -D - -A "$MUA" 'https://v.douyin.com/<码>/' | grep -i '^location'

# 2) sec_uid → 当前昵称 / 抖音号（无效 sec_uid 返回 status_code=5）
curl -sS -A "$MUA" 'https://www.iesdouyin.com/web/api/v2/user/info/?sec_uid=<sec_uid>' \
  | jq '{status_code, nickname: .user_info.nickname, unique_id: .user_info.unique_id, short_id: .user_info.short_id}'

# 3) aweme_id → 当前作者 sec_uid（取 "author":{…} 里的那一个；文案 @ 了别人时页面会有第二个）
curl -sS -A "$MUA" 'https://www.iesdouyin.com/share/video/<aweme_id>/' | grep -oE 'MS4wLjABAAAA[A-Za-z0-9_-]{20,}' | sort -u

# 4) 抖音号 → sec_uid（仅当该抖音号仍有效；失效时输出为空）
curl -sS -A "$DUA" 'https://live.douyin.com/<抖音号>' | grep -oE 'MS4wLjABAAAA[A-Za-z0-9_-]{20,}' | sort -u

# 5) 把抖音号当主页路径会怎样（显示「用户不存在」；接口 status_code=2 "UserId不合法"）
#    https://www.douyin.com/user/<抖音号>
```

本机 limitations：`/aweme/v1/web/aweme/post/`、`/aweme/v1/web/aweme/detail/` 从主机直连或 headless 均被风控（空体 / 403），需在 App 的真实环境（父会话测试机）观察。

### 附录 B：本次用到的公开样本

| 类型 | 值 | 用途 |
|---|---|---|
| 主页（可渲染） | `MS4wLjABAAAAbxfXvU5w-DufBiDYIdWoTIH_Qrb9S5v0QKhhW7keJ3gVoZN-6_syEhBAabi563yV` | 谦376 / `yunxizimeiti668`；路径 ≠ 抖音号；uid 7615301173351859259 |
| 主页短链 | `NGbgfya`、`h17aA6H`、`iBbqurfA` | 302 目标结构；旧 sec_uid 仍有效 |
| 作品短链 | `23FsM5g`、`iRdgEGme`、`iRBCq7E9`、`iRdt6DAJ`、`nvLWFMPTSq0`、`Y5eQdvODPfI`、`lqyNy30XHIk` | 旧短链仍 302 到同一 `aweme_id` |
| 自然实验 | 作品 `7271869157971397944`（作者 sec_uid `MS4wLjABAAAAkzvqfrPQnKFz8e7K08oi4e_WY28XLuN8a4tUWxGYjmzLvN1S5jLKkU_mNlVZF8iM`） | 2023-11「Eva桑」→ 今天「Eva」，旧作品页显示当前昵称 |
| 已失效 sec_uid | `MS4wLjABAAAAQ001dY-k-DAnnheNEAvZbEhqeFOZN0EW-zhOttgab2yxn6fBYuEZF4nG5u4I2` | `status_code=2 "UserId不合法"`（账号已不存在） |

原始抓取结果与脚本在 `/tmp/opencode/research/_raw/`、`/tmp/opencode/research/cdp_capture.mjs`、`decode_secuid.py`、`pairs_decode.py`、`visible_text.py`。父会话的文件（`id_snapshot.py`、`video_share_probe.py` 等）未改动。

---

## 4. 可选：一次性改号实验方案

> 仅在需要「同一个账号改号前后对照」时才做。一个抖音号 180 天只能改一次，做不做由用户决定；不做也不影响第 0 节其余结论。

### 实验方案全文

> 一个抖音号 180 天只能改一次，这是一次性实验。改号前的状态必须一次抓全。
> 日期：2026-12-24。工具与快照都在 `/tmp/opencode/research/`。

### 一、要回答的问题

| # | 问题 | 怎么判定 |
|---|---|---|
| Q1 | 主页链接里变的是哪一段（sec_uid 本身，还是短链 / 参数） | 对比改前改后的主页链接；短链跳转链里有没有 `sec_uid=`、`uid` |
| Q2 | 数字 `uid` 变不变 | 改号前后用测试机各拉一次作品列表，对比接口返回的 `author.uid` |
| Q3 | 旧主页链接还能不能用 | 测试机按旧 sec_uid 拉列表：`status_code=0` = 活着，`status_code=5` = 死了；另由本人 / 另一个账号在 App 里打开旧链接 |
| Q4 | 旧的主页短链跳到哪 | 快照脚本重新解析短链，看落地地址变不变 |
| Q5 | 作品 ID 变不变、旧作品链接还能不能打开 | 改前抓 3 件作品的 ID，改后逐件复查 |
| Q6 | 作品页上的作者信息是不是实时的 | 改后作品页里的 `unique_id` 是新号还是旧号；多久生效 |
| Q7 | 旧抖音号还能不能搜到人；新抖音号多久能搜到 | 在抖音搜索框搜旧号 / 新号（最好用另一个账号） |
| Q8 | ClipDownloader 自己会表现成什么样（游客态 / 登录态） | 测试机：按旧 sec_uid 拉新；用户手机（登录态）：改前把自己的主页加进「已下载的博主」，改后点拉新 |
| Q9 | 昵称、`short_id`、作品上的评论数 / 点赞数变不变 | 快照逐字段对比 |
| Q10 | 改号后多久稳定（有没有缓存延迟） | 改后 T+0、T+10 分钟、T+1 小时、T+24 小时各复查一次 |

### 二、改之前要抓全的（缺一样就补不回来）

本人提供（复制整段分享文字即可，带中文没关系）：

1. **当前主页的分享链接**：抖音 App → 我 → 分享主页 → 复制链接。
2. **3 件作品的分享链接**：最早的一件、最新的一件、中间随便一件（有图集 / 图文的话挑一件不同类型的）。
3. **当前抖音号、昵称**（资料页上写的）。
4. （可选，登录态用）在 ClipDownloader「主页下载」里粘贴自己的主页链接并解析，让自己出现在「已下载的博主」里。

我这边立刻做：

- `id_snapshot.py save before <上面所有链接>`：解析每条短链的跳转链、记下作品 ID、抓作品页里的作者信息（昵称 / 抖音号 / sec_uid / short_id）和评论数、点赞数。
- 测试机上 `id_listing_probe.py <sec_uid>`：记下接口返回的 `author.uid`、作品条数，作为基线。

### 三、改号

在抖音 App 里改抖音号，**记下改的时间**。

### 四、改之后要查的

本人马上提供：

5. **新的主页分享链接、新抖音号**（复制方式和上面一样）。
6. **旧主页链接**：在抖音 App 里打开，结果是「能打开我的主页 / 提示找不到 / 其它」。如果有另一个账号或无痕浏览器，再用它打开一次。
7. **旧的 3 条作品链接**：逐条打开，看还能不能看。
8. **搜索**：搜旧抖音号、搜新抖音号，分别出什么结果（最好用另一个账号搜）。
9. （可选）在 ClipDownloader 里给自己点一次「拉新」，把界面上显示的结果告诉我。

我这边在每个时间点自动做：

- `id_snapshot.py check before`：用改前的旧链接逐条重新访问，报告哪些还有效、作者字段哪里变了。
- `id_snapshot.py save after_<时间点> <新链接…>` 再 `compare before after_<时间点>`。
- 测试机上 `id_listing_probe.py <旧 sec_uid>`，必要时再跑新 sec_uid。
- 用户手机连着电脑的话，读 ClipDownloader 的日志，看登录态下的原始返回。

时间点：**T+0、T+10 分钟、T+1 小时、T+24 小时**。

### 五、可能出现的结果与对应的结论

| 观察到的结果 | 结论 | ClipDownloader 要怎么做 |
|---|---|---|
| 旧 sec_uid 仍返回作品（`status_code=0`），只是分享出来的短链 / 参数不同 | sec_uid 没变，变的只是短链 | 拉新不受影响；补上「显示抖音号、变化时提示」 |
| 作品页里的 `sec_uid` 变了，旧 sec_uid 返回 `status_code=5`，`uid` 没变 | sec_uid 随改号轮换，`uid` 稳定 | 保存 `uid`；拉新失败时用作品 ID 或 uid 找回新 sec_uid，自动迁移 |
| `sec_uid` 和 `uid` 都变了，只剩作品 ID 没变 | 只能靠作品反查 | 拉新失败时用已下载作品的 ID 反查作者，自动迁移 |
| 旧链接短时间内还有效、之后失效 | 有缓存 / 灰度 | 迁移逻辑要能处理延迟失效，并定期复查 |
| 作品 ID 也变了 | 「作品反查」退路不成立 | 需要另找不变量（本方案兜不住，届时单独评估） |

### 六、注意事项

- 改号 180 天内改不回去，旧抖音号之后可能被别人注册。
- 只读公开页面和测试机自己的数据，不动用户手机上的任何设置。
- 测试机（`.124`）上为了调研装了带临时日志的构建，并加了一个假号样本；调研结束后换回正式版并清掉样本。
- 实验期间测试机不要装别的构建，临时日志要留着。

### 七、工具

- `/tmp/opencode/research/id_snapshot.py`：`save <标签> <链接…>` / `check <标签>` / `compare <改前> <改后>`。快照在 `snapshots/`。
- `/tmp/opencode/test124/id_listing_probe.py <sec_uid> [备注]`：测试机上按 sec_uid 拉一次作品列表，打印接口第 1 页的原文开头。
- 基线（测试机，游客态）：人存在 → HTTP 200 `status_code=0`；人不存在 → HTTP 200 `status_code=5`、`aweme_list=null`、界面「拉新失败」。

---

## 5. 一次性改号实验：同一个账号改号前后的直接对照（2026-12-24）

用户把自己的抖音号从 `dy6waq2pw5bb` 改成 `kuaikuailelellll`（约 22:05），我在改号前后各抓了一次完整状态。这是第 0 节结论里原来唯一缺少的「同账号前后对照」。

### 5.1 对照结果

| 项 | 改号前 | 改号后（T+0，22:09） | T+4 分钟（22:13） |
|---|---|---|---|
| 抖音号 `unique_id` | `dy6waq2pw5bb` | `kuaikuailelellll` | 同左 |
| `sec_uid` | `MS4wLjABAAAAvGkunPW6k3FBGdnGlBUlPWaUdWhAC8UDgjwyJKrcD2I` | **相同**（按新抖音号反查到的也是它） | 相同 |
| 数字 `uid`（登录态作品列表接口） | `100510012107` | **相同** | — |
| `short_id` | `3802751539` | **相同** | 相同 |
| 昵称 | 樂 | 樂 | 樂 |
| 作品 `aweme_id` | `7722840391766029242` | **相同**，作品页可访问 | 相同 |
| 作品页上显示的作者抖音号 | `dy6waq2pw5bb` | **已是 `kuaikuailelellll`**（实时更新，没有延迟） | 同左 |
| 作品互动数（评论 / 点赞 / 分享 / 收藏） | 0 / 1 / 0 / 1 | **相同** | 相同 |
| 按旧抖音号反查 `live.douyin.com/dy6waq2pw5bb` | 能查到 sec_uid | **查不到了**（页面里 0 个 sec_uid） | 查不到 |
| 按旧 sec_uid 查 `user/info` | — | `status_code=0`，返回新抖音号 | 同左 |
| ClipDownloader 拉新（149 设备，登录态，存的是旧 sec_uid） | 「新增 1 个 · 已完成」 | **「樂：已是最新，没有新作品」**，照常工作 | — |

### 5.2 结论

1. **改抖音号不改 `sec_uid`、`uid`、作品 ID。** 第 0 节第 1、3 条从「证据指向」升级为「同账号实测」。用户看到的「主页链接变了」是分享短链 / 追踪参数变了，不是路径里的 sec_uid。
2. **作品页上的作者信息是实时的**：改号后 5 分钟内，同一件作品页上的抖音号已经是新号；抖音号的变化没有缓存延迟（昵称的实时性见第 3 节的 Eva 案例）。
3. **旧抖音号立刻失效**，不能再用来反查。
4. **ClipDownloader 对改抖音号完全无感**：拉新照常返回作品列表，界面显示「已是最新」。App 当前不显示抖音号，所以用户也无从得知博主改过号。
5. **附带事实**：作品列表接口（`/aweme/v1/web/aweme/post/`）返回的作者对象里 `unique_id`、`short_id` 在**登录态下也是空的**，只给 `uid`、`sec_uid`、`nickname`。要拿抖音号只能走 `user/info` 或作品分享页。
6. **附带事实（游客态）**：未登录时，这个账号的作品列表接口返回 `status_code=0` 但 `aweme_list` 为空、带「看更多最新作品」登录提示；同一接口对不存在的 sec_uid 返回 `status_code=5`。也就是「人存在但游客看不到列表」和「人不存在」是两种不同的返回。

### 5.3 改号前的完整档案

- 主页（`user/info`，26 个字段）：抖音号 `dy6waq2pw5bb`、昵称「樂」、作品 1、关注 100、粉丝 20、获赞 8、默认头像、无签名。
- 作品页：作品对象 26 个字段（作品 ID、发布时间 2026-12-24 20:04:59、文案为空、时长 18.5 秒、统计……）；作者对象 19 个字段（昵称、抖音号、short_id、sec_uid、签名、作品数、关注数、粉丝数、头像……），不含数字 `uid`。
- App 侧（149 设备）：博主记录以 sec_uid 为主键；`work_ids.json` 把作品目录标识映射到 `7722840391766029242`；作品目录里有视频、封面和评论文件（0 条评论）。

### 5.4 还在观察的

按 10 分钟、1 小时、24 小时三个时间点复查「旧 sec_uid 是否仍有效、作品页抖音号、互动数」（脚本 `recheck.py`，结果追加在 `/tmp/opencode/research/snapshots/recheck_log.txt`）。

| 时间点 | sec_uid | 旧 sec_uid 查资料 | 旧抖音号反查 | 作品页 | 作品页抖音号 / short_id / 互动数 | App 拉新（149，登录态，旧 sec_uid） |
|---|---|---|---|---|---|---|
| T+0（22:09） | 不变 | `status_code=0` | 查不到 | 可访问，ID 不变 | 新号 / 不变 / 不变 | 「已是最新，没有新作品」 |
| T+4 分钟（22:13） | 不变 | `status_code=0` | 查不到 | 同上 | 同上 | — |
| T+10 分钟（22:21） | 不变 | `status_code=0` | 查不到 | 同上 | 同上 | 「已是最新」，接口返回 uid `100510012107`、sec_uid 同改前 |
| T+1 小时（23:11） | 不变 | `status_code=0` | 查不到 | 同上 | 同上 | 「已是最新」（23:16） |
| T+24 小时（12-25 22:12） | 不变 | `status_code=0` | 查不到 | 可访问，ID 不变 | 新号 / 不变 / **评论 1、点赞 2**（各多 1） | 没做成：149 上的 App 已被卸载 |

**结论（24 小时观察完毕）**：没有任何「过一阵才失效」的情况。旧 sec_uid 从 T+0 到 T+24 小时一直有效；作品 ID 不变、作品页一直可访问；作品页上的抖音号从 T+0 起就是新号；`short_id` 不变。唯一变化的是互动数——24 小时里这件作品多了 1 条评论、1 个赞，属于正常新增，不是丢失或清零，也说明互动数挂在作品上、和博主改号无关。

T+24 小时的 App 侧拉新没有做成：做实验用的 149 设备上的 ClipDownloader 已被卸载（系统里查不到包、无崩溃记录、设备未重启），我没有擅自重装。App 侧在 T+0、T+10 分钟、T+1 小时三次都是「已是最新」，且它与主机侧查的是同一个接口按同一个 sec_uid 的返回，主机侧 T+24 小时仍为 `status_code=0`。

用户在抖音 App 里手动确认的（2026-12-24 约 22:20）：

- **搜旧抖音号 `dy6waq2pw5bb`：搜不到了。** 与主机侧「旧抖音号已无法反查」一致。
- **搜新抖音号 `kuaikuailelellll`：能正常搜到**，进入主页后作品可正常观看。
- 主页长链 `https://www.douyin.com/user/MS4wLjABAAAAvGkunPW6k3FBGdnGlBUlPWaUdWhAC8UDgjwyJKrcD2I` 改号前后相同（路径是 sec_uid）；用户看到「变了」的是 App 里每次复制新生成的 `v.douyin.com` 短链及其追踪参数。
