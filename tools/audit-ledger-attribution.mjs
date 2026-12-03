// Usage: node tools/audit-ledger-attribution.mjs flows.json attribution.json panel.json output-directory
// The closed episodes come from audit-ledger-loss.mjs. No brokerage identifier is needed.
import fs from 'node:fs';
import path from 'node:path';
import {peer} from './ledger-market-data.mjs';

const [flowFile, episodesFile, panelFile, output] = process.argv.slice(2);
if (!output) throw Error('Expected flows, closed episodes, market panel and output directory');
const read = file => JSON.parse(fs.readFileSync(file, 'utf8'));
const panel = read(panelFile), rounds = read(episodesFile).rounds;
const dates = panel.dates;
const dateIndex = new Map(dates.map((date, i) => [date, i]));
const positions = new Map();
const sides = new Map([['买入','buy'],['证券买入','buy'],['股票买入','buy'],['卖出','sell'],['证券卖出','sell'],['股票卖出','sell']]);
const blocks = ['market','industry','stock','adjustment','buyAtClose','sellAtClose'];
const addends = ['exposure','buy','sell','buyQty','sellQty','buyFills','sellFills',...blocks];
const round2 = n => Math.round(n * 100) / 100;
const bp = (n, d) => d > 0 ? round2(1e4 * n / d) : null;
function empty() {
  return Object.fromEntries(addends.map(key => [key, 0]));
}
function add(out, line) {
  for (const key of addends) out[key] += line[key];
  return out;
}
function sumPnl(line) { return blocks.reduce((s, key) => s+line[key], 0); }
function publicTotals(t) {
  const amounts = Object.fromEntries(addends.map(key=>[key,round2(t[key])]));
  return {...amounts, pnl:round2(sumPnl(t)), closeToClose:round2(t.market+t.industry+t.stock+t.adjustment),
    heldOutperformBps:bp(t.industry+t.stock,t.exposure), sectorTiltBps:bp(t.industry,t.exposure),
    stockVsSectorBps:bp(t.stock,t.exposure), buyVsCloseBps:bp(t.buyAtClose,t.buy), sellVsCloseBps:bp(t.sellAtClose,t.sell)};
}

for (const f of read(flowFile)) {
  const side = sides.get(f.opName);
  if (!side) continue;
  const quantity = Math.abs(Number(f.entryCount)), price = Number(f.entryPrice);
  const gross = f.entryMoney === null || f.entryMoney === '' || f.entryMoney === undefined
    ? Math.round(price * quantity * 100) / 100 : Math.abs(Number(f.entryMoney));
  let ledger = positions.get(f.stockCode);
  if (!ledger) positions.set(f.stockCode,ledger = new Map());
  let day = ledger.get(f.entryDate);
  if (!day) ledger.set(f.entryDate,day={buy:0,sell:0,buyQty:0,sellQty:0,buyFills:0,sellFills:0,low:Infinity,high:0});
  day[side]+=Math.round(gross*100)/100;
  day[side+'Qty']+=quantity;
  day[side+'Fills']++;
  day.low=Math.min(day.low,price); day.high=Math.max(day.high,price);
}

const benchmark = panel.market['000300'];
// A separate sensitivity check uses only exchange-announced suspensions. Unknown gaps stay excluded.
const suspensions = {
  '301362': {from:'2026-01-19', reopen:'2026-02-02', notice:'https://disc.static.szse.cn/disc/disk03/finalpage/2026-01-31/9244a4e9-827b-4e29-8ef5-a7483e0c3220.PDF'},
  '600157': {from:'2024-07-25', reopen:'2024-08-08', notice:'https://static.cninfo.com.cn/finalpage/2024-08-08/1220815498.PDF'}
};
const ratios = new Map();
function priorRelative(code, i) {
  const key = code + '/' + i;
  if (ratios.has(key)) return ratios.get(key);
  const bars = panel.stocks[code].bars;
  let stk=1, industry=1, mkt=1;
  let result = null;
  if (i>=5) {
    for (let j=i-5;j<i;j++) {
      const d=dates[j], p=peer(panel,code,d);
      if (!bars[d] || !p || !benchmark[d]) {stk=NaN; break;}
      stk*=1+bars[d][0]/100; industry*=1+p.ret/100; mkt*=1+benchmark[d][0]/100;
    }
    if (Number.isFinite(stk)) result = [industry>mkt?'行业强':'行业弱或平',stk>industry?'个股强':'个股弱或平'].join(' / ');
  }
  ratios.set(key,result);
  return result;
}

function attribution(r, markAnnouncedSuspension=false) {
  const start=dateIndex.get(r.start), end=dateIndex.get(r.end), ledger=positions.get(r.code);
  if (!Number.isInteger(start)||!Number.isInteger(end)) return {reason:'交易日历缺失'};
  const data = panel.stocks[r.code];
  if (!data) return {reason:'无标的行情'};
  let holding=0, previousClose=0, gap=null;
  const lines=[], total=empty(), benchmarks=Object.fromEntries(Object.keys(panel.market).map(k=>[k,0]));
  for(let i=start;i<=end;i++) {
    const date=dates[i], trade=ledger.get(date), notice=suspensions[r.code];
    const frozen=markAnnouncedSuspension && !data.bars[date] && !trade && previousClose>0 &&
      notice && date>=notice.from && date<notice.reopen;
    const bar=frozen?[0,previousClose,previousClose,previousClose,previousClose,null,null,0,previousClose]:data.bars[date];
    if (!bar || !benchmark[date]) return {reason:'轮内标的或指数缺交易日'};
    const [stockRet,,close,low,high]=bar;
    const reference=bar[8];
    if (!(close>0 && high>=low && Number.isFinite(stockRet))) return {reason:'价格字段缺失'};
    if (trade && (trade.low < low-0.011 || trade.high > high+0.011)) return {reason:'实际成交价超出同日未复权高低区间'};
    const day=empty();
    if (trade) for (const f of ['buy','sell','buyQty','sellQty','buyFills','sellFills']) day[f]=trade[f];
    day.buyAtClose=day.buyQty*close-day.buy;
    day.sellAtClose=day.sell-day.sellQty*close;
    let peers;
    if (holding) {
      if (!(previousClose>0)) throw Error('Previous holding lacks close mark');
      if (frozen) {
        // Suspended stock isn't in the sector's traded set, so no own-stock return needs to be removed.
        const sector=panel.sectors[data.sector], row=sector?.days[date];
        if(row && row[1]>=3 && 3*row[1]>=2*(sector.size-1)) peers={ret:row[0]/row[1]};
      } else peers=peer(panel,r.code,date);
      day.exposure=holding*previousClose;
      for(const [index,series] of Object.entries(panel.market)) {
        if(!Number.isFinite(series[date]?.[0]))benchmarks[index]=null;
        else if(benchmarks[index]!==null)benchmarks[index]+=day.exposure*series[date][0]/100;
      }
      const indexRet=benchmark[date][0]/100;
      const securityRet=reference>0 ? close/reference-1 : stockRet/100;
      day.market=day.exposure*indexRet;
      // If peers cannot be verified retain a market-only decomposition, never publish the split it contains.
      const industryRet=peers ? peers.ret/100 : indexRet;
      if (!peers) gap='轮内同行不足';
      day.industry=day.exposure*(industryRet-indexRet);
      day.stock=day.exposure*(securityRet-industryRet);
      day.adjustment=holding*(close-previousClose)-day.exposure*securityRet;
    }
    const marketDay=benchmark[date][0];
    lines.push({...day,date,code:r.code,sector:data.sector,
      round:r.code+'/'+r.start, downAdd:r.downAdd, marketDay, relative:holding ? priorRelative(r.code,i) : null,
      unusuallyAdjusted:holding>0 && reference>0 && Math.abs(reference-previousClose)>0.011});
    holding+=day.buyQty-day.sellQty;
    if (holding<0) throw Error('Negative holdings within verified closed round');
    previousClose=close;
    add(total,day);
  }
  if (holding!==0 || Math.abs(total.buy-r.buy)>.02 || Math.abs(total.sell-r.sell)>.02 ||
      total.buyFills+total.sellFills!==r.n || Math.abs(sumPnl(total)-r.pnl)>.02) throw Error('Round does not reconcile: '+r.code+' '+r.start);
  const sector = panel.sectors[data.sector]?.name || '行业未知';
  return {gap,lines,total,sector,benchmarks};
}
const results=[], unmatched=[], lines=[], marketOnly=[];
for(const r of rounds) {
  const calc=attribution(r);
  if (calc.reason) {unmatched.push({...r,reason:calc.reason});continue;}
  const entry={r,t:calc.total,sector:calc.sector,benchmarks:calc.benchmarks};
  marketOnly.push(entry);
  if (calc.gap) {unmatched.push({...r,reason:calc.gap});continue;}
  results.push(entry);lines.push(...calc.lines);
}

function aggregate(entries) {
  const t=empty();
  let wins=0;
  for(const e of entries){add(t,e.t);if(e.r.pnl>0) wins++;}
  return {rounds:entries.length,stockCount:new Set(entries.map(e=>e.r.code)).size,wins,...publicTotals(t)};
}
function grouped(entries, key) {
  const groups=new Map();
  for(const e of entries) {
    const id=key(e);if(!groups.has(id))groups.set(id,[]);groups.get(id).push(e);
  }
  return Object.fromEntries([...groups].map(([id,rs])=>[id,aggregate(rs)]));
}
function aggregateDays(list, key) {
  const out=new Map();
  for(const d of list) {
    const id=key(d);if(id===null)continue;
    let g=out.get(id);if(!g)out.set(id,g={t:empty(),rounds:new Set(),dates:new Set(),eligibleDays:new Map(),held:0,positive:0});
    add(g.t,d);g.rounds.add(d.round);g.dates.add(d.date);
    if (d.exposure>0) {
      g.held++; if(d.industry+d.stock>0)g.positive++;
      let sum=g.eligibleDays.get(d.date);if(!sum)g.eligibleDays.set(d.date,sum={exposure:0,excess:0});
      sum.exposure+=d.exposure;sum.excess+=d.industry+d.stock;
    }
  }
  return Object.fromEntries([...out].map(([k,g])=> {
    let equalDay=0,upDays=0;for(const v of g.eligibleDays.values()){equalDay+=1e4*v.excess/v.exposure;if(v.excess>0)upDays++;}
    return [k,{rounds:g.rounds.size,dates:g.dates.size,eligibleDates:g.eligibleDays.size,heldStockDays:g.held,beatIndexStockDays:g.positive,
      equalDayExcessBps:g.eligibleDays.size?round2(equalDay/g.eligibleDays.size):null,
      beatIndexDays:upDays,...publicTotals(g.t)}];
  }));
}
function scope(rows) {
  return {rounds:rows.length,buy:round2(rows.reduce((s,r)=>s+r.buy,0)),pnl:round2(rows.reduce((s,r)=>s+r.pnl,0)),
          fills:rows.reduce((s,r)=>s+r.n,0)};
}
function pairedRelative(list) {
  const days = new Map();
  for (const row of list) {
    if (!row.exposure) continue;
    const group = row.relative === '行业强 / 个股强' ? 'strong' : row.relative === '行业弱或平 / 个股弱或平' ? 'weak' : '';
    if (!group) continue;
    let d=days.get(row.date);
    if(!d) days.set(row.date,d={});
    if(!d[group]) d[group]={cap:0,excess:0};
    d[group].cap+=row.exposure;
    d[group].excess+=row.industry+row.stock;
  }
  const pairs=[...days.values()].filter(d=>d.strong&&d.weak);
  let strong=0,weak=0,strongAhead=0;
  for(const d of pairs){
    const a=d.strong.excess/d.strong.cap,b=d.weak.excess/d.weak.cap;
    strong+=a;weak+=b;if(a>b)strongAhead++;
  }
  return {simultaneousDates:pairs.length,strongAheadDates:strongAhead,
    strongExcessBps:bp(strong,pairs.length),weakExcessBps:bp(weak,pairs.length),differenceBps:bp(strong-weak,pairs.length)};
}
const failureGroups={};
for(const reason of new Set(unmatched.map(r=>r.reason))) failureGroups[reason]=scope(unmatched.filter(r=>r.reason===reason));
const suspended=[];
for(const r of unmatched.filter(r=>suspensions[r.code] && r.reason==='轮内标的或指数缺交易日')) {
  const calc=attribution(r,true);
  if(!calc.reason && !calc.gap) suspended.push({r,t:calc.total,sector:calc.sector,benchmarks:calc.benchmarks});
}
function marketComparison(entries) {
  const t=aggregate(entries);
  const index={};
  for(const code of Object.keys(panel.market)) {
    const valid=entries.every(x=>x.benchmarks[code]!==null);
    const amount=valid?entries.reduce((s,e)=>s+e.benchmarks[code],0):null;
    index[code]={benchmark:valid?round2(amount):null,holdingMinusBenchmark:valid?round2(t.closeToClose-amount):null};
  }
  return {rounds:t.rounds,fills:t.buyFills+t.sellFills,exposure:t.exposure,pnl:t.pnl,
    closeToClose:t.closeToClose,buyAtClose:t.buyAtClose,sellAtClose:t.sellAtClose,index};
}
const allMarketEntries=[...marketOnly,...suspended];
const marketAllYears=Object.fromEntries(['全部','2024','2025','2026'].map(year=>[year,
  marketComparison(allMarketEntries.filter(e=>year==='全部'||e.r.end.startsWith(year)))]));
const yearly={},relativeByYear={},regimeByYear={},pairedRelativeByYear={};
for(const yr of ['全部','2024','2025','2026','2024–2025']) {
  const sub=lines.filter(d=>yr==='全部'||(yr==='2024–2025'?d.date<'2026':d.date.startsWith(yr)));
  relativeByYear[yr]=aggregateDays(sub.filter(d=>d.exposure>0),d=>d.relative||'无法核对五日');
  regimeByYear[yr]=aggregateDays(sub.filter(d=>d.exposure>0),d=>d.marketDay>=1?'大盘涨至少1%':d.marketDay<=-1?'大盘跌至少1%':'其余');
  pairedRelativeByYear[yr] = pairedRelative(sub);
  yearly[yr]=aggregateDays(sub,d=>'all').all;
}
const result={source:'普通已闭合A股轮次；同持仓同交易日的昨收资本敞口。计算实际成交价差，忽略税费股息。',
  dateRange:dates.length?[dates[0],dates.at(-1)]:null,
  input:scope(rounds), matched:aggregate(results), marketOnly:scope(marketOnly.map(s=>s.r)),
  marketAllYears,
  marketOnlyBenchmark:round2(marketOnly.reduce((s,e)=>s+e.t.market,0)),
  missing:failureGroups, suspensionSensitivity:{method:'仅限公告确认停牌区间，停牌日逐日用最近实际收盘估值，复牌后恢复真实行情。与主表不同之处单列。',notices:suspensions,
    recovered:aggregate(suspended),includingFrozen:aggregate([...results,...suspended]),withIndexOnly:scope([...marketOnly,...suspended].map(e=>e.r)),
    annualWithFrozen:grouped([...results,...suspended],e=>e.r.end.slice(0,4))},
  byExitYear:grouped(results,e=>e.r.end.slice(0,4)), byPnlYear:yearly,prior5Relative:relativeByYear,
  marketRegime:regimeByYear,pairedRelativeByYear,bySector:grouped(results,e=>e.sector),
  byYearSector:grouped(results,e=>e.r.end.slice(0,4)+' '+e.sector),
  byStock:grouped(results,e=>e.r.code+' '+e.r.name),
  byYearStock:grouped(results,e=>e.r.end.slice(0,4)+' '+e.r.code+' '+e.r.name),
  byDownAdd:grouped(results,e=>e.r.end.slice(0,4)+' '+(e.r.downAdd?'下跌后加买':'其余')),
  drawdownWindow:aggregateDays(lines.filter(d=>d.date>'2026-05-26'&&d.date<='2026-11-25'),d=>'all').all,
  priceAdjustmentDays:lines.filter(d=>d.unusuallyAdjusted).length,
  benchmark:'沪深300收盘对收盘，不含费用；同行为同日其他行业成员日涨跌等权。'};
fs.mkdirSync(output,{recursive:true});
fs.writeFileSync(path.join(output,'持仓与大盘行业归因.json'),JSON.stringify(result,null,2),{mode:0o600});
function csv(file, headings, rows) {
  const escape=x=>'"'+String(x??'').replaceAll('"','""')+'"';
  fs.writeFileSync(path.join(output,file),'\uFEFF'+[headings,...rows].map(row=>row.map(escape).join(',')).join('\r\n'),{mode:0o600});
}
csv('完整轮次归因.csv',['代码','名称','行业','建仓日','清仓日','成交笔数','下补组','累计买额','成交毛盈亏','昨收敞口元日',
    '同敞口沪深300','行业减沪深300','个股减行业','价格口径差','买入价到收盘','卖出价对收盘','缺口'],
  [...results.map(({r,t,sector})=>[r.code,r.name,sector,r.start,r.end,r.n,r.downAdd?'是':'否',r.buy,r.pnl,round2(t.exposure),
    ...blocks.map(k=>round2(t[k])),'']),...unmatched.map(r=>[r.code,r.name,'',r.start,r.end,r.n,r.downAdd?'是':'否',r.buy,r.pnl,'','','','','','','',r.reason])]);
const daily=aggregateDays(lines,d=>d.date);
csv('逐日敞口归因.csv',['日期','持仓股票日数','昨收敞口元','同敞口沪深300','行业减沪深300','个股减行业','价格口径差','买入价到收盘','卖出价对收盘','成交毛损益'],
  Object.keys(daily).sort().map(d=>[d,daily[d].heldStockDays,daily[d].exposure,...blocks.map(k=>daily[d][k]),daily[d].pnl]));
console.log(JSON.stringify({input:result.input,matched:result.matched,missing:failureGroups}));
