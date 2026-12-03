// Run with Node 20+: node tools/audit-linkage.mjs
import {createHash} from 'node:crypto';
import {writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {history, root, roster} from './audit-linkage-data.mjs';

const data = await history();
const benchmark = data.get('zs_000300');
const days = Object.keys(benchmark).sort(), market = days.map(d=>benchmark[d]);
const monthList = [...new Set(days.map(d=>d.slice(0,7)))].filter(m=>m>='2025-11' && m<='2026-10');
if (monthList.length!==12) throw Error('月份缺失');
const stockSeries = new Map();
for(const [, , codes] of roster.industries) for(const code of codes) {
  const series=data.get('cn_'+code);
  if(!series) throw Error('缺少传输结果 '+code);
  stockSeries.set(code,Float64Array.from(days,day=>series[day]??NaN));
}

// Pairwise partial Pearson correlation after removing one common market factor on identical dates.
function measured(a,b,from,to,minN) {
  let n=0,sx=0,sy=0,sm=0,xx=0,yy=0,mm=0,xy=0,xm=0,ym=0,down=0,bothDown=0;
  for (let i=from;i<to;i++) {
    const x=a[i],y=b[i],m=market[i];
    if (!Number.isFinite(x)||!Number.isFinite(y)) continue;
    n++; sx+=x; sy+=y; sm+=m; xx+=x*x; yy+=y*y; mm+=m*m; xy+=x*y; xm+=x*m; ym+=y*m;
    if (m<0) { down++; if(x< -1e-9 && y< -1e-9) bothDown++; }
  }
  if(n<minN) return null;
  const marketVar=mm-sm*sm/n;
  if(marketVar<=1e-10) return null;
  const ax=xm-sx*sm/n, by=ym-sy*sm/n;
  const vx=xx-sx*sx/n-ax*ax/marketVar,vy=yy-sy*sy/n-by*by/marketVar;
  if(vx<=1e-10 || vy<=1e-10) return null;
  return {r:Math.max(-1,Math.min(1,(xy-sx*sy/n-ax*by/marketVar)/Math.sqrt(vx*vy))),down,bothDown};
}

function formation(a,b,end) {
  const full=measured(a,b,end-60,end,48);
  if (!full) return null;
  const early=measured(a,b,end-60,end-30,22),late=measured(a,b,end-30,end,22);
  if(!early || !late || full.r===0) return null;
  const sign=Math.sign(full.r);
  return {r:full.r, stable:Math.abs(full.r)>=.45 && sign*early.r>=.20 && sign*late.r>=.20};
}

function active(values,from,to) {
  let n=0;
  for(let i=from;i<to;i++) if(Number.isFinite(values[i])) n++;
  return n>=48;
}

const round = x=>x==null?null:Math.round(x*1e4)/1e4;
function median(arr) {
  if (!arr.length) return null;
  arr.sort((a,b)=>a-b);
  const mid=Math.floor(arr.length/2);
  return arr.length%2?arr[mid]:(arr[mid-1]+arr[mid])/2;
}

const overall = new Map(), folds=[], lagTotals=new Map(), matchedDays=new Map(), anyLag=new Map(), anyMatchedDays=new Map();
const uniqueSelected=new Map();

// Only selected positive same-industry pairs enter this diagnostic. Collapse all
// leaders to one observation per lagging stock per session before measuring the next close.
function observeWeakPeer(events,target,partner,start,finish) {
  for(let t=start;t<finish-1;t++) {
    const weak=target.values[t],other=partner.values[t],next=target.values[t+1];
    if(!Number.isFinite(weak)||weak>0||!Number.isFinite(other)||!Number.isFinite(next)) continue;
    const key=target.id+'/'+days[t];
    const seen=events.get(key);
    if(seen) seen.best=Math.max(seen.best,other);
    else events.set(key,{best:other,nextExcess:next-market[t+1],sector:target.sector,date:days[t]});
  }
}

function addLag(groups,events,anyRise=false) {
  for(const {best,nextExcess} of events.values()) {
    const name=anyRise?(best>0?'peerUp':'noPeerUp'):(best>=1?'peerUpAtLeast1':'noPeerUpAtLeast1');
    if(!groups.has(name)) groups.set(name,[]);
    groups.get(name).push(nextExcess);
  }
}

function lagSummary(groups) {
  return Object.fromEntries([...groups.entries()].map(([key,excess])=> {
    const beat=excess.filter(v=>v>0).length;
    return [key,{stockDates:excess.length,nextDayBeatCSI300:beat,rate:round(beat/excess.length),
      medianExcessPp:round(median(excess)),meanExcessPp:round(excess.reduce((a,b)=>a+b,0)/excess.length)}];
  }));
}

// Compare two groups in the same industry on the same signal date. Equal-weight
// industries within date, then dates, so broad selloffs do not dominate purely by count.
function matched(events,anyRise=false) {
  const strata=new Map(),daily=new Map();
  for(const {best,nextExcess,sector,date} of events.values()) {
    const key=date+'/'+sector;
    if(!strata.has(key)) strata.set(key,{date,n:[0,0],sum:[0,0]});
    const row=strata.get(key),g=Number(anyRise?best>0:best>=1);
    row.n[g]++; row.sum[g]+=nextExcess;
  }
  for(const {date,n,sum} of strata.values()) {
    if(n.some(count=>count<2)) continue;
    if(!daily.has(date)) daily.set(date,[]);
    daily.get(date).push(sum[1]/n[1]-sum[0]/n[0]);
  }
  return daily;
}

function matchedSummary(daily) {
  const differences=[...daily.values()].map(v=>v.reduce((a,b)=>a+b,0)/v.length);
  return {days:daily.size,industryDays:[...daily.values()].reduce((n,rows)=>n+rows.length,0),
    meanNextDaySpreadPp:round(differences.reduce((a,b)=>a+b,0)/differences.length),medianDailySpreadPp:round(median(differences))};
}
function add(stats,key,inR,test) {
  if (!stats.has(key)) stats.set(key,{formed:0,held:0,same:0,stillStrong:0,negativeDays:0,bothDown:0,initial:[],forward:[]});
  const s=stats.get(key);
  s.formed++;
  if (!test) return;
  s.held++;
  if (test.r*inR>0) s.same++;
  if (Math.sign(inR)*test.r>=.45) s.stillStrong++;
  s.negativeDays+=test.down; s.bothDown+=test.bothDown;
  s.initial.push(inR); s.forward.push(test.r);
}

function summarize(stats) {
  return Object.fromEntries([...stats.entries()].map(([k,s])=>[k,{
    formed:s.formed,tested:s.held,sameSign:s.same,sameSignRate:s.held?round(s.same/s.held):null,
    sameSignAtLeast045:s.stillStrong,medianIn:round(median(s.initial)),medianOut:round(median(s.forward)),
    marketDownPairDays:s.negativeDays,bothRawReturnsDown:s.bothDown,
    bothDownOnMarketDown:s.negativeDays?round(s.bothDown/s.negativeDays):null
  }]));
}

function peerPairs(nodes,start,finish,record,kind,events) {
  const candidates=[],top=new Map();
  for(let i=0;i<nodes.length;i++) for(let j=i+1;j<nodes.length;j++) {
    const a=nodes[i],b=nodes[j],est=formation(a.values,b.values,start);
    if(!est) continue;
    const pair={a,b,r:est.r,selected:false};
    candidates.push(pair);
    if(!est.stable) continue;
    for(const [node,other] of [[a,b],[b,a]]) {
      const id=node.id+(est.r>0?'+':'-');
      if(!top.has(id)) top.set(id,[]);
      const bucket=top.get(id);
      bucket.push({pair,other:other.id,origin:node,partner:other});
      bucket.sort((a,b)=>Math.abs(b.pair.r)-Math.abs(a.pair.r)||a.other.localeCompare(b.other));
      if(bucket.length>2) bucket.pop();
    }
  }
  for(const bucket of top.values()) for (const entry of bucket) {
    entry.pair.selected=true;
    if(events && entry.pair.r>0) observeWeakPeer(events,entry.origin,entry.partner,start,finish);
  }
  for(const {a,b,r,selected} of candidates) {
    const test=measured(a.values,b.values,start,finish,Math.max(12,Math.ceil(.75*(finish-start))));
    record(kind,selected,r,test,a.id+'/'+b.id);
  }
}

for (const month of monthList) {
  const start=days.findIndex(d=>d.startsWith(month));
  let finish=start;
  while(finish<days.length && days[finish].startsWith(month)) finish++;
  if(start<60||finish-start<14) throw Error('交易日覆盖不足 '+month);
  const stats=new Map(),sectors=[],weakPeerDays=new Map();
  const record=(type,selected,r,test,pair)=>{
    const key=type+'_'+(selected?'selected':'other')+'_'+(r>0?'positive':'negative');
    add(stats,key,r,test); add(overall,key,r,test);
    if(selected && test) {
      if(!uniqueSelected.has(key)) uniqueSelected.set(key,new Set());
      uniqueSelected.get(key).add(pair);
    }
  };
  let formedStocks=0;
  for(const [id,,codes] of roster.industries) {
    const members=codes.filter(code=>active(stockSeries.get(code),start-60,start)).map(code=>({id:code,sector:id,values:stockSeries.get(code)}));
    formedStocks+=members.length;
    const sums=new Float64Array(finish),counts=new Uint16Array(finish);
    for(const {values} of members) for(let i=start-60;i<finish;i++) if(Number.isFinite(values[i])) { sums[i]+=values[i]; counts[i]++; }
    function basket(exclude) {
      const values=new Float64Array(finish).fill(NaN);
      for(let i=start-60;i<finish;i++) {
        const included=exclude && Number.isFinite(exclude[i]);
        const n=counts[i]-(included?1:0);
        if(n>=3 && 5*n>=3*(codes.length-(exclude?1:0))) values[i]=(sums[i]-(included?exclude[i]:0))/n;
      }
      return values;
    }
    const sector=basket(null);
    if(active(sector,start-60,start)) sectors.push({id,values:sector});
    peerPairs(members,start,finish,record,'peer',weakPeerDays);
    for(const stock of members) {
      const own=basket(stock.values),est=formation(stock.values,own,start);
      if (!est) continue;
      const test=measured(stock.values,own,start,finish,Math.max(12,Math.ceil(.75*(finish-start))));
      record('own',est.stable,est.r,test,stock.id+'/'+id);
    }
  }
  peerPairs(sectors,start,finish,record,'sector');
  const lag=new Map();
  addLag(lag,weakPeerDays); addLag(lagTotals,weakPeerDays);
  const daily=matched(weakPeerDays);
  for(const [date,difference] of daily) matchedDays.set(date,difference);
  addLag(anyLag,weakPeerDays,true);
  for(const [date,difference] of matched(weakPeerDays,true)) anyMatchedDays.set(date,difference);
  folds.push({month,trainStart:days[start-60],trainEnd:days[start-1],testStart:days[start],testEnd:days[finish-1],sessions:finish-start,
    formedStocks,formedSectors:sectors.length,groups:summarize(stats),weakPeerNextClose:lagSummary(lag),matchedLag:matchedSummary(daily)});
  console.log('已检验 '+month+'，行业 '+sectors.length+'，股票 '+formedStocks);
}

const digest=createHash('sha256'), sorted=[...stockSeries.keys()].sort();
let stockDays=0;
digest.update(days.join(',')+'\n'+market.join(',')+'\n');
for(const code of sorted) {
  const values=stockSeries.get(code);
  digest.update(code+':'+values.join(',')+'\n');
  stockDays+=values.reduce((n,x)=>n+Number.isFinite(x),0);
}
if (stockDays<1.4e6) throw Error('有效日行情总量不足，停止发布');
const result={membershipDate:roster.membershipDate,rosterStocks:stockSeries.size,rosterSectors:roster.industries.length,
  sourceStart:days[0],sourceEnd:days.at(-1),stockReturnObservations:stockDays,benchmarkSessions:days.length,
  normalizedDataSha256:digest.digest('hex'),overall:summarize(overall),
  uniqueTestedSelectedPairs:Object.fromEntries([...uniqueSelected].map(([key,ids])=>[key,ids.size])),
  weakPeerNextClose:lagSummary(lagTotals),matchedLag:matchedSummary(matchedDays),
  sensitivityAnyPeerUp:{weakPeerNextClose:lagSummary(anyLag),matchedLag:matchedSummary(anyMatchedDays)},folds};
await writeFile(join(root,'research/linkage-walkforward-2026-11.json'),JSON.stringify(result,null,2)+'\n');
