export const environment = {
  production: true,
  // 同源相对路径（遗留独立入口，正式页面为后端静态页）。
  apiUrl: '',
  // 留空兼容当前部署；明确父系统域名后应配置为白名单。
  allowedMessageOrigins: [] as string[]
};
