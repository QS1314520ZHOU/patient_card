# 患者卡片与 ICU 交班系统

## 项目简介

本项目为院内 SmartCare 患者卡片与重症科室工作台。系统以在科患者为中心，将患者基本信息、评估与风险、床旁数据和交班相关信息组织成患者卡片；另提供科室概览大屏、统计下钻、本班变化、组别配置和 AI 交班草稿。现行页面是随后端 JAR 发布的静态页（`backend/src/main/resources/static/`）；`frontend/` 的 Angular 项目是遗留独立开发入口，不随 JAR 部署，功能以静态页为准。

系统处理临床患者数据，生产部署须使用院内批准的网络、账号和测试流程。AI 交班功能默认关闭；生成内容仅供医护核对，不是正式病历或诊疗决策。

## 功能模块

### 患者卡片

- 按科室读取在科患者及床位信息，展示患者身份、诊断、评估与近期记录。
- 汇总跌倒、压疮、营养、VTE、管路等风险提示，以及设备、出入量等支持数据。
- 通过宿主页面桥接消息取得科室与患者上下文；页面提供患者卡片和导航脚本。

### 科室概览与大交班大屏

- `/overview.html` 展示床位网格、科室 KPI、医疗组、今日交班重点和床位速览。
- 支持交班排序、医生/护理/综合视图、快速筛选、事件窗口切换、自动刷新、全屏和打印导出。
- KPI 和变化条目可下钻查看命中口径；提供本班变化、危急值与待办等信息。
- 组别映射与大屏主题配置由后端接口保存。

### AI 交班（ISBAR）与趋势

- `/index.html` 中的交班界面读取病程和相关结构化来源，生成 ISBAR 草稿，并展示来源与数据提醒。
- 可查看近期指标/用药趋势，并调整图表选择。
- 后端通过院内模型及向量接口生成摘要；功能默认关闭，配置和联调要求见 [`docs/AI交班部署说明.md`](docs/AI交班部署说明.md)。
- 草稿必须由医护结合原始记录复核，不自动写入正式病历。

## 技术结构

| 层 | 技术 | 目录 |
| --- | --- | --- |
| 后端/API | Java 15、Spring Boot 2.5.6、Spring Web、Spring Data MongoDB、JDBC | `backend/` |
| 数据库 | MongoDB（SmartCare 主库及可选 DataCenter 第二库，`mongo.center.database` 留空停用）、MySQL（VTE 模块） | 外部配置 |
| 遗留前端入口 | Angular 13、TypeScript、RxJS（独立开发用，非现行部署） | `frontend/` |
| 随 JAR 发布的页面 | HTML、CSS、原生 JavaScript | `backend/src/main/resources/static/` |
| 验证 | Spring Boot 测试、浏览器回归脚本 | `backend/src/test/` |

## 主要目录

```text
backend/
  src/main/java/.../controller/   患者、概览、配置等 HTTP 接口
  src/main/java/.../service/      患者卡片、风险、概览等业务逻辑
  src/main/java/.../handover/     AI 交班、来源整理、趋势与院内接口
  src/main/resources/static/      随后端发布的页面、脚本和样式
  src/main/resources/application.yml 默认业务配置
  src/test/                       后端及浏览器回归验证
frontend/
  src/app/                        Angular 患者卡片应用
  package.json                    前端依赖与命令
docs/
  AI交班部署说明.md               AI 交班模型、接口及部署配置
  科室概览-postMessage对接文档-v3.md  大屏宿主消息对接
README-改造说明.md                现有功能与改造记录
```

## 启动与构建

### 后端

需要 JDK 15 兼容环境和 Maven。数据库连接等部署信息不应写进代码，按项目部署约定放在 JAR 同级的 `config/application.yml`。仓库内 `backend/src/main/resources/application.yml` 提供业务默认值；生产值以部署配置为准。

```powershell
cd backend
mvn spring-boot:run
```

构建可执行 JAR：

```powershell
cd backend
mvn package
```

实际端口和集合名称由外部配置决定。静态资源由 Spring Boot 一并提供；集成部署时从后端服务访问 `/index.html` 或 `/overview.html`。

### Angular 前端（遗留独立入口）

现行部署只用 JAR 内静态页。Angular 仅保留作独立开发参考，接口走同源相对路径，开发时由 `frontend/src/proxy.conf.json` 把 `/api` 代理到本地后端（默认 `localhost:18088`，按现场端口修改）。

```powershell
cd frontend
npm install
npm start
```

构建：

```powershell
npm run build
```

## 配置要点

- MongoDB 主库连接和 `patient`、`score`、`deviceBind`、`bedside` 等集合映射由外部配置提供。
- `mongo.center.database` 为可选 DataCenter 第二库（隔离/抢救医嘱、检验等）；留空停用，未配置时相关信息按不可用处理，SmartCare 主库功能不受影响。
- `vte`、风险阈值、设备识别、交班时段、概览刷新和快照有效期等默认项位于 `backend/src/main/resources/application.yml`。
- AI 交班需要单独配置开关、病程接口、院内模型及向量接口；默认 `handover.enabled: false`。
- 不要将生产密码、患者数据或真实服务令牌提交到版本库。

## 主要页面和 API

- `/index.html`：患者卡片及 AI 交班入口。
- `/overview.html`：科室概览大屏。
- `/api/v1/icu-overview`：科室概览相关接口（具体路径以 `OverviewController` 的映射为准）。
- `/api/handover`：AI 交班快照、生成与趋势接口。
- `/api` 下另有患者卡片和组别配置接口；接口细节以 `backend/src/main/java` 控制器映射及 `README-改造说明.md` 为准。

## 集成与安全边界

- 概览页面可通过 `postMessage` 与宿主交换科室上下文（宿主下发的 account/token 当前实现不读取、不校验，见对接文档），参见 [`docs/科室概览-postMessage对接文档-v3.md`](docs/科室概览-postMessage对接文档-v3.md)。
- 演示/效果图数据（`overview-demo.js`、`docs/` 下效果图）均为合成数据，不含真实患者信息，不得当作临床数据使用。
- 跨域策略由后端配置控制；交班接口包含同源校验和并发限制。
- 页面上下文参数不是独立的身份认证机制。部署方应通过院内网络隔离、宿主认证和服务访问控制保护系统。
- 患者姓名等敏感信息在界面明文展示属于现场业务需求，部署时必须严格限制访问范围。
- 概览中的统计依赖院内数据字段和配置口径；上线前应使用院内测试数据核对字段、时间、单位和统计结果。

## 项目文档

- [`README-改造说明.md`](README-改造说明.md)：功能与改造记录。
- [`docs/AI交班部署说明.md`](docs/AI交班部署说明.md)：AI 交班接入和配置。
- [`docs/科室概览-postMessage对接文档-v3.md`](docs/科室概览-postMessage对接文档-v3.md)：宿主页面消息对接。
