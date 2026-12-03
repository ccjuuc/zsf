// Node 20+, JDK 17+, and an org.json-compatible JVM jar. Example:
// node tools/update-linkage.mjs --json-jar /path/to/android-json.jar
import { spawnSync } from 'node:child_process';
import { readFile, writeFile, rename, mkdir, mkdtemp, rm, stat } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs } from 'node:util';
import { archiveSnapshot } from './linkage-archive.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const { values } = parseArgs({ options: {
  month: { type: 'string' }, 'json-jar': { type: 'string' },
  output: { type: 'string' }, cache: { type: 'string' }, 'fetch-only': { type: 'boolean' }
} });
const chinaDate = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date());
const month = values.month ?? chinaDate.slice(0, 7);
if (!/^\d{4}-(0[1-9]|1[0-2])$/.test(month) || month !== chinaDate.slice(0, 7)) {
  throw Error('当前行业归属仅适用于本月快照，历史回测需要当时保存的行业名册。');
}
const cutoffDate = new Date(Date.parse(month + '-01T00:00:00Z') - 86400000);
const cutoff = cutoffDate.toISOString().slice(0, 10);
const start = new Date(cutoffDate.getTime() - 116 * 86400000).toISOString().slice(0, 10);
const destination = resolve(values.output ?? join(root, 'app/src/main/assets/linkage/monthly.json'));
const cache = resolve(values.cache ?? join(tmpdir(), 'zeshijian-linkage-' + month));
await mkdir(cache, { recursive: true });
const retryFile = join(cache, 'retry.txt');
let retryAfter = 0;
try { retryAfter = Number(await readFile(retryFile, 'utf8')) || 0; } catch {}

const sleep = ms => new Promise(done => setTimeout(done, ms));
async function getJson(url, alternates = []) {
  let last;
  for (let attempt = 0; attempt < 4; attempt++) {
    try {
      const routes = [url, ...alternates];
      const response = await fetch(routes[attempt % routes.length], { signal: AbortSignal.timeout(25000) });
      if (!response.ok) throw Error('HTTP ' + response.status);
      return await response.json();
    } catch (error) {
      last = error;
      if (attempt < 3) await sleep(700 * 2 ** attempt);
    }
  }
  throw last;
}
const f10 = 'https://datacenter-web.eastmoney.com/api/data/v1/get?' + new URLSearchParams({
  reportName: 'RPT_F10_CORETHEME_BOARDTYPE', columns: 'SECUCODE,SECURITY_CODE,SECURITY_NAME_ABBR,NEW_BOARD_CODE,BOARD_NAME,BOARD_TYPE,BOARD_LEVEL',
  sortColumns: 'SECURITY_CODE', sortTypes: '1', pageSize: '1000', filter: '(BOARD_TYPE="行业")(BOARD_LEVEL="3")'
});
function isA(code, secu) {
  return (/^6\d{5}$/.test(code) && secu === code + '.SH') ||
    (/^(00|30)\d{4}$/.test(code) && secu === code + '.SZ') ||
    (/^([48]\d{5}|920\d{3})$/.test(code) && secu === code + '.BJ');
}
async function getMembers() {
  const first = (await getJson(f10 + '&pageNumber=1')).result;
  if (!(first?.pages >= 1 && first.pages <= 40 && first.count >= 1000)) throw Error('行业名册缺失');
  const members = new Map(), conflicts = new Set();
  let total = 0;
  for (let pg = 1; pg <= first.pages; pg++) {
    const result = pg === 1 ? first : (await getJson(f10 + '&pageNumber=' + pg)).result;
    if (result?.pages !== first.pages || result.count !== first.count ||
        result.data.length !== Math.min(1000, first.count - total)) throw Error('分页期间名册变化，请重试');
    total += result.data.length;
    for (const row of result.data) {
      const { SECURITY_CODE: code, SECUCODE: secu, SECURITY_NAME_ABBR: name, NEW_BOARD_CODE: sector, BOARD_NAME: sectorName } = row;
      if (!isA(code, secu) || !name || !sectorName || !/^BK\d{4,6}$/.test(sector) || row.BOARD_TYPE !== '行业' || String(row.BOARD_LEVEL) !== '3') continue;
      const previous = members.get(code);
      if (previous && (previous.sector !== sector || previous.sectorName !== sectorName)) conflicts.add(code);
      members.set(code, { code, name, sector, sectorName });
    }
  }
  for (const id of conflicts) members.delete(id);
  if (total !== first.count || members.size < first.count*0.8 || members.size < 3000) throw Error('名册数量不足');
  return [...members.values()].sort((a, b) => a.code.localeCompare(b.code));
}
const source = (codes) => 'https://q.stock.sohu.com/hisHq?code=' + codes.join(',') +
  '&start=' + start.replaceAll('-', '') + '&end=' + cutoff.replaceAll('-', '') + '&stat=0&order=A&rt=json';
let observedAtMs = 0;
// Store the transport rows locally. Seed and Android both feed identical validation and
// calculation in MonthlyLinkageMath, including reference-price and trading-volume checks.
async function batch(codes) {
  const path = join(cache, codes[0] + '-' + codes.at(-1) + '.json');
  let data;
  try {
    if (!retryAfter || (await stat(path)).mtimeMs >= retryAfter) data = JSON.parse(await readFile(path, 'utf8'));
  } catch {}
  const known = (rows) => Array.isArray(rows) && new Set(rows.map(row => row.code)).size === rows.length &&
    rows.every(row => codes.includes(row.code) && [0, 1, 2].includes(row.status));
  const matches = (rows) => known(rows) && rows.length === codes.length;
  if (!matches(data)) {
    const url = source(codes);
    try {
      data = await getJson(url, [url + '&period=d', url.replace('&stat=0&order=A&rt=json', '&order=A&stat=0&rt=json')]);
    } catch (error) {
      if (codes.length === 1) throw error;
      data = null;
    }
    // A new listing can have no observations in this window. Sohu omits it
    // from a batch, or returns {} for a single request.
    if (known(data) && data.length > 0 && !matches(data)) {
      const seen = new Set(data.map(row => row.code));
      const missing = codes.filter(code => !seen.has(code));
      data.push(...await batch(missing));
    } else if (codes.length === 1 && data && !Array.isArray(data) && !Object.keys(data).length) {
      data = [{ code: codes[0], status: 1, hq: [] }];
    } else if (!matches(data)) {
      if (codes.length === 1) throw Error('历史行情缺失 ' + codes[0]);
      const mid = Math.ceil(codes.length / 2);
      data = [...await batch(codes.slice(0, mid)), ...await batch(codes.slice(mid))];
    }
    await writeFile(path, JSON.stringify(data));
  }
  const received = Math.ceil((await stat(path)).mtimeMs);
  observedAtMs = Math.max(observedAtMs, received);
  return data;
}
const rosterPath = join(cache, 'roster.json');
let roster;
try { roster = JSON.parse(await readFile(rosterPath, 'utf8')); } catch {}
if (!roster || !roster.date?.startsWith(month + '-') || !Array.isArray(roster.members) || roster.members.length < 1000) {
  roster = { date: chinaDate, members: await getMembers() };
  await writeFile(rosterPath, JSON.stringify(roster));
}
const byCode = new Map(roster.members.map(item => [item.code, item]));
observedAtMs = Math.max(observedAtMs, Math.ceil((await stat(rosterPath)).mtimeMs));
const batches = [];
for (let offset = 0; offset < roster.members.length; offset += 50) {
  batches.push(roster.members.slice(offset, offset + 50).map(row => 'cn_' + row.code));
}
const index = (await batch(['zs_000300']))[0];
const weekdayCutoff = new Date(cutoffDate);
while ([0, 6].includes(weekdayCutoff.getUTCDay())) weekdayCutoff.setUTCDate(weekdayCutoff.getUTCDate() - 1);
const expected = weekdayCutoff.toISOString().slice(0, 10);
// Refresh a possibly incomplete cache. The shared Java validator independently
// determines whether the final missing weekday was a published exchange closure.
let indexCheck = index;
if (!index.hq?.some(row => row[0] === expected)) {
  const recent = source(['zs_000300']).replace('start=' + start.replaceAll('-', ''), 'start=' + cutoff.slice(0, 7).replace('-', '') + '01');
  const evidence = await getJson(recent, [recent + '&period=d']);
  indexCheck = Array.isArray(evidence) ? evidence.find(row => row.code === 'zs_000300' && row.status === 0) : null;
  if (!indexCheck?.hq?.length) throw Error('缺少月末沪深300行情，请稍后重试。');
  const byDate = new Map(index.hq.map(row => [row[0], row]));
  for (const row of indexCheck.hq) byDate.set(row[0], row);
  index.hq = [...byDate.values()];
}
let next = 0, done = 0;
await Promise.all(Array.from({ length: 4 }, async () => {
  while (next < batches.length) {
    const codes = batches[next++];
    for (const row of await batch(codes)) byCode.get(row.code.slice(3)).quote = row;
    if (++done % 20 === 0 || done === batches.length) console.log('已取得行情批次 ' + done + '/' + batches.length);
  }
}));
const input = join(cache, 'input.json');
await writeFile(input, JSON.stringify({ month, cutoff, membershipDate: roster.date, observedAtMs, index, members: roster.members }));
if (!values['fetch-only']) {
  const jar = values['json-jar'] ?? process.env.LINKAGE_JSON_JAR;
  if (!jar || !(await stat(jar)).isFile()) throw Error('请通过 --json-jar 指定 org.json JVM jar。行情已缓存。');
  const classes = await mkdtemp(join(tmpdir(), 'linkage-cli-'));
  const javaBin = name => process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', name) : name;
  const tempFile = join(dirname(destination), '.monthly-' + process.pid + '.tmp');
  try {
    await mkdir(dirname(destination), { recursive: true });
    const run = (name, args) => {
      const proc = spawnSync(javaBin(name), args, { stdio: 'inherit' });
      if (proc.error) throw proc.error;
      if (proc.status !== 0) throw Error(name + ' failed: ' + proc.status);
    };
    run('javac', ['-encoding', 'UTF-8', '-cp', jar, '-d', classes,
      join(root, 'app/src/main/java/cn/jiaoyijiancha/app/MonthlyLinkageMath.java'),
      join(root, 'app/src/main/java/cn/jiaoyijiancha/app/MonthlyLinkageDownload.java'), join(root, 'tools/LinkageSeed.java')]);
    try {
      run('java', ['-Xmx1g', '-cp', classes + (process.platform === 'win32' ? ';' : ':') + jar,
        'cn.jiaoyijiancha.app.LinkageSeed', input, tempFile]);
    } catch (error) {
      // In particular, a slow source may have omitted prior month's final session.
      // Retry with new quotes while preserving the last published snapshot.
      await writeFile(retryFile, String(Date.now()));
      throw error;
    }
    if (destination === resolve(root, 'app/src/main/assets/linkage/monthly.json')) {
      const publicationMonth = new Intl.DateTimeFormat('en-CA', {timeZone:'Asia/Shanghai',year:'numeric',month:'2-digit',day:'2-digit'}).format(new Date()).slice(0,7);
      if (publicationMonth !== month) throw Error('生成期间月份已切换，请重新生成。');
      await archiveSnapshot(tempFile, join(root, 'research/monthly-archive'));
    }
    await rename(tempFile, destination);
    console.log('已生成 ' + destination);
  } finally {
    await rm(classes, { recursive: true, force: true });
    await rm(tempFile, { force: true });
  }
}
