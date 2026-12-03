// Inspect position-size and first averaging-down decisions in completed ordinary stock holding cycles.
// node tools/ledger-position-risk.mjs <private ledger directory> <market panel.json> <private result.json>
import fs from 'node:fs';
import {join} from 'node:path';
import {peer} from './ledger-market-data.mjs';
const [dir,panelPath,outPath]=process.argv.slice(2);
const read=p=>JSON.parse(fs.readFileSync(p)), rounds=read(join(dir,'attribution.json')).rounds,
  flows=read(join(dir,'flows.json')), pnl=read(join(dir,'pnl.json')).netValueTrend, panel=read(panelPath);
const ci=new Map(panel.dates.map((d,i)=>[d,i]));
const nav=new Map(pnl.map(x=>[x.time.replace(/^(....)(..)(..)$/,'$1-$2-$3'),x]));
const cash=new Map();
for(const x of flows) {
  if(!['买入','卖出'].includes(x.opName))continue;
  const key=x.stockCode+x.entryDate;
  const d=cash.get(key)??{b:0,s:0,amt:0,sale:0};
  const q=+x.entryCount;
  if(x.opName==='买入'){d.b+=q;d.amt+=Math.round((+x.entryMoney)*100)/100;}
  else {d.s+=q;d.sale+=Math.round((+x.entryMoney)*100)/100;}
  cash.set(key,d);
}
const legacy=n=>n<0?-1:n===0?0:1;
const stats=rs=>{
  const med=a=>{const v=a.filter(Number.isFinite).sort((x,y)=>x-y);if(!v.length)return null;const h=v.length>>1;return v.length%2?v[h]:(v[h-1]+v[h])/2;};
  const sum=a=>a.reduce((s,x)=>s+x,0), ret=rs.map(x=>x.forward5).filter(Number.isFinite);
  return {n:rs.length,pnl:sum(rs.map(r=>r.pnl)),wins:rs.filter(r=>r.pnl>0).length,medianRoundPct:med(rs.map(r=>r.ret)),
    meanRoundPct:rs.length?sum(rs.map(r=>r.ret))/rs.length:null,weightedRoundPct:rs.length?sum(rs.map(r=>r.pnl))/sum(rs.map(r=>r.buy))*100:null,
    medianEntryPct:med(rs.map(r=>r.initialPct)),medianAddAfterPct:med(rs.map(r=>r.newPct)),
    medianAddedPct:med(rs.map(r=>r.newPct-r.oldPct)),post5N:ret.length,
    post5Median:med(ret),post5Mean:ret.length?sum(ret)/ret.length:null,post5Up:ret.filter(x=>x>0).length};
};
function capital(i) {
  const d=nav.get(panel.dates[i]),p=nav.get(panel.dates[i-1]);
  if(!(d&&p&&p.netAsset>0&&Number.isFinite(d.dailyProfitLoss)))return null;
  // Omit material cash-movement days so previous-close assets do not misstate the capital actually available.
  const cashChange=d.netAsset-p.netAsset-d.dailyProfitLoss;
  return Math.abs(cashChange)<=Math.max(5,p.netAsset*0.0005)?p.netAsset:null;
}
function period(i,n,getter) {
  if(i-n<0)return null;
  let growth=1;
  for(let j=i-n;j<i;j++){const pct=getter(panel.dates[j]);if(!Number.isFinite(pct))return null;growth*=1+pct/100;}
  return (growth-1)*100;
}
const result=[];
for(const r of rounds) {
  let units=0, buys=0,firstSale=false, add=null,initialPct=null;
  const stock=panel.stocks[r.code];
  for(let i=ci.get(r.start);i<=ci.get(r.end);i++) {
    const date=panel.dates[i], day=cash.get(r.code+date);
    if(!day)continue;
    const a=capital(i),price=day.b?day.amt/day.b:null;
    if(date===r.start&&!day.s&&day.b&&a)initialPct=100*day.amt/a;
    if(!add&&!firstSale&&units>0&&day.b&&!day.s&&100*(price/(buys/units)-1)<-.001) {
      const mk=period(i,5,d=>panel.market['000300'][d]?.[0]);
      const sector5=period(i,5,d=>peer(panel,r.code,d)?.ret);
      const stock5=period(i,5,d=>stock?.bars[d]?.[0]);
      const usable=[mk,sector5,stock5].every(Number.isFinite), ahead=panel.dates.slice(i+1,i+6);
      let move=stock?.bars[date]?.[2]/price;
      if(ahead.length!==5 || ahead.some(d=>!stock?.bars[d]))move=NaN;
      else for(const d of ahead)move*=1+stock.bars[d][0]/100;
      add={date, oldPct:a?100*units*price/a:null, newPct:a?100*(units+day.b)*price/a:null,price,
        market5:mk,sector5,stock5,side:usable?[legacy(sector5-mk),legacy(stock5-sector5)]:null,
        forward5:Number.isFinite(move)?100*(move-1):null};
    }
    firstSale ||= day.s>0;
    units+=day.b-day.s;buys+=day.amt;
  }
  if(units!==0||Boolean(add)!==r.downAdd)throw Error('round does not reconcile '+r.code);
  result.push({code:r.code,start:r.start,end:r.end,pnl:r.pnl,buy:r.buy,ret:r.ret,initialPct,...(add||{})});
}
const cut='2026-01-01', overall={};
for(const [w,start,end] of [['full','','9999'],['early','','2025-12-31'],['late',cut,'9999']]) {
  const entries=result.filter(r=>r.start>=start&&r.start<=end),addons=result.filter(r=>r.date&&r.date>=start&&r.date<=end);
  const riskBands={};for(const [lo,hi] of [[0,10],[10,25],[25,50],[50,Infinity]]){
    riskBands[lo]={initial:stats(entries.filter(r=>r.initialPct!==null&&r.initialPct>=lo&&r.initialPct<hi)),
      afterAdd:stats(addons.filter(r=>r.newPct!==null&&r.newPct>=lo&&r.newPct<hi))};
  }
  const recentStrength={};
  for(const [label,test] of [['bothWeak',x=>x[0]<0&&x[1]<0],['bothStrong',x=>x[0]>0&&x[1]>0],['mixed',x=>x[0]*x[1]<=0],['known',()=>true]])
    recentStrength[label]=stats(addons.filter(r=>r.side&&test(r.side)));
  overall[w]={entries:stats(entries),addons:stats(addons),riskBands,recentStrength,
    addsWithSizes:addons.filter(r=>Number.isFinite(r.newPct)).length,
    initialSizes:entries.filter(r=>Number.isFinite(r.initialPct)).length};
}
fs.writeFileSync(outPath,JSON.stringify({overall,events:result,asOf:panel.dates.at(-1),
  units:'Returns and account shares in percentage points; gross completed-cycle yuan. Groups split by entry or add date.'}));
