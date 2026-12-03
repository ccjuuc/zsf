// Reproduce the closing-data check. Constituents and thresholds are fixed before observing forward returns.
import {createHash} from 'node:crypto';
import {mkdir, readFile, rename, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {begin, end, history, root, roster} from './audit-linkage-data.mjs';
import assert from 'node:assert/strict';

const outputFile=join(root,'research','回撤换手量能-日线样本.json');
function verifyRollups(report) {
  assert.equal(report.signals,report.daily.length);
  assert.equal(report.liquidityIndustries,report.industries.filter(s=>s.liquidityDays>0).length);
  for(const sector of report.industries){
    const covered=report.daily.filter(d=>3*d.validLiquidityByIndustry[sector.id]>=2*sector.totalRoster);
    assert.equal(sector.liquidityDays,covered.length);
  }
  for(const [key,groups] of Object.entries(report.groups)){
    for(const [offset,horizon] of [[1,'next1'],[4,'next5']]){
      const common=report.daily.filter(d=>Object.keys(groups).every(tag=>d.groups[key][tag][offset]>0));
      assert.deepEqual(report.matchedDates[key][horizon],common.map(d=>d.day));
      for(const [tag,g] of Object.entries(groups)){
        let n=0,up=0,missing=0,ret=0;
        for(const day of common){
          const v=day.groups[key][tag];
          assert(v[0]>=v[offset] && v[offset]>=v[offset+1] && v[offset+1]>=0);
          n+=v[offset];missing+=v[0]-v[offset];up+=v[offset+1]/v[offset];ret+=v[offset+2]/v[offset];
        }
        assert.deepEqual(g[horizon],{dates:common.length,count:n,missing,
          upPct:common.length?+(100*up/common.length).toFixed(2):null,
          meanReturnPct:common.length?+(ret/common.length).toFixed(3):null});
      }
    }
  }
}
if(process.argv.includes('--verify')){
  const frozen=JSON.parse(await readFile(outputFile,'utf8'));
  verifyRollups(frozen);
  console.log('Verified all frozen signal dates, industry coverage counts and group outcomes.');
  process.exit(0);
}

const records = await history(), benchmark = records.get('zs_000300');
const dates = Object.keys(benchmark).sort(), cache = join(tmpdir(), 'zeshijian-turnover-'+begin+'-'+end);
const universe = roster.industries.map(([id,name,codes]) => ({id,name,total:codes.length,codes:codes.filter(x=>/^(60|68|00|30)\d{4}$/.test(x))}))
  .filter(s=>s.codes.length>=10).sort((a,b)=>a.id.localeCompare(b.id));
const sectors = Array.from({length:24}, (_,i)=>universe[Math.floor((i+.5)*universe.length/24)]);
const members = sectors.flatMap(s=>s.codes).sort(), tape = new Map();
await mkdir(cache,{recursive:true});

function bars(row) {
  const out={};
  for (const bar of row.hq||[]) {
    const [date,,,,pct,,,vol,amount,turnover] = bar;
    const ret=records.get(row.code)?.[date], turn=parseFloat(turnover);
    if (!Number.isFinite(ret) || !Number.isFinite(parseFloat(pct)) || Math.abs(ret-parseFloat(pct))>1e-8 ||
        !/^\d+(\.\d+)?%$/.test(turnover) || !(turn>=0 && turn<=100 && +vol>0 && +amount>0)) continue;
    out[date]=[turn,+vol,+amount];
  }
  return out;
}
let next=0;
await Promise.all(Array.from({length:5},async()=>{
  while(next<members.length){
    const offset=next; next+=24;
    const ids=members.slice(offset,offset+24).map(x=>'cn_'+x);
    const path=join(cache,createHash('sha256').update(ids.join(',')).digest('hex')+'.json');
    let data;
    try{data=JSON.parse(await readFile(path,'utf8'));}catch{}
    if(!Array.isArray(data)||data.length!==ids.length||!ids.every(id=>data.some(([c])=>c===id))){
      // Keep unavailable batches explicit and retry them on a later run. Never synthesize turnover from return data.
      const base='https://q.stock.sohu.com/hisHq?code='+ids.join(',')+'&start='+begin+'&end='+end;
      for(const tail of ['&stat=0&order=A&rt=json','&stat=0&order=A&rt=json&period=d']){
        try{
          const r=await fetch(base+tail,{signal:AbortSignal.timeout(7000)});
          if(!r.ok)continue;
          const rows=await r.json();
          if(!Array.isArray(rows) || rows.length!==ids.length || new Set(rows.map(x=>x.code)).size!==ids.length ||
            !rows.every(row=>ids.includes(row.code)))continue;
          data=rows.map(row=>[row.code,bars(row)]);break;
        }catch{}
      }
      if(!Array.isArray(data) || data.length!==ids.length)continue;
      await writeFile(path+'.'+process.pid,JSON.stringify(data));
      await rename(path+'.'+process.pid,path);
    }
    for(const [id,r] of data)tape.set(id.slice(3),r);
  }
}));
// One additional board-wise request per partly or wholly missing industry. Keep successful results.
// The return-matching check prevents mixing vendor periods or mismatched stock histories.
const fallback=sectors.map(s=>s.codes.filter(c=>!Object.keys(tape.get(c)||{}).length).map(c=>'cn_'+c))
  .filter(ids=>ids.length).map(ids=>ids.slice(0,32));
let fallbackIndex=0;
await Promise.all(Array.from({length:4},async()=>{
  while(fallbackIndex<fallback.length){
    const ids=fallback[fallbackIndex++];
    const file=join(cache,'sector-'+createHash('sha256').update(ids.join(',')).digest('hex')+'.json');
    let entries;
    try{entries=JSON.parse(await readFile(file,'utf8'));}catch{}
    if(!entries){
      try{
        const r=await fetch('https://q.stock.sohu.com/hisHq?code='+ids.join(',')+'&start='+begin.slice(0,6)+'01&end='+end+'&stat=0&order=A&rt=json',{signal:AbortSignal.timeout(6000)});
        if(!r.ok)continue;
        const raw=await r.json();
        if(!Array.isArray(raw) || new Set(raw.map(r=>r.code)).size!==raw.length)continue;
        entries=raw.filter(r=>r.status===0 && ids.includes(r.code)).map(r=>[r.code,bars(r)]);
        if(!entries.length)continue;
        await writeFile(file+'.'+process.pid,JSON.stringify(entries));await rename(file+'.'+process.pid,file);
      }catch{continue;}
    }
    for(const [id,days] of entries)if(ids.includes(id) && days && Object.keys(days).length)tape.set(id.slice(3),days);
  }
}));
const prices=[1];
for(let i=1;i<dates.length;i++)prices.push(prices.at(-1)*(1+benchmark[dates[i]]/100));
const sectorReturns=new Map(sectors.map(s=>[s.id,dates.map(date=>{
  const values=s.codes.map(c=>records.get('cn_'+c)?.[date]).filter(Number.isFinite);
  return values.length*3>=s.total*2 ? values.reduce((a,b)=>a+b,0)/values.length : NaN;
})]));
function change(returns,start,end){
  let n=1;
  for(let j=start+1;j<=end;j++){const v=returns[j];if(!Number.isFinite(v))return NaN;n*=1+v/100;}
  return (n-1)*100;
}
const stockReturns=new Map(members.map(c=>[c,dates.map(d=>records.get('cn_'+c)?.[d])]));

const EPS=1e-8;
// Same 21 preceding completed closes, resets, recency and positive market recovery as ReboundRecovery.wave.
function wave(i) {
  let peak=i-21, low=-1, lastPeak=-1, lastLow=-1;
  for(let k=peak+1;k<i;k++){
    if(low<0){
      if(prices[k]>=prices[peak]) peak=k;
      else if(100*(prices[k]/prices[peak]-1)<=-3+EPS) low=k;
    }else if(prices[k]<=prices[low]) low=k;
    else if(100*(prices[k]/prices[low]-1)>=1-EPS){
      lastPeak=peak; lastLow=low; peak=k; low=-1;
    }
  }
  if(low>=0){lastPeak=peak;lastLow=low;}
  else if(100*(prices[i]/prices[peak]-1)<=-3+EPS) return null;
  if(lastLow<0 || i-1-lastLow>10 || prices[i]<=prices[lastLow]) return null;
  return [lastPeak,lastLow];
}
function repair(returns, anchor, i) {
  const [p,l]=anchor, decline=-change(returns,p,l), bounce=change(returns,l,i);
  return decline>=1-EPS && Number.isFinite(bounce) ? {rec:(100-decline)*bounce/decline,bounce} : null;
}
const recoveryTags=['both','relativeOnly','absoluteOnly','neither','flatOrNegative'];
const families={turn:['below25','p25to90','p90plus'],volume:['below1','oneToTwo','twoPlus'],
  joint:['highTurnHighVolume','others'],recovery:recoveryTags,sectorRecovery:recoveryTags};
function tier(subject,reference){
  if(subject.bounce<=EPS) return 'flatOrNegative';
  const abs=subject.rec>=50-EPS, rel=subject.bounce-reference.bounce>EPS;
  return abs?(rel?'both':'absoluteOnly'):(rel?'relativeOnly':'neither');
}
const eventRows=[],marketRet=dates.map(d=>benchmark[d]),coverage=Object.fromEntries(sectors.map(s=>[s.id,0]));
const benchmarkIds=Object.fromEntries(sectors.map(s=>[s.id,0]));
const stockRecoveryIds=Object.fromEntries(sectors.map(s=>[s.id,0]));
for(let i=21;i+5<dates.length;i++){
  const day=dates[i];if(benchmark[day]<1)continue;
  const byFamily={},coverageBySector={};
  for(const [key,tags] of Object.entries(families))byFamily[key]=Object.fromEntries(tags.map(tag=>[tag,[]]));
  const anchor=wave(i), marketRepair=anchor&&repair(marketRet,anchor,i);
  for(const s of sectors){
    const sector=sectorReturns.get(s.id), board=anchor&&repair(sector,anchor,i);
    if(board && marketRepair) {
      byFamily.sectorRecovery[tier(board,marketRepair)].push([change(sector,i,i+1),change(sector,i,i+5)]);
      benchmarkIds[s.id]++;
      let withRecovery=false;
      for(const code of s.codes){
        const r=stockReturns.get(code),stock=repair(r,anchor,i);
        if(!stock)continue;
        byFamily.recovery[tier(stock,board)].push([change(r,i,i+1),change(r,i,i+5)]);
        withRecovery=true;
      }
      if(withRecovery)stockRecoveryIds[s.id]++;
    }
    const valid=s.codes.map(code=>({code,bar:tape.get(code)?.[day]})).filter(({bar})=>
      Array.isArray(bar) && bar.every(Number.isFinite) && bar[0]>=0 && bar[0]<=100 && bar[1]>0 && bar[2]>0);
    coverageBySector[s.id]=valid.length;
    if(3*valid.length<2*s.total)continue;
    const rows=valid.sort((a,b)=>b.bar[2]-a.bar[2] || a.code.localeCompare(b.code)).slice(0,20);
    if(rows.length<6)continue;
    coverage[s.id]++;
    for(const {code,bar} of rows){
      const r=stockReturns.get(code);if(!(r[i]>0))continue;
      const forward=[change(r,i,i+1),change(r,i,i+5)];
      const lower=rows.filter(x=>x.bar[0]<bar[0]).length, tied=rows.filter(x=>x.bar[0]===bar[0]).length;
      const percentile=100*(lower+(tied-1)/2)/(rows.length-1);
      byFamily.turn[percentile<25?'below25':percentile<90?'p25to90':'p90plus'].push(forward);
      const previous=dates.slice(i-5,i).map(d=>tape.get(code)?.[d]?.[1]);
      if(previous.every(v=>Number.isFinite(v) && v>0)){
        const ratio=5*bar[1]/previous.reduce((a,b)=>a+b,0);
        byFamily.volume[ratio<1?'below1':ratio<2?'oneToTwo':'twoPlus'].push(forward);
        byFamily.joint[percentile>=90 && ratio>=2?'highTurnHighVolume':'others'].push(forward);
      }
    }
  }
  eventRows.push({day,anchor:anchor?.map(i=>dates[i])??null,coverageBySector,byFamily});
}
const digest=entries=>createHash('sha256').update(JSON.stringify(entries)).digest('hex');
const dataHashes=map=>digest([...map.keys()].sort().map(k=>[k,Object.entries(map.get(k)??{}).sort()]));
const output={period:[dates[0],dates.at(-1)],market:'沪深300',signals:eventRows.length,withMarketSwing:eventRows.filter(e=>e.anchor).length,
  universeAsOf:roster.membershipDate,stocks:members.length,liquidityStocks:members.filter(c=>Object.keys(tape.get(c)||{}).length>0).length,
  liquidityIndustries:Object.values(coverage).filter(n=>n>0).length,sectorRecoveryIndustries:Object.values(benchmarkIds).filter(n=>n>0).length,
  stockRecoveryIndustries:Object.values(stockRecoveryIds).filter(n=>n>0).length,
  input:{returnSource:'https://q.stock.sohu.com/hisHq',liquiditySource:'搜狐日线原始换手率%、成交量（手）、成交额（万元）',
    roster:'research/linkage-roster-2026-11-30.json',rosterDigest:digest(roster.industries),returnsDigest:dataHashes(records),liquidityDigest:dataHashes(tape)},
  methods:{
    selection:'固定2026-11-30名册，按三级行业代码排列，对至少10只沪深A股的行业等距抽取24个。有事后名册偏差。',
    market:'沪深300当日上涨至少1%，需有21个先前交易日、5个后续交易日。日收盘信号不等同盘中两市确认。',
    sector:'以沪深成分日收益等权近似行业，按当日有效值计算并要求覆盖名册全部成分至少2/3。行业指数的实际权重可能不同。',
    liquidity:'先要求当日可核实换手、成交量及额的沪深成分占行业全部成分≥2/3，再从有行情的股票中按成交额取前20，最多20且至少6只。缺失股票排名未知。对当日收涨股票比较。换手采用并列中位分位。日量比为当日量/此前5个完整交易日均量，属于日线代理。',
    joint:'在同时具有有效换手分位和5日参考量的同一池内，比较换手≥90分位且日量比≥2与其余股票。',
    recovery:'对每次大盘峰谷按App的21日/3%下跌/1%重置/谷底距昨收至多10日及当前已回升口径取锚。行业、个股在同段均须至少回落1%。行业与沪深300比，股票与行业比。使用日涨跌百分比复利构造价格路径，原始涨幅取两位小数。',
    grades:'flatOrNegative表示自市场低点日以来涨幅≤0。其余均为正反弹，absoluteOnly为收回≥50%且未跑赢参照，relativeOnly为跑赢但收回不足50%，both为两项都满足，neither为均未满足。中间两组在App同档。',
    aggregation:'股票类每条为股票日，行业修复类每条为行业日。先在各信号日组内等权，再对共同信号日等权。按次日、5日各自要求所有组存在有效后续回报；分组时只使用观察日及先前的数据。按涨幅>0计上涨，未来缺失忽略。',
    limitations:'分组为描述统计，股票与信号日可能重复，未计费用、成交约束、行业实际指数权重，无法推断逐笔胜率。'},
  industries:sectors.map(s=>({id:s.id,name:s.name,totalRoster:s.total,eligibleShanghaiShenzhen:s.codes.length,liquidityDays:coverage[s.id],
    sectorRecoveryDays:benchmarkIds[s.id],stockRecoveryDays:stockRecoveryIds[s.id]})),groups:{},matchedDates:{},
  dailyRollupFields:['classified','next1Count','next1Up','next1ReturnSumPct','next5Count','next5Up','next5ReturnSumPct'],
  daily:[]};
for(const e of eventRows){
  const daily={day:e.day,marketPeakAndTrough:e.anchor,validLiquidityByIndustry:e.coverageBySector,groups:{}};
  for(const [family,tags] of Object.entries(families)){
    daily.groups[family]={};
    for(const tag of tags){
      const obs=e.byFamily[family][tag],stats=[obs.length];
      for(const h of [0,1]){
        const r=obs.map(v=>v[h]).filter(Number.isFinite);
        stats.push(r.length,r.filter(x=>x>0).length,+r.reduce((a,b)=>a+b,0).toFixed(9));
      }
      daily.groups[family][tag]=stats;
    }
  }
  output.daily.push(daily);
}
for(const [key,tags] of Object.entries(families)){
  output.groups[key]=Object.fromEntries(tags.map(tag=>[tag,{}]));
  output.matchedDates[key]={};
  for(const [h,horizon] of [1,5].entries()){
    const index=1+3*h;
    const days=output.daily.filter(d=>tags.every(tag=>d.groups[key][tag][index]>0));
    output.matchedDates[key]['next'+horizon]=days.map(d=>d.day);
    for(const tag of tags){
      let up=0,sum=0,n=0,missing=0;
      for(const d of days){
        const bucket=d.groups[key][tag],count=bucket[index];
        up+=bucket[index+1]/count;sum+=bucket[index+2]/count;n+=count;missing+=bucket[0]-count;
      }
      output.groups[key][tag]['next'+horizon]={dates:days.length,count:n,missing,
        upPct:days.length?+(100*up/days.length).toFixed(2):null,meanReturnPct:days.length?+(sum/days.length).toFixed(3):null};
    }
  }
}
verifyRollups(output);
await writeFile(outputFile,JSON.stringify(output,null,2)+'\n');
console.log(JSON.stringify({stocks:output.stocks,liquidityStocks:output.liquidityStocks,industries:output.liquidityIndustries,
  dates:output.signals,withMarketSwing:output.withMarketSwing,groups:output.groups}));
