import { createReadStream } from 'node:fs';
import { stat } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import path from 'node:path';

const [directory, sha] = process.argv.slice(2);
if (!directory || !/^[a-f0-9]{40}$/.test(sha)) throw new Error('Stage dist and SHA are required');
const root = path.resolve(directory);
const index = path.join(root, 'index.html');
if (!(await stat(index)).size) throw new Error('Stage Web index is empty');
const mime = {
  '.html': 'text/html; charset=utf-8', '.mjs': 'application/javascript', '.js': 'application/javascript',
  '.css': 'text/css', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png',
  '.jpg': 'image/jpeg', '.webp': 'image/webp', '.ico': 'image/x-icon', '.woff2': 'font/woff2',
  '.woff': 'font/woff', '.ttf': 'font/ttf', '.wasm': 'application/wasm',
};
// Same split as web-admin/vite.config.ts. Dynamic KPI endpoints stay on Java.
const pythonMobile = /^\/api\/mobile\/[A-Za-z0-9_-]+\/smart-bi\/(analysis\/(finance|sales|kitchen-cost|department|region|inventory|procurement)|mapping-review)(\/|$)/;

function respond(response, status, body) {
  response.writeHead(status, { 'content-type': 'application/json', 'cache-control': 'no-store' });
  response.end(JSON.stringify(body));
}

function proxy(incoming, outgoing, pathname, url) {
  const pythonPrefix = pathname.startsWith('/smartbi-api/');
  const port = pythonPrefix || pythonMobile.test(pathname) ? 18083 : 11010;
  const headers = { ...incoming.headers, host: `127.0.0.1:${port}` };
  delete headers.connection;
  const upstream = request({
    hostname: '127.0.0.1', port, path: pythonPrefix ? url.slice('/smartbi-api'.length) : url,
    method: incoming.method, headers,
  }, response => {
    outgoing.writeHead(response.statusCode, response.headers);
    response.pipe(outgoing);
    response.on('error', error => outgoing.destroy(error));
  });
  upstream.on('error', error => {
    if (outgoing.headersSent) outgoing.destroy(error);
    else respond(outgoing, 502, { error: 'Local stage upstream unavailable' });
  });
  outgoing.on('close', () => upstream.destroy());
  incoming.pipe(upstream);
}

async function serve(incoming, outgoing) {
  const url = new URL(incoming.url, 'http://127.0.0.1:13010');
  if (url.origin !== 'http://127.0.0.1:13010') return respond(outgoing, 400, { error: 'Invalid URL' });
  if (url.pathname === '/_stage/health') return respond(outgoing, 200, { status: 'up', sha });
  if (url.pathname.startsWith('/api/') || url.pathname.startsWith('/smartbi-api/')) {
    return proxy(incoming, outgoing, url.pathname, url.pathname + url.search);
  }
  if (!['GET', 'HEAD'].includes(incoming.method)) return respond(outgoing, 405, { error: 'Method not allowed' });
  const relative = decodeURIComponent(url.pathname).replace(/^\/+/, '');
  const file = path.resolve(root, relative);
  if (file !== root && !file.startsWith(root + path.sep)) return respond(outgoing, 404, { error: 'Not found' });
  const entry = (await stat(file).catch(() => null))?.isFile() ? file : index;
  if (entry === index && path.extname(relative)) return respond(outgoing, 404, { error: 'Not found' });
  outgoing.writeHead(200, {
    'content-type': mime[path.extname(entry)] || 'application/octet-stream', 'cache-control': 'no-store',
  });
  if (incoming.method === 'HEAD') return outgoing.end();
  const stream = createReadStream(entry);
  stream.on('error', error => outgoing.destroy(error));
  stream.pipe(outgoing);
}

createServer((incoming, outgoing) => {
  serve(incoming, outgoing).catch(error => {
    if (outgoing.headersSent) outgoing.destroy(error);
    else respond(outgoing, error instanceof URIError ? 400 : 500, { error: 'Stage Web request failed' });
  });
}).listen(13010, '127.0.0.1');
