// Cached closing observations only. Dates, group assignments and outcomes can be verified from the frozen summary.
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile,readdir,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {fileURLToPath} from 'node:url';

const root=fileURLToPath(new URL('../',import.meta.url));
const reportPath=join(root,'research','反弹与前期热度.json');
const read=async path=>JSON.parse(await readFile(path,'utf8'));
const mean=values=>values.length?values.reduce((a,b)=>a+b,0)/values.length:null;
const rounded=value=>Number.isFinite(value)?+value.toFixed(4):null;
const pct=(a,b)=>100*(a/b-1);
const hash=data=>createHash('sha256').update(data).digest('hex');
const finite=Number.isFinite;
const daysIn=(map,days)=>days.every(day=>map?.[day]?.[1]>0);
const familyNames=['deepHot','deepOnly','hotOnly','other'];
const family=(deep,hot)=>deep?(hot?'deepHot':'deepOnly'):(hot?'hotOnly':'other');

function top(rows,field) {
  const ordered=rows.map(r=>r[field]).filter(finite).sort((a,b)=>b-a);
  return ordered[Math.ceil(ordered.length/5)-1]; // Include all ties at the upper-quintile cutoff.
}
function outcomes(rows) {
  const sum={n:rows.length,leaders:rows.filter(r=>r.lead).length};
  for(const key of ['event','next1','next5']){
    const vals=rows.map(r=>r[key]).filter(finite);
    sum[key]={n:vals.length,sumPct:rounded(vals.reduce((a,b)=>a+b,0)),up:vals.filter(x=>x>0).length};
  }
  return sum;
}
function summarize(events,selection) {
  return Object.fromEntries(familyNames.map(tag=>{
    const sets=events.map(e=>e[selection][tag]).filter(g=>g.n>0);
    const res={events:sets.length,rows:sets.reduce((n,g)=>n+g.n,0),leaders:sets.reduce((n,g)=>n+g.leaders,0)};
    const totalLeaders=events.reduce((n,e)=>n+Object.values(e[selection]).reduce((s,g)=>s+g.leaders,0),0);
    res.leaderCoveragePct=rounded(totalLeaders?100*res.leaders/totalLeaders:null);
    res.leaderHitPct=rounded(mean(sets.map(g=>100*g.leaders/g.n)));
    for(const key of ['event','next1','next5']){
      const usable=sets.map(g=>g[key]).filter(g=>g.n>0);
      res[key]={events:usable.length,rows:usable.reduce((n,g)=>n+g.n,0),
        meanPct:rounded(mean(usable.map(g=>g.sumPct/g.n))),upPct:rounded(mean(usable.map(g=>100*g.up/g.n)))};
    }
    return [tag,res];
  }));
}
function verify(result) {
  for(const study of Object.values(result.studies)){
    for(const e of study.events){
      for(const grouping of ['shareHeat','amountLevel']){
        const groups=Object.values(e[grouping]);
        assert.equal(groups.reduce((n,g)=>n+g.n,0),e.sectors);
        assert.equal(groups.reduce((n,g)=>n+g.leaders,0),e.dayLeaders);
        for(const g of groups)for(const key of ['event','next1','next5'])assert(g[key].n<=g.n && g[key].up<=g[key].n);
        assert.deepEqual(study.summary[grouping],summarize(study.events,grouping));
      }
    }
  }
}
if(process.argv.includes('--verify')){verify(await read(reportPath));console.log('Frozen popularity groups and coverage verified.');process.exit(0);}

const roster=await read(join(root,'research','linkage-roster-2026-11-30.json'));
const cache=join(tmpdir(),'zeshijian-rebound-case-20261130-v1'), stocks=new Map();
for(const file of (await readdir(cache)).filter(f=>/^(sohu|tencent)-.*\.json$/.test(f)).sort()){
  for(const [id,series] of await read(join(cache,file))){
    if(!stocks.has(id))stocks.set(id,{});
    Object.assign(stocks.get(id),series);
  }
}
const sectorDir=join(tmpdir(),'zeshijian-sector-flows-2026-11-27'),boards=[];
for(const [id,name,codes] of roster.industries){
  const raw=await read(join(sectorDir,id+'.json'));
  assert(raw.code===id && raw.name===name);
  const close={};
  for(const line of raw.klines){
    const fields=line.split(',');
    assert(fields.length===13 && +fields[11]>0 && !Object.hasOwn(close,fields[0]));
    close[fields[0]]=+fields[11];
  }
  boards.push({id,name,codes,close});
}
const days=Object.keys(boards[0].close).sort();
assert(boards.every(b=>Object.keys(b.close).length===days.length && days.every(d=>b.close[d]>0)));
const prefix=['zs_000300',...roster.industries.flatMap(([,,codes])=>codes.map(c=>'cn_'+c)).sort()].slice(0,32);
const hist=await read(join(tmpdir(),'zeshijian-audit-v1-20250725-20261030',hash(prefix.join(','))+'.json'));
const market={...new Map(hist).get('zs_000300')};
for(const [d,row] of Object.entries(stocks.get('zs_000300')))market[d]=row[0];
const marketDays=Object.keys(market).sort(),mclose={};
let nav=100;
for(const d of marketDays)mclose[d]=nav*=1+market[d]/100;
const allCodes=boards.flatMap(b=>b.codes);
assert.equal(new Set(allCodes).size,allCodes.length);

function evaluate(i,short,long){
  const day=days[i],prior=days.slice(i-20,i);
  const formation=prior.slice(-(short+long)),old=formation.slice(0,long),recent=formation.slice(long);
  const marketAmount={};
  const inPanel=new Set(allCodes.filter(c=>daysIn(stocks.get('cn_'+c),formation)));
  if(inPanel.size*3<2*allCodes.length)return null;
  for(const d of formation)marketAmount[d]=[...inPanel].reduce((s,c)=>s+stocks.get('cn_'+c)[d][1],0);
  const entries=boards.flatMap(b=>{
    const names=b.codes.filter(c=>inPanel.has(c));
    if(names.length*3<2*b.codes.length || names.length<3)return [];
    const amount={};
    for(const d of formation)amount[d]=names.reduce((s,c)=>s+stocks.get('cn_'+c)[d][1],0);
    const share=dates=>mean(dates.map(d=>amount[d]/marketAmount[d]));
    const prev=b.close[days[i-1]],peak=Math.max(...prior.map(d=>b.close[d]));
    return [{...b,names,deepPct:100*(1-prev/peak),heat:share(recent)/share(old),level:100*share(recent),
      event:pct(b.close[day],prev),next1:i+1<days.length?pct(b.close[days[i+1]],b.close[day]):null,
      next5:i+5<days.length?pct(b.close[days[i+5]],b.close[day]):null}];
  });
  const drawdownCut=Math.max(5,top(entries,'deepPct')), heatCut=top(entries,'heat'),levelCut=top(entries,'level'),leadCut=top(entries,'event');
  const groups={shareHeat:{},amountLevel:{}};
  const stockBuckets=Object.fromEntries(['all','withinDeepHot','withinDeepHighShare'].map(k=>[k,{hot:[],other:[]}]));
  const winnersOutside=[];
  for(const b of entries){
    b.deep=b.deepPct>=drawdownCut; b.hot=b.heat>=heatCut; b.highLevel=b.level>=levelCut; b.lead=b.event>=leadCut;
    if(b.lead && !(b.deep && b.hot)) winnersOutside.push({id:b.id,name:b.name,eventPct:rounded(b.event),drawdownPct:rounded(b.deepPct),heat:rounded(b.heat)});
    if(b.names.length<10)continue;
    const peers=b.names.map(code=>{
      const vs=stocks.get('cn_'+code);
      const change=(k)=>{const values=days.slice(i+1,i+1+k).map(d=>vs[d]?.[0]);
        return values.length===k && values.every(finite)?100*(values.reduce((n,r)=>n*(1+r/100),1)-1):null;};
      return {code,heat:mean(recent.map(d=>vs[d][1]))/mean(old.map(d=>vs[d][1])),event:vs[day]?.[0],
        next1:change(1),next5:change(5)};
    });
    // Heat is ranked before checking whether a security trades on the outcome date.
    const cut=top(peers,'heat'), reported=peers.filter(p=>finite(p.event));
    if(reported.length*3<b.codes.length*2)continue;
    const leader=top(reported,'event');
    for(const peer of reported){
      peer.lead=peer.event>=leader;
      const tag=peer.heat>=cut?'hot':'other';
      stockBuckets.all[tag].push(peer);
      if(b.deep && b.hot)stockBuckets.withinDeepHot[tag].push(peer);
      if(b.deep && b.highLevel)stockBuckets.withinDeepHighShare[tag].push(peer);
    }
  }
  for(const key of Object.keys(groups))for(const tag of familyNames)
    groups[key][tag]=outcomes(entries.filter(b=>family(b.deep,key==='shareHeat'?b.hot:b.highLevel)===tag));
  const stockOut={};
  for(const [k,b] of Object.entries(stockBuckets))stockOut[k]={hot:outcomes(b.hot),other:outcomes(b.other)};
  return {day,marketPct:market[day],formationStart:formation[0],priorThrough:prior.at(-1),recentFrom:recent[0],
    sectors:entries.length,matchedAmountStocks:inPanel.size,universeStocks:allCodes.length,dayLeaders:entries.filter(b=>b.lead).length,
    cuts:{drawdownPct:rounded(drawdownCut),heat:rounded(heatCut),levelPct:rounded(levelCut),leadPct:rounded(leadCut)},
    ...groups,stockBuckets:stockOut,strongestOutsideBoth:winnersOutside.sort((a,b)=>b.eventPct-a.eventPct).slice(0,5)};
}
const study=(short,long)=>{
  const events=[];
  for(let i=20;i<days.length;i++){
    const t=days[i],m=marketDays.indexOf(t);
    if(m<20 || market[t]<1)continue;
    const preceding=marketDays.slice(m-20,m);
    const drawdown=100*(1-mclose[preceding.at(-1)]/Math.max(...preceding.map(d=>mclose[d])));
    if(drawdown<3)continue;
    const row=evaluate(i,short,long);
    if(row)events.push({...row,marketPriorDrawdownPct:rounded(drawdown)});
  }
  return {short,long,events,summary:Object.fromEntries(['shareHeat','amountLevel'].map(key=>[key,summarize(events,key)]))};
};
const data={rosterDate:roster.membershipDate,sectorDateRange:[days[0],days.at(-1)],industryCount:boards.length,stockCount:allCodes.length,
  inputSha256:{stockDaily:hash(JSON.stringify([...stocks.keys()].sort().map(id=>[id,Object.entries(stocks.get(id)).sort()]))),
    industryCloses:hash(JSON.stringify(boards.map(b=>[b.id,b.codes,Object.entries(b.close).sort()]))),marketReturns:hash(JSON.stringify(Object.entries(market).sort()))},
  market:'沪深300',scope:'同期快照名册，行业成交额由完整同窗成分共同面板加总（万元），要求行业名册覆盖至少2/3且有3只；行业收盘采用东方财富行业指数。',
  conditions:'沪深300当日涨≥1%、昨收较近20个已完成收盘最高点回撤≥3%。超跌为行业同期回撤≥5%且处于最深20%。实际领涨为当天收益前20%。边界并列全部保留。',
  signalDefinition:'shareHeat为行业最近若干日成交金额占全市场共同面板比例的均值除以此前不重叠日均占比，升温最快20%为热；amountLevel以最近成交份额最高20%为热。行业内以个股本身前后成交额均值比的前20%为热。',
  stockScope:'行业内至少10只具有完整形成期成交额，个股结局仅统计有当日行情的股票。以行业内当日可观察收益的前20%定义板内领涨。汇总股票日等权，规模大的行业权重较高。',
  returns:'event为当日描述；next1/next5从当日收盘后计算1/5交易日收盘回报。报告先按观察组内等权再按有后续行情的事件等权。零收益计平，缺失排除。',
  studies:{primary5on15:study(5,15),sensitivity3on5:study(3,5)}};
verify(data);
await writeFile(reportPath,JSON.stringify(data,null,2)+'\n');
console.log(Object.fromEntries(Object.entries(data.studies).map(([k,v])=>[k,v.events.map(e=>[e.day,e.sectors,e.dayLeaders,e.shareHeat.deepHot.leaders])])));
