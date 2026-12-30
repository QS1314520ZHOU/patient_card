export const environment = {
  production: false,
  // 同源相对路径：开发时由 src/proxy.conf.json 把 /api 代理到本地后端，
  // 部署时与后端同源，不写死主机和端口。
  apiUrl: '',
  // 生产上线后建议填写父系统 origin，例如 ['http://192.168.0.10']。
  allowedMessageOrigins: [] as string[]
};
