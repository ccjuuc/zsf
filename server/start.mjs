import { createServer } from 'node:https';
import { once } from 'node:events';
import { X509Certificate, randomBytes } from 'node:crypto';
import { networkInterfaces } from 'node:os';
import { join, resolve } from 'node:path';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { createReviewHandler } from './review.mjs';

const state = process.env.TRADE_STATE_DIR;
if (!state) throw Error('请从项目根目录的 启动交易分析.cmd 启动。');
const historyDirectory = process.env.TRADE_HISTORY_DIR || fileURLToPath(new URL('../成交记录/', import.meta.url));
await mkdir(historyDirectory, {recursive:true});
const tokenFile = join(state,'pair-token');
try { await writeFile(tokenFile,randomBytes(32).toString('base64url'),{flag:'wx', mode:0o600}); }
catch (err) { if (err.code !== 'EEXIST') throw err; }
const token = (await readFile(tokenFile,'utf8')).trim();
if (!/^[a-zA-Z0-9_-]{43}$/.test(token)) throw Error('本机配对凭据损坏，请移走配对目录后重新启动。');
const pfx = await readFile(join(state,'server.pfx'));
const fingerprint = new X509Certificate(await readFile(join(state,'server.cer'))).fingerprint256.replaceAll(':','');
const pairs = Object.entries(networkInterfaces()).flatMap(([name,ips]) => (ips||[])
  .filter(x => x.family === 'IPv4' && !x.internal && /^(10\.|192\.168\.|172\.(1[6-9]|2\d|3[01])\.)/.test(x.address))
  .map(x => ({name, ip:x.address})));
const forced = process.env.TRADE_HOST;
const options = forced ? pairs.filter(x=>x.ip===forced) : pairs;
if (forced === '127.0.0.1') options.push({ip:forced, name:'本机测试'});
if (!options.length) throw Error('未找到可用的局域网地址，请连接与手机相同的 Wi-Fi 后重试。');
const port = Number(process.env.TRADE_PORT || 8765);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw Error('端口无效。');
const handler = createReviewHandler({apiKey:process.env.OPENAI_API_KEY?.trim(), token, historyDirectory,
  model:process.env.OPENAI_MODEL || 'gpt-5.4-mini'});
async function bind(server, ip) {
  // Prefer repeatable ports so today's pairing can still work after a restart.
  const candidates = process.env.TRADE_PORT ? [port] : [port, port + 1, port + 2, 0];
  for (const candidate of candidates) {
    const ready = once(server, 'listening');
    server.listen(candidate, ip);
    try {
      await ready;
      return server.address().port;
    } catch (err) {
      if (process.env.TRADE_PORT || candidate === 0 || !['EADDRINUSE','EACCES'].includes(err.code)) throw err;
    }
  }
}

const opened = await Promise.all(options.map(async ({ip,name}) => {
  const server = createServer({pfx,passphrase:'',minVersion:'TLSv1.2',requestTimeout:20000,headersTimeout:10000}, handler);
  try {
    const actualPort = await bind(server, ip);
    const url = 'https://' + ip + ':' + actualPort;
    const pairing = 'tradecheck1:' + Buffer.from(JSON.stringify({url,token,fingerprint})).toString('base64url');
    console.log('\n择时笺 · 电脑配对\n' + name + '  ' + url + '\n配对码（仅发给你自己的手机）\n' + pairing);
    console.log('每次使用时请保持本窗口打开。成交记录目录：' + resolve(historyDirectory));
    return true;
  } catch (error) {
    console.error('无法在 ' + ip + ' 启动分析服务：' + (error.code || '网络错误'));
    return false;
  }
}));
if (!opened.includes(true)) process.exitCode = 1;
