// Node 20+. Uses the frozen roster and return cache from the linkage audit.
import {writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {history, root, roster} from './audit-linkage-data.mjs';

// Preregistered before evaluating the sample. Each threshold has its own cooldown.
const definitions=[
  {id:'primary',market20Max:-5,dayMin:1},
  {id:'earlierDrawdown',market20Max:-3,dayMin:1},
  {id:'largerBounce',market20Max:-5,dayMin:2},
];
const records=await history(), index=records.get('zs_000300');
const days=Object.keys(index).sort(), benchmark=days.map(day=>index[day]);
const horizons={day0:[0,1],next1:[1,1],next5:[1,5]};
const sources=roster.industries.map(([id,name,codes])=>({
  id,name,count:codes.length,
  members:codes.map(code=>({id:code,values:Float64Array.from(days,day=>records.get('cn_'+code)[day]??NaN)})),
}));
const round=n=>Number.isFinite(n)?Math.round(n*10000)/10000:null;
const mean=xs=>xs.length?xs.reduce((sum,n)=>sum+n,0)/xs.length:NaN;

function compounded(series,start,count) {
  if(start<0 || start+count>series.length) return NaN;
  let total=1;
  for(let i=start;i<start+count;i++) {
    if(!Number.isFinite(series[i])) return NaN;
    total*=1+series[i]/100;
  }
  return 100*(total-1);
}

function tails(rows) {
  const ranked=[...rows].sort((a,b)=>a.prior-b.prior||a.id.localeCompare(b.id));
  const cut=Math.floor(ranked.length/5);
  return {low:ranked.slice(0,cut),high:ranked.slice(ranked.length-cut)};
}

function horizon(rows,at,offset,count) {
  const valid=rows.map(row=>compounded(row.values,at+offset,count)).filter(Number.isFinite);
  return {n:valid.length,ret:mean(valid)};
}

function groupResults(group,at) {
  const result={lowN:group.low.length,highN:group.high.length,
    lowPrior20:mean(group.low.map(v=>v.prior)),highPrior20:mean(group.high.map(v=>v.prior))};
  for(const [name,[offset,n]] of Object.entries(horizons)) {
    const low=horizon(group.low,at,offset,n),high=horizon(group.high,at,offset,n);
    result[name]={lowN:low.n,highN:high.n,low:low.ret,high:high.ret,
      spread:low.ret-high.ret};
  }
  return result;
}

// Keep the cohorts set at the prior close. A published return requires every
// daily observation for that member and horizon; valid observation counts are retained.
function event(at) {
  const sectors=[],stockGroups=[];
  const m20=compounded(benchmark,at-20,20);
  const rel=raw=>100*((1+raw/100)/(1+m20/100)-1);
  for(const source of sources) {
    const eligible=[];
    for(const stock of source.members) {
      const prior=compounded(stock.values,at-20,20);
      if(Number.isFinite(prior)) eligible.push({...stock,prior:rel(prior)});
    }
    stockGroups.push(eligible);
    const values=new Float64Array(days.length).fill(NaN);
    for(let t=at-20;t<Math.min(days.length,at+6);t++) {
      const daily=eligible.map(row=>row.values[t]).filter(Number.isFinite);
      if(daily.length>=3 && daily.length>=.6*source.count) values[t]=mean(daily);
    }
    const prior=compounded(values,at-20,20);
    if(Number.isFinite(prior)) sectors.push({id:source.id,values,prior:rel(prior)});
  }
  const industry=groupResults(tails(sectors),at);
  const marketWide=groupResults(tails(stockGroups.flat()),at);
  const withinGroups=stockGroups.filter(rows=>rows.length>=10).map(rows=>groupResults(tails(rows),at));
  const within={eligibleIndustries:withinGroups.length,lowN:withinGroups.reduce((s,g)=>s+g.lowN,0),
    highN:withinGroups.reduce((s,g)=>s+g.highN,0),
    lowPrior20:mean(withinGroups.map(x=>x.lowPrior20)),highPrior20:mean(withinGroups.map(x=>x.highPrior20))};
  for(const key of Object.keys(horizons)) {
    const comparable=withinGroups.map(g=>g[key]).filter(s=>Number.isFinite(s.spread));
    within[key]={lowN:comparable.reduce((s,g)=>s+g.lowN,0),highN:comparable.reduce((s,g)=>s+g.highN,0),
      industries:comparable.length,low:mean(comparable.map(g=>g.low)),high:mean(comparable.map(g=>g.high)),
      spread:mean(comparable.map(g=>g.spread))};
  }
  return {date:days[at],formationStart:days[at-20],formationEnd:days[at-1],next1End:days[at+1]??null,
    next5End:days[at+5]??null,market20:m20,marketDay:benchmark[at],sectorCount:sectors.length,
    stockCount:stockGroups.reduce((n,g)=>n+g.length,0),industry,marketWide,within};
}

function averageEvents(events) {
  const result={};
  for(const group of ['industry','marketWide','within']) {
    const summary={};
    for(const key of Object.keys(horizons)) {
      const eligible=events.map(e=>e[group][key]).filter(o=>Number.isFinite(o.spread));
      summary[key]={events:eligible.length,lowMean:mean(eligible.map(x=>x.low)),highMean:mean(eligible.map(x=>x.high)),
        spreadMean:mean(eligible.map(x=>x.spread)),positiveSpreadEvents:eligible.filter(x=>x.spread>0).length};
    }
    result[group]=summary;
  }
  return result;
}

const eventData=new Map(), studies=[];
for(const def of definitions) {
  const events=[];
  let previous=-Infinity,rawMatches=0;
  for(let t=20;t<days.length;t++) {
    if(compounded(benchmark,t-20,20)>def.market20Max || benchmark[t]<def.dayMin) continue;
    rawMatches++;
    if(t<=previous+5) continue;
    previous=t;
    if(!eventData.has(t)) eventData.set(t,event(t));
    events.push(eventData.get(t));
  }
  studies.push({...def,rawMatches,accepted:events.map(e=>e.date),summary:averageEvents(events)});
}
const result={rosterDate:roster.membershipDate,rosterStocks:sources.reduce((s,g)=>s+g.count,0),rosterIndustries:sources.length,
  sourceStart:days[0],sourceEnd:days.at(-1),firstEligibleEvent:days[20],indexSessions:days.length,
  studies,events:[...eventData.values()].sort((a,b)=>a.date.localeCompare(b.date))};
const out=JSON.stringify(result,(_,v)=>typeof v==='number'?round(v):v,2);
await writeFile(join(root,'research/rebound-audit-2026-11.json'),out+'\n');
for(const study of studies) console.log(study.id,study.accepted.join(', '),study.summary);
