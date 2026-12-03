// Reproduce the November 27 comparison from frozen observations. Use --fetch to query the source.
import {readFile, writeFile, mkdir, rename} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {fileURLToPath} from 'node:url';

const root = fileURLToPath(new URL('../', import.meta.url));
const event = '2026-11-27';
const output = join(root, 'research/rebound-flow-' + event + '.json');
const cache = join(tmpdir(), 'zeshijian-sector-flows-' + event);
const params = '&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61,f62,f63&ut=b2884a393a59ad64002292a3e90d46a5';
const closeEnough = (a,b) => Math.abs(a-b) <= Math.max(2, Math.max(Math.abs(a),Math.abs(b))*0.000005);

async function query(url) {
  const headers = new URL(url).hostname.endsWith('eastmoney.com') ? {'User-Agent':'Mozilla/5.0',Referer:'https://data.eastmoney.com/'} : {};
  const response = await fetch(url,{headers,signal:AbortSignal.timeout(9000)});
  if (!response.ok) throw Error('HTTP ' + response.status);
  return response.json();
}
function observation(data, id, name, days) {
  if (data?.code !== id || data.name !== name || !Array.isArray(data.klines)) throw Error('行业不匹配');
  const bars = new Map();
  for (const line of data.klines) {
    const [day,...fields] = line.split(',');
    if (!days.includes(day)) continue;
    if (fields.length !== 12 || bars.has(day) || fields.some(x=>!x.trim() || !Number.isFinite(Number(x)))) throw Error('日线数据不完整');
    bars.set(day,fields.map(Number));
  }
  if (bars.size !== days.length) throw Error('缺少对应交易日');
  const prices = days.map(day=>bars.get(day)[10]);
  if (!prices.every(p=>p>0)) throw Error('指数收盘价无效');
  for (let i=1;i<days.length;i++) {
    const pct = 100 * (prices[i]/prices[i-1] - 1);
    if (Math.abs(pct-bars.get(days[i])[11]) > 0.04) throw Error('收盘点位与涨跌幅不符');
  }
  const [main,,,large,xlarge,share] = bars.get(event);
  if (!closeEnough(main,large+xlarge) || Math.abs(share)>100 || main*share<0) throw Error('净额字段或方向不一致');
  return {id,name,baseClose:prices[0],formationClose:prices.at(-2),eventClose:prices.at(-1),
    mainNetYuan:main,largeNetYuan:large,extraLargeNetYuan:xlarge,mainNetPct:share};
}
async function capture() {
  const roster = JSON.parse(await readFile(join(root,'research/linkage-roster-2026-11-30.json'),'utf8'));
  // The SSE 2026 holiday notice lists no weekday closures during this fixed case period.
  const days=[];
  for(let ms=Date.parse('2026-10-29T00:00:00Z');ms<=Date.parse(event+'T00:00:00Z');ms+=86400000) {
    const d=new Date(ms);
    if (d.getUTCDay()>0 && d.getUTCDay()<6) days.push(d.toISOString().slice(0,10));
  }
  if (new Set(days).size!==22 || days[0]!=='2026-10-29' || days.at(-2)!=='2026-11-26' || days.at(-1)!==event) throw Error('锚点日期不符');
  await mkdir(cache,{recursive:true});
  const sectors=[], missing=[];
  let next=0;
  await Promise.all(Array.from({length:6}, async()=>{
    while (next<roster.industries.length) {
      const [id,name] = roster.industries[next++];
      const path=join(cache,id+'.json');
      let saved;
      try {saved=JSON.parse(await readFile(path,'utf8'));} catch {}
      let reason='';
      for (let attempt=0;attempt<3;attempt++) {
        try {
          const data = saved || (await query('https://push2his.eastmoney.com/api/qt/stock/fflow/daykline/get?lmt='+
            (attempt===0?'40':attempt===1?'80':'120')+'&klt=101&secid=90.'+id+params)).data;
          const row=observation(data,id,name,days);
          if (!saved) await writeFile(path,JSON.stringify(data));
          sectors.push(row); reason=''; break;
        } catch (error) {saved=null; reason=error.message;}
      }
      if (reason) missing.push({id,name,reason});
    }
  }));
  if (sectors.length < 0.85 * roster.industries.length) throw Error('资金序列覆盖不足：'+sectors.length);
  return {event,membershipDate:roster.membershipDate,universe:roster.industries.length,
    dates:days,sectors:sectors.sort((a,b)=>a.id.localeCompare(b.id)),missing:missing.sort((a,b)=>a.id.localeCompare(b.id))};
}
const data = process.argv.includes('--fetch') ? await capture() : JSON.parse(await readFile(output,'utf8'));
const ranked = data.sectors.map(x=>({...x,prior:100*(x.formationClose/x.baseClose-1),
  day:100*(x.eventClose/x.formationClose-1)})).sort((a,b)=>a.prior-b.prior||a.id.localeCompare(b.id));
const size=Math.floor(ranked.length/5);
function summary(rows) {
  const shares=rows.map(x=>x.mainNetPct).sort((a,b)=>a-b);
  const n=rows.length, sum=key=>rows.reduce((total,x)=>total+x[key],0);
  return {count:n,meanPriorPct:sum('prior')/n,meanEventPct:sum('day')/n,totalMainNetYuan:sum('mainNetYuan'),
    positiveNetCount:rows.filter(x=>x.mainNetYuan>0).length,medianMainNetPct:(shares[(n-1)>>1]+shares[n>>1])/2};
}
data.groups={bottom:summary(ranked.slice(0,size)),top:summary(ranked.slice(-size))};
if (process.argv.includes('--fetch')) {
  const path=output+'.'+process.pid+'.tmp';
  await writeFile(path,JSON.stringify(data)+'\n');
  await rename(path,output);
}
console.log(JSON.stringify({coverage:[ranked.length,data.universe],groups:data.groups},null,2));
