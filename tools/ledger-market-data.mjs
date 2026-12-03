// Build a private traded-symbol panel and leave-one-out public industry comparisons.
// node tools/ledger-market-data.mjs <local flows.json> <private output directory>
import {readFile, readdir, mkdir, writeFile, rename} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {gzipSync, gunzipSync} from 'node:zlib';
import {join, resolve} from 'node:path';
import {tmpdir} from 'node:os';
import {fileURLToPath} from 'node:url';

const start='20240101', end='20261130';
const root=fileURLToPath(new URL('../',import.meta.url));
const cache=join(tmpdir(),'zeshijian-public-ledger-panel-v1');
const codeRE=/^(60|68|00|30|92|43|83|87)\d{4}$/;
const barspec=['pct','open','close','low','high','amountWan','turnoverPct','volumeHands','referencePrevClose'];

export function peer(panel,code,date) {
  const stock=panel.stocks[code], industry=panel.sectors[stock?.sector];
  const row=industry?.days[date], stockBar=stock?.bars?.[date];
  if(!row || !stockBar || row[1]-1<3 || row[1]*3<2*industry.size) return null;
  const n=row[1]-1;
  return {ret:(row[0]-stockBar[0])/n,breadth:100*(row[2]-(stockBar[0]>0?1:0))/n,n,name:industry.name};
}
function parseRow(source) {
  const bars={}, duplicates=new Set();
  if(source.status!==0) return bars;
  for(const r of source.hq||[]) {
    const [d,open,close,delta,pct,low,high,vol,amount,turn]=r;
    if(!/^\d{4}-\d\d-\d\d$/.test(d) || d.replaceAll('-','')<start || d.replaceAll('-','')>end)continue;
    if(Object.hasOwn(bars,d)||duplicates.has(d)) {duplicates.add(d);delete bars[d];continue;}
    const [o,c,ch,l,h,v]=[open,close,delta,low,high,vol].map(Number);
    const rPct=parseFloat(pct), prev=Math.round((c-ch)*10000)/10000, amt=Number(amount), tr=parseFloat(turn);
    if(!String(pct).endsWith('%') || ![o,c,ch,l,h,v,rPct].every(Number.isFinite) || !(v>0&&prev>0&&l>0&&l<=Math.min(o,c)&&h>=Math.max(o,c)) || Math.abs(ch*100/prev-rPct)>0.0051)continue;
    bars[d]=[rPct,o,c,l,h,amt>0?amt:null,tr>=0&&String(turn).endsWith('%')?tr:null,v,prev];
  }
  return bars;
}
async function getRows(codes,from,to) {
  const base='https://q.stock.sohu.com/hisHq?code='+codes.join(',')+'&start='+from+'&end='+to;
  const variations=['&stat=0&order=A&rt=json','&stat=0&order=A&rt=json&period=d','&order=A&stat=0&rt=json','&stat=0&order=D&rt=json'];
  let why='';
  for(const suffix of variations) {
    try {
      const resp=await fetch(base+suffix,{signal:AbortSignal.timeout(10000)});
      if(!resp.ok)throw Error('HTTP '+resp.status);
      const body=await resp.json();
      if(codes.length===1 && ((Array.isArray(body)&&body.length===0)||body && typeof body==='object'&&Object.keys(body).length===0))return [[codes[0],{}]];
      if(!Array.isArray(body))throw Error('unexpected response');
      const got=new Map();
      for(const r of body)if(codes.includes(r.code)&&!got.has(r.code)&&[0,1,2].includes(r.status))got.set(r.code,parseRow(r));
      if(!got.size)throw Error('no verified symbols');
      const missing=codes.filter(c=>!got.has(c));
      return [...got,...(missing.length?await getRows(missing,from,to):[])];
    } catch(e){why=e.message;}
  }
  if(codes.length===1) {
    try { return [[codes[0],await eastRows(codes[0],from,to)]]; }
    catch(e) { throw Error('no public history for '+codes[0]+' '+why+' '+e.message); }
  }
  const alt=[];
  for(let i=0;i<codes.length;i+=3) {
    const subset=codes.slice(i,i+3);
    const got=await Promise.allSettled(subset.map(async id=>[id,await eastRows(id,from,to)]));
    for(const r of got)if(r.status==='fulfilled')alt.push(r.value);
  }
  if(alt.length===codes.length)return alt;
  if(alt.length)return [...alt,...await getRows(codes.filter(c=>!alt.some(e=>e[0]===c)),from,to)];
  const m=Math.ceil(codes.length/2);
  return [...await getRows(codes.slice(0,m),from,to),...await getRows(codes.slice(m),from,to)];
}
async function eastRows(id,from,to) {
  const c=id.substring(3), sh=id.startsWith('zs_')?!c.startsWith('399'):c.startsWith('6');
  const url='https://push2his.eastmoney.com/api/qt/stock/kline/get?secid='+(sh?'1.':'0.')+c+
    '&klt=101&beg='+from+'&end='+to+'&fields1=f1,f2,f3,f4,f5,f6&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61&fqt=0';
  const resp=await fetch(url,{signal:AbortSignal.timeout(10000)});
  if(!resp.ok)throw Error('Eastmoney HTTP '+resp.status);
  const body=await resp.json(), data=body.data;
  if(body.rc!==0 || !data || data.code!==c || !Array.isArray(data.klines))throw Error('missing Eastmoney kline');
  const hq=data.klines.map(line=>{
    const [date,o,close,high,low,volume,yuan,,r,change,turn]=line.split(',');
    return [date,o,close,change,r+'%',low,high,volume,Number(yuan)/10000,turn+'%'];
  });
  return parseRow({status:0,hq});
}
async function fetchBatch(codes,from,to,full,errors) {
  const file=join(cache,createHash('sha256').update(JSON.stringify([codes,from,to,full])).digest('hex')+'.json.gz');
  try{return JSON.parse(gunzipSync(await readFile(file)).toString());}catch{}
  let records;
  try {records=await getRows(codes,from,to);}
  catch(e) {
    if(codes.length>1) {
      const m=Math.ceil(codes.length/2);
      return [...await fetchBatch(codes.slice(0,m),from,to,full,errors),...await fetchBatch(codes.slice(m),from,to,full,errors)];
    }
    errors.push(codes[0]);return [[codes[0],{}]];
  }
  if(!full)for(const pair of records)for(const day in pair[1])pair[1][day]=pair[1][day][0];
  await writeFile(file+'.'+process.pid,gzipSync(Buffer.from(JSON.stringify(records)),{level:1}));
  await rename(file+'.'+process.pid,file);
  return records;
}
async function oldReturns(prefix,scope,onValue) {
  const folder=join(tmpdir(),prefix);
  let files;try{files=await readdir(folder);}catch{return new Set();}
  const read=new Set();
  for(const file of files.filter(f=>scope==='middle'?/^[0-9a-f]{64}\.json$/.test(f):/^sohu-[0-9a-f]{64}\.json$/.test(f))) {
    const items=JSON.parse(await readFile(join(folder,file),'utf8'));
    for(const [key,days] of items) {
      if(!days || !Object.keys(days).length || read.has(key))continue;
      read.add(key);
      for(const [d,raw] of Object.entries(days)) {
        if(scope==='middle' && (d<'2025-07-25'||d>'2026-10-30') || scope==='late' && d<='2026-10-30')continue;
        const r=scope==='middle'?raw:raw[0];
        if(Number.isFinite(r))onValue(key,d,r);
      }
    }
  }
  return read;
}
async function run(input,out) {
  await mkdir(cache,{recursive:true});await mkdir(out,{recursive:true});
  const fills=JSON.parse(await readFile(input,'utf8'));
  const held=new Set(fills.map(f=>f.stockCode).filter(c=>codeRE.test(c)));
  const roster=JSON.parse(await readFile(join(root,'research/linkage-roster-2026-11-30.json'),'utf8'));
  const indexes=['000300','000001','399006'];
  const stocks={},sectors={},mapping=new Map(),errors=[];
  const endDate=end.slice(0,4)+'-'+end.slice(4,6)+'-'+end.slice(6);
  const latestSectorMembers=new Set();
  for(const [id,name,all] of roster.industries) {
    const eligible=all.filter(c=>/^(60|68|00|30)\d{4}$/.test(c));
    if(!eligible.some(c=>held.has(c)))continue;
    sectors[id]={name,size:eligible.length,days:{}};
    for(const c of eligible){if(mapping.has(c))throw Error('duplicate sector membership');mapping.set(c,id);}
  }
  for(const c of held)stocks[c]={sector:mapping.get(c)||'',bars:{}};
  const market={};
  function add(id,d,r) {
    const g=sectors[mapping.get(id.substring(3))];if(!g)return;
    if(d===endDate) {
      if(latestSectorMembers.has(id))return;
      latestSectorMembers.add(id);
    }
    const a=g.days[d]??(g.days[d]=[0,0,0]);
    a[0]+=r;a[1]++;if(r>0)a[2]++;
  }
  const nonHeld=[...mapping.keys()].filter(c=>!held.has(c)).sort().map(c=>'cn_'+c);
  const nonSet=new Set(nonHeld);
  const reuse=(code,d,r)=>{if(nonSet.has(code))add(code,d,r);};
  const middle=await oldReturns('zeshijian-audit-v1-20250725-20261030','middle',reuse);
  const late=await oldReturns('zeshijian-rebound-case-20261130-v1','late',reuse);
  const jobs=[];
  function queue(ids,from,to,full) {
    for(let i=0;i<ids.length;i+=12)jobs.push({codes:ids.slice(i,i+12),from,to,full});
  }
  queue(indexes.map(c=>'zs_'+c),start,end,true);
  queue([...held].sort().map(c=>'cn_'+c),start,end,true);
  queue(nonHeld,start,'20250724',false);
  queue(nonHeld.filter(c=>!middle.has(c)),'20250725','20261030',false);
  queue(nonHeld.filter(c=>!late.has(c)),'20261031',end,false);
  let next=0,done=0;
  await Promise.all(Array.from({length:10},async()=>{
    while(next<jobs.length) {
      const j=jobs[next++];
      const data=await fetchBatch(j.codes,j.from,j.to,j.full,errors);
      for(const [id,series] of data) {
        const c=id.substring(3);
        if(id.startsWith('zs_')) {market[c]=series; continue;}
        if(j.full)stocks[c].bars=series;
        for(const [d,v] of Object.entries(series))add(id,d,j.full?v[0]:v);
      }
      if(++done%50===0)console.log(done+' / '+jobs.length);
    }
  }));
  // The old Sohu history batches often stopped on Friday, with Monday's verified
  // closes in separate Tencent batches. "Covered symbol" does not mean "covered date".
  const latestCache=join(tmpdir(),'zeshijian-rebound-case-20261130-v1');
  let quoteFiles=[];
  try {quoteFiles=(await readdir(latestCache)).filter(f=>/^tencent-[0-9a-f]{64}\.json$/.test(f));}catch{}
  for(const name of quoteFiles) {
    const quotes=JSON.parse(await readFile(join(latestCache,name),'utf8'));
    for(const [id,series] of quotes) {
      const q=series[endDate];
      if(nonSet.has(id) && q && Number.isFinite(q[0]) && q[1]>0 && q[2]>0) add(id,endDate,q[0]);
    }
  }
  const missingFinal=nonHeld.filter(id=>!latestSectorMembers.has(id));
  const finalJobs=[];
  for(let i=0;i<missingFinal.length;i+=12)finalJobs.push(missingFinal.slice(i,i+12));
  let finalNext=0;
  await Promise.all(Array.from({length:8},async()=>{
    while(finalNext<finalJobs.length) {
      const batch=finalJobs[finalNext++];
      for(const [id,series] of await fetchBatch(batch,end,end,false,errors)) {
        const ret=series[endDate];if(Number.isFinite(ret))add(id,endDate,ret);
      }
    }
  }));
  const dates=Object.keys(market['000300']||{}).sort();
  if(dates.length<650||dates.at(-1)!=='2026-11-30')throw Error('benchmark range incomplete');
  for(const g of Object.values(sectors))for(const a of Object.values(g.days))a[0]=Math.round(a[0]*1e6)/1e6;
  const panel={dates,stocks,sectors,market,barspec,membershipDate:roster.membershipDate,
    source:'搜狐及东方财富沪深日线、供应商除权参考前收，2026-11-30以核过日期和价格的腾讯收盘行情补齐。2026-11-30东方财富细分行业名册，同行剔除本股。',errors};
  await writeFile(join(out,'panel.json.next'),JSON.stringify(panel));
  await rename(join(out,'panel.json.next'),join(out,'panel.json'));
  console.log(JSON.stringify({dates:dates.length,stockCount:held.size,hasBars:Object.values(stocks).filter(s=>Object.keys(s.bars).length).length,industries:Object.keys(sectors).length,errors:errors.length}));
}
if(process.argv[1]&&resolve(process.argv[1])===fileURLToPath(import.meta.url))await run(process.argv[2],process.argv[3]);
