import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// Always build an archived tree. No supplied dist, host or external proxy.
export async function previewWeb(mutate) {
  mkdirSync('tmp', { recursive: true });
  const dir = mkdtempSync('tmp/click-web-');
  const root = resolve(dir, 'web-admin');
  const { STAGE_SMOKE_PASSWORD, ...env } = process.env;
  const run = (cmd, args, options) => execFileSync(cmd, args, { env, stdio: 'inherit', ...options });
  run('git', ['archive', '-o', dir + '/source.tar', 'HEAD', 'web-admin']);
  run('tar', ['-xf', dir + '/source.tar', '-C', dir]);
  if (mutate) {
    const fix = '5fc6860668';
    const patch = run('git', ['diff', fix + '^', fix, '--',
      'web-admin/src/components/compat/CompatDialog.vue', 'web-admin/src/components/compat/CompatDrawer.vue',
      'web-admin/src/components/compat/legacyOverlay.ts', 'web-admin/src/styles/cs-theme/overlays.css'],
    { stdio: 'pipe' });
    if (!patch.length) throw Error('Missing B849 patch');
    run('git', ['apply', '--reverse', '--directory=' + dir, '-'], { input: patch, stdio: ['pipe', 'inherit', 'inherit'] });
  }
  console.log('scratch', dir, 'reverseB849', mutate);
  const npm = args => process.platform === 'win32'
    ? run('cmd.exe', ['/d', '/c', 'npm.cmd', ...args], { cwd: root })
    : run('npm', args, { cwd: root });
  npm(['ci', '--prefer-offline', '--no-audit', '--no-fund']);
  npm(['run', 'build']);
  const { preview } = await import(pathToFileURL(resolve(root, 'node_modules/vite/dist/node/index.js')));
  return preview({ configFile: false, root, preview: {
    host: '127.0.0.1', port: 13051, strictPort: true, cors: false,
    proxy: { '/api/': 'http://127.0.0.1:11010', '/smartbi-api/': 'http://127.0.0.1:13010' },
  } });
}
