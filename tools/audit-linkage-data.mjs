// Frozen public roster, compact daily returns in the OS temp directory. No account data.
import {createHash} from 'node:crypto';
import {mkdir, readFile, writeFile, rename} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

export const root = fileURLToPath(new URL('../', import.meta.url));
export const begin = '20250725', end = '20261030';
export const roster = JSON.parse(await readFile(join(root, 'research/linkage-roster-2026-11-30.json'), 'utf8'));
const cacheDir = join(tmpdir(), 'zeshijian-audit-v1-' + begin + '-' + end);
const dateFormat = /^\d{4}-\d{2}-\d{2}$/;
const all = ['zs_000300', ...roster.industries.flatMap(([, , codes]) => codes.map(code => 'cn_' + code)).sort()];
await mkdir(cacheDir, {recursive:true});

function clean(row) {
  const days = {}, seen = new Set();
  if (row.status !== 0) return days;
  if (!Array.isArray(row.hq)) throw Error('Missing historical bars');
  for (const bar of row.hq) {
    const [date, o, c, d, percentage, l, h, v] = bar;
    if (!dateFormat.test(date) || date.replaceAll('-', '') < begin || date.replaceAll('-', '') > end) continue;
    if (seen.has(date)) { delete days[date]; continue; }
    seen.add(date);
    const [open, close, delta, low, high, volume] = [o,c,d,l,h,v].map(Number);
    const pct = Number(String(percentage).replace(/%$/, ''));
    if (!/^[+-]?\d+(?:\.\d+)?%$/.test(percentage) || ![open,close,delta,low,high,volume,pct].every(Number.isFinite) ||
      !(volume > 0 && low > 0 && low <= Math.min(open,close) && high >= Math.max(open,close) && close-delta > 0)) continue;
    if (Math.abs(delta*100/(close-delta)-pct) <= 0.0051) days[date] = pct;
  }
  return days;
}

export async function query(codes, since=begin, through=end, parse=clean) {
  const url='https://q.stock.sohu.com/hisHq?code='+codes.join(',')+'&start='+since+'&end='+through+'&stat=0&order=A&rt=json';
  let error;
  const routes=[url,url+'&period=d',url.replace(since,since.slice(0,6)+'01'),url.replace('&stat=0&order=A','&order=A&stat=0')];
  if (codes.length===1) routes.push(url.replace(since,since.slice(0,4)+'0101'),url);
  for (const [attempt,route] of routes.entries()) {
    try {
      if (attempt) await new Promise(done=>setTimeout(done,150*attempt));
      const response=await fetch(route,{signal:AbortSignal.timeout(18000)});
      if (!response.ok) throw Error('HTTP '+response.status);
      const body=await response.json();
      if (codes.length===1 && body && !Array.isArray(body) && Object.keys(body).length===0) return [[codes[0],{}]];
      if (!Array.isArray(body)) throw Error('Malformed batch');
      const found = new Map();
      for (const row of body) {
        if (!codes.includes(row.code) || found.has(row.code) || ![0,1,2].includes(row.status)) throw Error('Unexpected series');
        found.set(row.code,parse(row));
      }
      if (found.size===codes.length) return [...found];
      if (found.size > 0) return [...found, ...await query(codes.filter(code=>!found.has(code)),since,through,parse)];
      if (codes.length===1 && body.length===0) return [[codes[0],{}]];
      throw Error('Empty batch');
    } catch (e) { error=e; }
  }
  if(codes.length===1) throw Error(codes[0]+' '+error);
  const half=Math.ceil(codes.length/2);
  return [...await query(codes.slice(0,half),since,through,parse),...await query(codes.slice(half),since,through,parse)];
}

export async function history() {
  const groups = [];
  for (let i=0;i<all.length;i+=32) groups.push(all.slice(i,i+32));
  let next=0, completed=0;
  const attempts=new Map();
  const data = new Map();
  await Promise.all(Array.from({length:6},async()=>{
    while(next<groups.length) {
      const codes=groups[next++];
      const file=join(cacheDir,createHash('sha256').update(codes.join(',')).digest('hex')+'.json');
      let entries;
      try { entries=JSON.parse(await readFile(file,'utf8')); } catch { /* incomplete cache */ }
      if (!Array.isArray(entries) || entries.length!==codes.length || !codes.every(code=>entries.some(e=>e[0]===code && e[1]))) {
        try { entries=await query(codes); }
        catch(error) {
          const count=(attempts.get(codes[0])||0)+1;
          if(count>=4) throw error;
          attempts.set(codes[0],count);
          groups.push(codes);
          continue;
        }
        await writeFile(file+'.'+process.pid,JSON.stringify(entries));
        await rename(file+'.'+process.pid,file);
      }
      for(const [code,days] of entries) data.set(code,days);
      if (++completed%35===0 || completed===groups.length) console.log('行情批次 '+completed+'/'+groups.length);
    }
  }));
  const market=data.get('zs_000300');
  if (!Object.hasOwn(market??{},'2026-10-30') || Object.keys(market).length<300) throw Error('沪深300历史覆盖不足或结束日未核实');
  return data;
}

if (process.argv[1] && fileURLToPath(import.meta.url)===process.argv[1]) await history();
