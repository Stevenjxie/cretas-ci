# Element Plus 到 Nuxt UI 4 迁移

在 `web-admin` 中运行。默认只读模式扫描 `src` 下的 Vue SFC。写入需要明确给出 `src/views` 下的文件名单。

```text
node scripts/codemod/element-to-nuxt/index.mjs --dry-run --report <out>/dry-run.json
node scripts/codemod/element-to-nuxt/index.mjs --dry-run --element-only --source-root <baseline>/web-admin --report <out>/dry-run.json
node scripts/codemod/element-to-nuxt/index.mjs --list scripts/codemod/element-to-nuxt/pilot.json --report <out>/pilot.json
node --test scripts/codemod/element-to-nuxt/*.test.mjs
npx vitest run src/components/compat/compat.spec.ts src/components/compat/compat-r2.spec.ts
```

模板使用 Vue SFC AST，脚本使用 compiler-sfc 导出的 Babel parser，按位置编辑。转换会先检查二次运行是否会改变源码，再写入指定页面和中文词表。单文件报告列出组件出现位置和无法安全转换的原因。表格、表单等父子组件遇到未覆盖用法时整组保留，仍可转换组内独立按钮及文案。

- 标签覆盖率以基线模板 AST 中的 Element 开始标签实例数为分母，每个组件实例计一次。
- 文件覆盖率的分母是基线模板含 Element 标签或脚本直接导入 Element Plus 的 Vue SFC。转换输出的模板 AST 无 el- 标签且两个脚本块无 Element Plus 导入（含类型导入），才计入 fullyConvertedFiles。统计保留每个文件的转换前后快照。
- 文案数分别统计去重词表 key、已提取文案位置，以及自动判定不了语义的中文候选。可判定为比较值、查找键、业务字段值或接口 payload 的位置单列 retainedBusinessLiterals，源码保持原样。

中文试点提供 `const { t } = useT()`。基础 PR 合并后，把导入换为 `import { useI18n as useT } from 'vue-i18n'`，中文词表交由基础设施加载。

## 本地画面对比

先分别启动基线和本分支的 Vite，依赖各自安装。传入本地两个不同的端口、外部证据目录和本机 `.env.test` 路径。脚本使用一个 headed Chromium、两个本地 origin 和普通网页登录。页面路由在发送前拦截所有非 GET，登录 POST 限定 LSMDEMO 账号和登录入口。遥测、指定列表摘要和批量附件计数的 LSMDEMO POST 在浏览器内由固定 fixture 响应；比较 JSON 按路由和基线/候选标记 mock 路径。截图与报告不包含登录页面、认证数据或请求体。

```text
node scripts/codemod/element-to-nuxt/visual.mjs http://127.0.0.1:5187 http://127.0.0.1:5198 <out>/shots <private-env-file>
```

画面统一为 1440×1000。每像素任一 RGB 通道差值超过 24 计为变化，超过 12% 的页面列入人工复核。业务数据缺失、路由重定向、接口错误及拦截事件均保留在报告。操作证据限定清单里的打开弹窗或空表单校验。
