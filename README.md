# AI 防诈骗卫士 (Anti-Fraud Guardian)

一款基于人工智能的实时防诈骗监控应用，通过多模态数据融合（屏幕文本提取 + 本地语音识别）实现诈骗行为的实时检测与预警。

## 核心功能特性

### 1. 多模态数据融合

**屏幕文本监控**
- 无障碍服务实时监听屏幕内容变化
- 支持全局窗口遍历，捕获所有可见文本（不限当前App）
- 监听两种核心事件：
  - `TYPE_WINDOW_CONTENT_CHANGED`：App内滑动/内容变化
  - `TYPE_WINDOW_STATE_CHANGED`：App切换/弹窗出现
- 500ms防抖机制，防止事件风暴
- 最短文本长度过滤（≥5字符）

**本地离线语音识别**
- 实时语音转文字（Voice-to-Text）
- VAD（Voice Activity Detection）静音检测
- 智能断句（基于标点符号）
- 内存保护：最大句子长度限制200字符
- Android 14+ 前台服务适配

### 2. 智能风险检测

**高危词库监控**
应用内置多维度高危词库，覆盖典型诈骗场景：
- 基础金钱动作：转账、打款、汇款、保证金、手续费、解冻费、工本费
- 诱导行为：共享屏幕、录屏、投屏、资产清查、笔录、安全账户、指定账户
- 敏感身份信息：验证码、校验码、动态码、身份证号、手持身份证、银行卡号
- 刷单返利诈骗：刷单、兼职、佣金、返利、日结、任务包、垫付、代付
- 公检法诈骗：逮捕令、通缉令、洗钱、涉案、刑事、侦查、公安局、检察院
- 金融理财诈骗：理财、内幕、漏洞、带路、高收益、虚拟币、USDT、贷款、征信、黑名单

**上下文智能提取**
- 当检测到敏感词时，自动提取周围5000字上下文
- 多敏感词场景下，确保覆盖所有风险点
- 无敏感词时，发送最多5000字有效内容
- 显著降低服务器处理负担，提高判断效率

### 3. 物理阻断弹窗

**高危预警拦截**
- 屏幕覆盖率80%，强制用户注意
- 多层级窗口保证显示优先级
- 屏幕常亮（FLAG_KEEP_SCREEN_ON）
- 长按3秒 + 进度条动画关闭（防止误触）

### 4. 截图分析能力

**自动化截图取证**
- 检测到高危词时自动截图
- Android 11+ 无障碍服务原生截图API
- 硬件Buffer安全转换与内存管理

**手动扫描按钮**
- 可拖动悬浮扫描按钮
- 一键截图当前屏幕
- 发送至服务器进行视觉专家分析

### 5. 数据安全保护

**本地脱敏处理**
- 手机号中间4位脱敏（138****1234）
- 银行卡号中间部分脱敏（1234****5678）
- 指纹哈希去重（SHA-256）

## 技术架构

### 核心模块

```
├── coordinator/
│   ├── ContextCoordinator.kt      # 中央协调器（核心）
│   └── AlertWindowManager.kt       # 弹窗管理器
├── service/
│   ├── AntiFraudAccessibilityService.kt  # 无障碍服务
│   └── AntiFraudForegroundService.kt     # 前台服务
├── stt/
│   ├── LocalSttManager.kt          # 本地语音识别
│   └── ILocalSttManager.kt         # 接口定义
├── utils/
│   ├── FloatingScanButton.kt       # 悬浮扫描按钮
│   ├── ScreenshotUtils.kt          # 截图工具
│   └── ActivityTracker.kt          # Activity跟踪器
└── network/
    └── RetrofitClient.kt           # 网络客户端
```

### 架构设计原则

**内存安全**
- LruCache指纹去重（容量100，过期5分钟）
- 句子长度限制（≤200字符）
- 传感器节点及时回收（recycle）

**并发安全**
- Mutex互斥锁保护共享状态
- StateFlow/SharedFlow响应式状态
- 原子操作（AtomicBoolean/AtomicLong）

**异常隔离**
- SupervisorJob子协程异常不扩散
- 所有操作包裹try-catch
- 单点崩溃不影响整体系统

**Android 14+ 适配**
- FOREGROUND_SERVICE_DATA_SYNC
- FOREGROUND_SERVICE_MICROPHONE
- 存储权限分区（READ_MEDIA_IMAGES）

### 技术栈

| 层级 | 技术 |
|------|------|
| 语言 | Kotlin |
| 异步 | Kotlin Coroutines + Flow |
| 网络 | Retrofit2 + OkHttp3 |
| UI | Material Design 3 + ViewBinding |
| 架构 | MVVM + Repository |
| 编译 | Gradle (Kotlin DSL) |

## 权限说明

| 权限 | 用途 |
|------|------|
| ACCESSIBILITY | 屏幕内容监控与截图 |
| SYSTEM_ALERT_WINDOW | 悬浮窗与弹窗显示 |
| RECORD_AUDIO | 本地语音识别 |
| FOREGROUND_SERVICE | 后台运行保活 |
| FOREGROUND_SERVICE_MICROPHONE | 语音识别前台服务 |
| FOREGROUND_SERVICE_DATA_SYNC | 数据同步前台服务 |
| INTERNET | 服务器通信 |
| WRITE/READ_EXTERNAL_STORAGE | 截图保存 |
| MANAGE_EXTERNAL_STORAGE | Android 11+ 存储访问 |

## 服务器接口

应用通过 `config.json` 动态配置服务器地址：

```json
{
  "server": {
    "host": "http://175.24.206.117",
    "port": 8000
  },
  "endpoints": {
    "analyze": "/api/analyze",
    "health": "/api/health"
  }
}
```

**API接口：**

1. **文本分析** `POST /api/analyze`
   - 请求：设备ID、权限列表、上下文消息、用户画像
   - 响应：风险等级、分析结果、风险类型

2. **图像分析** `POST /api/analyze_image`
   - 请求：截图文件、用户画像
   - 响应：是否真实、风险等级、原因说明

3. **健康检查** `GET /api/health`
   - 响应：服务器状态

## 使用指南

### 首次使用

1. **安装应用**
   - 授予应用所有请求权限
   - 依次开启：无障碍服务、悬浮窗权限、录音权限、存储权限

2. **配置用户画像**
   - 在主界面选择您的身份：学生/职场人/老人/其他
   - 帮助服务器更准确地判断诈骗风险

3. **开启语音监控（可选）**
   - 语音开关默认关闭
   - 开启后自动进行本地语音识别

### 日常使用

**自动监控模式**
- 应用在后台持续运行
- 检测到高危词时自动分析并弹窗预警
- 无需任何操作，被动保护

**手动扫描模式**
- 点击悬浮扫描按钮
- 立即截图并发送分析
- 适合可疑内容快速验证

### 弹窗操作

- **强制预警**：检测到高危诈骗内容时自动弹出
- **关闭方式**：长按关闭按钮3秒（进度条走完）
- **锁屏唤醒**：弹窗会自动唤醒屏幕

## 应用场景

1. **电信诈骗防护**：假冒客服、熟人借钱、公检法威胁
2. **网络诈骗防护**：刷单返利、虚假投资、钓鱼网站
3. **金融诈骗防护**：虚假贷款、征信修复、冒名开户
4. **隐私保护**：自动屏蔽敏感信息，防止泄露

## 开发说明

### 编译构建

```bash
./gradlew assembleDebug   # Debug构建
./gradlew assembleRelease  # Release构建
```

### 项目结构

```
app/
├── src/main/
│   ├── java/com/example/fanzha/
│   │   ├── coordinator/    # 业务协调层
│   │   ├── service/        # Android服务
│   │   ├── stt/            # 语音识别
│   │   ├── utils/          # 工具类
│   │   ├── network/        # 网络层
│   │   ├── ui/             # UI主题
│   │   └── MainActivity.kt # 主入口
│   ├── res/                # 资源文件
│   ├── assets/            # 配置文件
│   └── AndroidManifest.xml # 清单文件
└── build.gradle.kts       # 构建配置
```

### 关键配置

- **无障碍服务配置**：`res/xml/accessibility_service_config.xml`
- **服务器配置**：`assets/config.json`
- **网络配置**：`res/xml/network_security_config.xml`

## 版本信息

- **应用名称**：AI 防诈骗卫士
- **版本号**：1.0.0
- **最低支持**：Android 8.0 (API 26)
- **推荐版本**：Android 14+ (API 34)

## 免责声明

本应用仅为辅助工具，不能替代用户自身的判断能力。如遇可疑情况，请及时与家人朋友沟通或拨打反诈热线96110进行咨询。
