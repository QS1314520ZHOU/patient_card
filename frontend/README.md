# PatientCardFrontend（遗留独立入口）

现行部署页面是随后端 JAR 发布的静态页（`backend/src/main/resources/static/`，
`/index.html` 患者卡片与 AI 交班、`/overview.html` 科室概览）。本 Angular 项目
是遗留的独立开发入口，不随 JAR 部署，功能与口径以静态页为准；保留它是为了
独立调试患者卡片接口。

接口走同源相对路径（`environment.apiUrl` 为空）。开发服务器通过
`src/proxy.conf.json` 把 `/api` 代理到本地后端（默认 `http://localhost:18088`，
按现场端口修改该文件）。

## Development server

Run `ng serve` for a dev server. Navigate to `http://localhost:4200/`. The app will automatically reload if you change any of the source files.

## Build

Run `ng build` to build the project. The build artifacts will be stored in the `dist/` directory.

## Running unit tests

Run `ng test` to execute the unit tests via [Karma](https://karma-runner.github.io).
