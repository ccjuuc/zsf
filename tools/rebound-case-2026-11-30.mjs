// Reproduce the November 27/30 cross-section using the frozen November 30 public industry roster.
import {mkdir,readFile,rename,writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {createHash} from 'node:crypto';
import {query,roster,root} from './audit-linkage-data.mjs';

const since='20261023', through='20261130', formation='2026-11-26', fri='2026-11-27', mon='2026-11-30';
const cache=join(tmpdir(),'zeshijian-rebound-case-20261130-v1');
await mkdir(cache,{recursive:true});
const indexCodes=['zs_000001','zs_000300','zs_399006'];
const members=roster.industries.flatMap(([id,name,codes])=>codes.map(code=>({id,name,symbol:'cn_'+code})));
const all=[...indexCodes,...members.map(m=>m.symbol).sort()];
function parse(row) {
  const result={};
  if (row.status!==0) return result;
  const seen=new Set();
  for(const [day,o,c,delta,printed,l,h,vol,amount] of row.hq) {
    if(!/^\d{4}-\d\d-\d\d$/.test(day)||day<'2026-10-23'||day>mon) continue;
    if(seen.has(day)) {delete result[day];continue;}
    seen.add(day);
    const r=parseFloat(printed), implied=100*Number(delta)/(Number(c)-Number(delta));
    if(!String(printed).endsWith('%')||!Number.isFinite(r)||Math.abs(implied-r)>.0051||!(Number(vol)>0&&Number(l)>0&&
        Number(l)<=Math.min(Number(o),Number(c))&&Number(h)>=Math.max(Number(o),Number(c))))continue;
    result[day]=[r,Number(amount)>0?Number(amount):null,Number(c)];
  }
  return result;
}
async function collect(ids,size,prefix,fetchBatch) {
  const groups=[];
  for(let i=0;i<ids.length;i+=size) groups.push(ids.slice(i,i+size));
  let next=0;
  const out=new Map();
  await Promise.all(Array.from({length:6},async()=>{
    while(next<groups.length) {
      const group=groups[next++],file=join(cache,prefix+'-'+createHash('sha256').update(group.join(',')).digest('hex')+'.json');
      let records;
      try{records=JSON.parse(await readFile(file,'utf8'));}catch{}
      if(!Array.isArray(records)||records.length!==group.length||records.some((row,i)=>row[0]!==group[i])) {
        let fetched;
        try {fetched=await fetchBatch(group);}
        catch(error) {
          console.error(prefix+' batch temporarily unavailable '+group[0]+' … '+group.at(-1)+': '+error.message);
          for(const key of group)out.set(key,{});
          continue;
        }
        const result=new Map(fetched);
        records=group.map(key=>[key,result.get(key)??{}]);
        const stage=file+'.'+process.pid;
        await writeFile(stage,JSON.stringify(records));
        await rename(stage,file);
      }
      for(const [key,value] of records)out.set(key,value);
    }
  }));
  return out;
}
function symbol(id) {
  if (id.startsWith('zs_')) return (id==='zs_399006'?'sz':'sh')+id.slice(3);
  const code=id.slice(3);
  return (/^6/.test(code)?'sh':/^(00|30)/.test(code)?'sz':'bj')+code;
}
async function closingQuotes(ids) {
  const lookup=new Map(ids.map(id=>[symbol(id),id]));
  let body='';
  try {
    const response=await fetch('https://qt.gtimg.cn/q='+[...lookup.keys()].join(','),{signal:AbortSignal.timeout(12000)});
    if(response.ok)body=new TextDecoder('gb18030').decode(await response.arrayBuffer());
  }catch{}
  const result=[];
  for(const item of body.matchAll(/v_([a-z]{2}\d{6})="([^"]*)"/g)) {
    const id=lookup.get(item[1]),f=item[2].split('~'), pct=Number(f[32]), close=Number(f[3]), prev=Number(f[4]);
    if(!id||f[2]!==id.slice(3)||!/^20261130(1[5-9]|2[0-3])\d{4}$/.test(f[30])||
       !(close>0&&prev>0&&Number(f[36])>0&&Number(f[37])>0)||!Number.isFinite(pct)||
       Math.abs(100*(close/prev-1)-pct)>.025)continue;
    result.push([id,{[mon]:[pct,Number(f[37]),close]}]);
  }
  const existing=new Set(result.map(([id])=>id)),rest=ids.filter(id=>!existing.has(id));
  if(rest.length) {
    try {for(const [id,rows] of await query(rest,'20261127',through,parse))if(rows[mon])result.push([id,{[mon]:rows[mon]}]);}
    catch(error) {console.error('缺少指定收盘日行情 '+rest.length+' 只：'+error.message);}
  }
  return result;
}
async function formationBars(ids) {
  let remaining=ids;
  while(remaining.length) {
    try{return await query(remaining,'20261001','20261127',parse);}
    catch {
      try{return await query(remaining,since,through,parse);}
      catch(error) {
        const missing=/^(cn_\d{6})\b/.exec(error.message)?.[1];
        if(!remaining.includes(missing)||ids.length-remaining.length>=3)throw error;
        console.error('个股形成期行情缺失 '+missing);
        remaining=remaining.filter(id=>id!==missing);
      }
    }
  }
  return [];
}
const daily=await collect(all,36,'sohu',formationBars);
const gaps=all.filter(id=>!daily.get(id)?.[mon]);
if(gaps.length){
  const recent=await collect(gaps,80,'tencent',closingQuotes);
  for(const id of gaps) Object.assign(daily.get(id),recent.get(id));
}
const market=daily.get('zs_000300');
const days=Object.keys(market).filter(d=>d<=formation).sort().slice(-20);
if(days.length!==20||days.at(-1)!==formation||!market[fri]||!market[mon]) throw Error('缺少已核实的基准交易日');
const mean=rows=>rows.length?rows.reduce((a,b)=>a+b,0)/rows.length:null;
const compound=rows=>rows.every(Number.isFinite)?100*(rows.reduce((v,r)=>v*(1+r/100),1)-1):null;
const sum=rows=>rows.reduce((a,b)=>a+b,0);
function describe(values) {
  const sample=values.filter(Number.isFinite).sort((a,b)=>a-b);
  return {n:sample.length,mean:mean(sample),median:sample.length?mean([sample[(sample.length-1)>>1],sample[sample.length>>1]]):null,
    up:sample.filter(v=>v>0).length,flat:sample.filter(v=>v===0).length,down:sample.filter(v=>v<0).length};
}
const windows=[...days,fri,mon];
const summary=(returns)=>({prior20:compound(days.map(d=>returns[d])),prior10:compound(days.slice(-10).map(d=>returns[d])),
    fri:returns[fri],mon:returns[mon],both:compound([returns[fri],returns[mon]])});
const stockSeries=Object.fromEntries(all.map(id=>[id,Object.fromEntries(windows.map(d=>[d,daily.get(id)?.[d]?.[0]]))]));
const stockMetrics=Object.fromEntries(all.map(id=>[id,summary(stockSeries[id])]));
const sectors={};
for(const [id,name,codes] of roster.industries) {
  const returns={},breadth={};
  for(const day of windows){
    const stats=describe(codes.map(c=>stockSeries['cn_'+c][day]));
    breadth[day]=stats;
    if(stats.n>=3&&stats.n>=.6*codes.length) returns[day]=stats.mean;
  }
  sectors[id]={name,count:codes.length,returns,breadth,stats:summary(returns)};
}
function quintiles(items,metric) {
  const ranked=items.filter(id=>Number.isFinite(metric(id).prior20)).sort((a,b)=>metric(a).prior20-metric(b).prior20||a.localeCompare(b));
  return Array.from({length:5},(_,i)=>ranked.slice(Math.floor(i*ranked.length/5),Math.floor((i+1)*ranked.length/5)));
}
const stockGroups=quintiles(members.map(x=>x.symbol),k=>stockMetrics[k]), sectorGroups=quintiles(Object.keys(sectors),k=>sectors[k].stats);
const base=stockGroups.flat(), prior5=days.slice(-5);
// Fix eligibility using the 20-session formation history. For turnover separately use a
// common six-day panel, so changes in provider coverage cannot change the denominator.
const amountPanel=new Set(base.filter(id=>[...prior5,fri].every(d=>Number.isFinite(daily.get(id)?.[d]?.[1]))));
function amounts(group,day){return sum(group.filter(k=>amountPanel.has(k)).map(k=>daily.get(k)[day][1]));}
const fridayTotal=amounts(base,fri), prevTotal=sum(prior5.map(d=>amounts(base,d)));
const stockQuintiles=stockGroups.map(group=>({
  formed:group.length,prior20:describe(group.map(k=>stockMetrics[k].prior20)),fri:describe(group.map(k=>stockMetrics[k].fri)),
  mon:describe(group.map(k=>stockMetrics[k].mon)),both:describe(group.map(k=>stockMetrics[k].both)),
  amountStocks:group.filter(k=>amountPanel.has(k)).length,prior5AmountShare:100*sum(prior5.map(d=>amounts(group,d)))/prevTotal,
  fridayAmountShare:100*amounts(group,fri)/fridayTotal,
}));
const industryQuintiles=sectorGroups.map(group=>({formed:group.length,prior20:describe(group.map(k=>sectors[k].stats.prior20)),
  fri:describe(group.map(k=>sectors[k].stats.fri)),mon:describe(group.map(k=>sectors[k].stats.mon)),both:describe(group.map(k=>sectors[k].stats.both))}));
const subjects=['cn_600008','cn_601228','cn_601880'];
function exactCloses(k) {
  const close=Object.fromEntries([formation,fri,mon].map(d=>[d,daily.get(k)[d]?.[2]]));
  return {...stockMetrics[k],close,twoDayClosePct:100*(close[mon]/close[formation]-1)};
}
const selectedStocks=Object.fromEntries(subjects.map(k=>{
  const group=members.find(m=>m.symbol===k).id;
  const sectorRanks={};
  for(const key of ['prior20','fri','mon']){
    const values=members.filter(m=>m.id===group).map(m=>stockMetrics[m.symbol][key]).filter(Number.isFinite);
    const v=stockMetrics[k][key]; sectorRanks[key]={rank:1+values.filter(x=>x>v).length,n:values.length,ties:values.filter(x=>x===v).length};
  }
  return [k,{...exactCloses(k),quintile:stockGroups.findIndex(g=>g.includes(k))+1,sectorRanks}];
}));
const selectedSectors=Object.fromEntries([...new Set(members.filter(m=>subjects.includes(m.symbol)).map(m=>m.id))].map(k=>[k,{
    name:sectors[k].name,count:sectors[k].count,...sectors[k].stats,quintile:sectorGroups.findIndex(g=>g.includes(k))+1,
    friBreadth:sectors[k].breadth[fri],monBreadth:sectors[k].breadth[mon]}]));
if(base.length<5000||stockQuintiles.some(x=>x.fri.n<.9*x.formed||x.mon.n<.9*x.formed)||amountPanel.size<.9*base.length)throw Error('有效横截面覆盖不足');
const digest=createHash('sha256');
for(const id of all)digest.update(id+' '+JSON.stringify(windows.map(day=>daily.get(id)?.[day]??null))+'\n');
const result={formation,first:days[0],last:days.at(-1),prior5,rosterCount:members.length,rosterSectors:roster.industries.length,
    stockCovered:base.length,sectorCovered:sectorGroups.flat().length,turnoverPanel:amountPanel.size,turnoverUnit:'万元',
    normalizedInputSha256:digest.digest('hex'),
    prior5Turnover:prevTotal,fridayTurnover:fridayTotal,indices:Object.fromEntries(indexCodes.map(k=>[k,exactCloses(k)])),
    stocks:selectedStocks,sectors:selectedSectors,stockQuintiles,industryQuintiles};
await writeFile(join(root,'research/rebound-case-2026-11-30.json'),JSON.stringify(result,null,2)+'\n');
console.log(JSON.stringify(result,null,2));
