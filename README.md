# AstralService

🌍
*[简体中文](README.md)*

基于`Java:8`和`SpringBoot:2.7.18`的 [Astral3D](https://github.com/mlt131220/Astral3D) 项目后端代码.

![Static Badge](https://img.shields.io/badge/Java-8-green)
![Static Badge](https://img.shields.io/badge/SpringBoot-2.7.18-8732D7)
![Static Badge](https://img.shields.io/badge/license-MIT-blue)

## 快速开始
```shell
   git clone https://github.com/yx8663/astral-service.git
```
### 配置
* 数据库使用 MySQL，表结构数据文件位于： `static/sql/astral_3d.sql`；
* 配置文件路径： `astral-web/src/main/resources/application-dev.yml`;
* 修改配置文件下 `spring.datasource` 项为自己的数据库连接；
* 修改配置文件下 `astral.uploadType` 项为自己使用的文件存储方式：`本地-local 又拍云-upyun`；
* 修改配置文件下 `astral.uploadDir` 项为自己使用的文件存储方式对应的存储目录：
    * `本地-local`存储推荐修改为此项目下的`static`文件夹；
    * `又拍云-upyun`存储按需配置存储路径；
* 如果使用`又拍云-upyun`存储，还需修改配置文件下 `upyun`项配置：
    * `bucket` 为对应存储桶名；
    * `operator` 为在又拍云为该桶配置的操作员账号；
    * `password` 为对应操作员密码；
    * `domain` 为该存储使用的加速域名（为保证又拍云信息不在前端泄露，故不使用在`HTTP Header`/`HTTP Body`签名认证的方式鉴权，而是配置对应存储的加速域名，将前端请求重定向来通过该加速域名获取资源）；
* 修改配置文件下 `dev` 项配置：
    * `currentAbPath` 为本项目绝对路径地址；
    * `cadDwgConverterAbPath` 为本地CAD Dwg转换器执行程序文件夹绝对路径，转换程序使用 libreDWG(已包含在项目static/lib/libredwg文件夹)；
    * `temporaryFolder` 为临时文件夹地址，推荐配置为本项目地址下的`static/tmp`文件夹；

### AI 助手配置

在当前启用的 Spring 配置文件中修改 `astral.ai`。项目在 [application-dev.yml](astral-web/src/main/resources/application-dev.yml) 中预留了下表的环境变量。使用默认 OpenAI 配置时，只需向后端进程注入 `ASTRAL_AI_API_KEY`，并确保现有 `spring.redis` 连接可读写。

#### 模型与输入方式

| 字段 | 环境变量 | 默认值与用途 |
| --- | --- | --- |
| `provider` | `ASTRAL_AI_PROVIDER` | 服务标识，默认 `openai`。内置 `openai` 和 `deepseek` 两组默认值。使用其他名称时须填写 `base-url` 和 `model`。 |
| `chat-mode` | `ASTRAL_AI_CHAT_MODE` | 调用协议，可选 `responses` 或 `chat_completions`。留空时 `openai` 使用前者，其他服务使用后者。 |
| `base-url` | `ASTRAL_AI_BASE_URL` | 服务基址。`openai` 默认 `https://api.openai.com/v1`，`deepseek` 默认 `https://api.deepseek.com`。保留服务要求的版本前缀，后端会按协议追加 `/responses` 或 `/chat/completions`。 |
| `model` | `ASTRAL_AI_MODEL` | 上游模型 ID。`openai` 默认 `gpt-4.1`，`deepseek` 默认 `deepseek-flash`。所选模型需支持流式输出和工具调用。 |
| `api-key` | `ASTRAL_AI_API_KEY` | 默认为空，发起对话时必填。只传密钥本身，后端会添加 `Bearer` 前缀。请通过部署环境注入，避免写入前端或提交到仓库。 |
| `visual-mode` | `ASTRAL_AI_VISUAL_MODE` | `input_image` 接收 PNG、JPEG 和视口截图，`disabled` 关闭图片输入。图片宽、高均不得超过 4096 像素。 |
| `file-mode` | `ASTRAL_AI_FILE_MODE` | `input_file` 以文件形式发送 PDF、TXT、Markdown、JSON。`text_inline` 将 UTF-8 文本内容并入消息，不支持 PDF。`disabled` 关闭文件输入。 |

`visual-mode` 和 `file-mode` 留空时，`responses` 默认分别启用 `input_image` 和 `input_file`，`chat_completions` 默认都为 `disabled`。请按实际模型能力开启。编辑器通过 `GET /api/ai/capabilities` 读取后端声明的输入方式和限制。

例如，通过通用 Chat Completions 接口接入 DeepSeek 时，可在启动后端的 PowerShell 终端设置以下变量。密钥由运行环境单独提供。

```powershell
$env:ASTRAL_AI_PROVIDER = 'openai-compatible'
$env:ASTRAL_AI_CHAT_MODE = 'chat_completions'
$env:ASTRAL_AI_BASE_URL = 'https://api.deepseek.com'
$env:ASTRAL_AI_MODEL = 'deepseek-flash'
```

#### 附件、检索与会话限制

以下字段可按需添加到同一个 `astral.ai` 节点。省略时使用后端默认值。

| 字段 | 默认值 | 用途 |
| --- | --- | --- |
| `visual-max-count` | `4` | 每条消息最多携带的图片数，视口截图占一个名额。 |
| `visual-max-bytes` | `5242880` | 单张图片大小上限，单位为字节，默认 5 MiB。 |
| `file-max-count` | `4` | 每条消息最多携带的普通文件数，与图片分开计数。 |
| `file-max-bytes` | `5242880` | 单个普通文件大小上限，单位为字节，默认 5 MiB。 |
| `candidate-limit` | `8` | 工具简表中优先排列的检索候选数上限。后端会接着列出常用和剩余工具并去重。此值不限制模型可查询的工具范围。 |
| `summary-limit` | `3` | 每轮提供给模型的检索摘要数上限。设为 `0` 可关闭摘要。 |
| `session-capacity` | `256` | 单个后端进程可保留的会话数上限。达到上限后，新会话请求返回 HTTP 429。 |
| `session-ttl-minutes` | `30` | 会话空闲有效期，单位为分钟。过期后无法续接该会话的待回传工具批次。 |

附件数量和大小在对应输入方式开启时须为正整数。大小按 Base64 编码前的字节数计算。

Redis 按前端上报的 `aiArtifactVersion` 分开保存各版工具清单和检索资料。缺少对应版本时，前端会自动上传，无需手动配置版本号。会话上下文保存在后端进程内，多实例部署时请将同一会话的请求路由到同一实例。

每条用户消息首次请求模型时，后端只发送当前版本各工具的 ID 和简述，以及一个内部查询函数 `getToolSchemas`。模型可以一次请求多个 ID。后端在同一条对话流中加载对应的完整参数定义，后续可追加。查询会增加一次模型请求，浏览器只处理实际编辑器调用，无需新增配置或接口。

## 运行

### 方式一
> IDEA中直接运行@SpringBootApplication注解的类的main方法： <br />
> `astral-web/src/main/java/com.astral.web/AstralWebApplication/AstralWebApplication`

### 方式二
> cmd中执行命令 `mvn spring-boot:run`

### 方式三(打包)
> cmd中执行命令：
>   * 生成jar包: mvn clean package
>   * 进入生成的jar包目录：cd astral-web/target
>   * 运行项目：java -jar astral-web-exec.jar

## Star History
[![Star History Chart](https://api.star-history.com/svg?repos=yx8663/astral-service&type=Date)](https://star-history.com/#yx8663/astral-service&Date)