// Run locally with the dated closing share counts and the matching trade export.
// node tools/audit-ledger-loss.mjs flows.json closing.json [private-result.json]
import fs from 'node:fs';

const [flowPath, positionsPath, output] = process.argv.slice(2);
if (!flowPath || !positionsPath) throw Error('Expected flows.json and closing.json');
const flows = JSON.parse(fs.readFileSync(flowPath));
const closing = JSON.parse(fs.readFileSync(positionsPath));
const through=closing.asOf??closing.asFetched;
const closingRows=closing.positions??closing.holdings?.map(p=>({code:p.stockCode,quantity:Number(p.holdQuantity)}));
if (closing.complete !== true || !Array.isArray(closingRows) || !/^\d{4}-\d\d-\d\d$/.test(through))
  throw Error('Use a complete, dated closing share position snapshot');

const share = code => /^(?:6\d{5}|(?:00|30)\d{4}|[48]\d{5}|920\d{3})$/.test(code);
const num = value => value == null || String(value).trim() === '' ? NaN : Number(value);
const round = n => Math.round(n * 100) / 100;
const sides = new Map([['买入','B'],['卖出','S'],['证券买入','B'],['证券卖出','S'],['股票买入','B'],['股票卖出','S']]);
const positions = new Map();
for (const p of closingRows) {
  if (!share(p.code)) continue;
  if (positions.has(p.code) || !Number.isSafeInteger(p.quantity) || p.quantity < 0) throw Error('Invalid closing position');
  positions.set(p.code,p.quantity);
}
const dates = flows.map(f=>f.entryDate).sort();
if (dates.at(-1) > through) throw Error('Closing snapshot precedes last trade');

const stocks = new Map(), ops = {}, other = {}, excluded = [], rounds = [];
let tradeCount=0, purchaseGross=0, saleGross=0, inputFees=0, inputFeeCount=0, grossMatch=0, grossDiff=0;
for (const f of flows) {
  const {stockCode:code,entryDate:day,opName:op} = f;
  if (!share(code)) continue;
  let s = stocks.get(code);
  if (!s) {s={code,name:f.stockName,days:new Map(),issue:'',trades:0}; stocks.set(code,s);}
  const side = sides.get(op);
  ops[op] = (ops[op]||0)+1;
  if (!side) {
    other[op] = (other[op]||0)+1;
    if (!/股息|股利|派息|红利|缴税|补税/.test(op) || /股息入股|送股|转股|送转|红股|红利再投/.test(op))
      s.issue = '涉及非买卖股份变动或未识别业务';
    continue;
  }
  const qty = Math.abs(num(f.entryCount)), price = num(f.entryPrice);
  if (!Number.isSafeInteger(qty) || !(qty > 0 && price > 0) || !/^\d{4}-\d{2}-\d{2}$/.test(day)
      || !['','true','1','有效'].includes(String(f.valid??'').toLowerCase())
      || !['','false','0','否'].includes(String(f.future??'').toLowerCase())) {
    s.issue = '数量、价格、日期或有效状态无法核实';
    continue;
  }
  const recorded = Math.abs(num(f.entryMoney)), fee=num(f.feeTotal);
  const roundedFill = Math.round(price*qty*100)/100;
  if (Number.isFinite(recorded)) {
    const diff=Math.abs(recorded-roundedFill);
    if (diff<0.011) grossMatch++;
    grossDiff+=diff;
  }
  // Prefer reported turnover when it agrees with the possibly rounded price to half a fen per share.
  if (Number.isFinite(recorded) && Math.abs(recorded-roundedFill)>0.011+qty*0.005) {
    s.issue='成交金额与价量不符'; continue;
  }
  const gross=Math.round((Number.isFinite(recorded) && recorded>0 ? recorded : roundedFill)*100);
  if (Number.isFinite(fee)) {inputFees+=fee;inputFeeCount++;}
  tradeCount++;s.trades++;
  if (side==='B') purchaseGross+=gross; else saleGross+=gross;
  if (!s.days.has(day)) s.days.set(day,{day,B:0,S:0,b:0,s:0,fees:0,nfees:0,n:0});
  const d=s.days.get(day);
  d[side]+=qty;d[side.toLowerCase()]+=gross;d.n++;
  if (Number.isFinite(fee)) { d.fees+=fee; d.nfees++; }
}
const median = a => {
  if(!a.length)return null;
  const xs=[...a].sort((x,y)=>x-y),i=Math.floor(xs.length/2);
  return xs.length%2 ? xs[i] : (xs[i-1]+xs[i])/2;
};
const diffDays = (a,b) => Math.round((Date.parse(b)-Date.parse(a))/86400000);
function blank(s, day) {
  return {code:s.code,name:s.name,start:day,end:'',n:0,qty:0,buy:0,sell:0,fees:0,nfees:0,
    buyDays:0,sellDays:0,mixedDays:0,downAdd:false,upAdd:false,flatAdd:false,extremeAddDiscount:0};
}
let skippedStartFills=0,skippedEndFills=0,missingPositionFills=0;
for(const s of stocks.values()) {
  if (!s.days.size) continue;
  const days=[...s.days.values()].sort((a,b)=>a.day.localeCompare(b.day));
  const endPos=positions.get(s.code)||0;
  const startPos=days.reduce((q,d)=>q+d.S-d.B,endPos);
  let sanity=startPos;
  if (sanity<0) s.issue ||= '反推期初股数为负';
  for (const d of days) { sanity+=d.B-d.S; if (sanity<0) s.issue ||= '历史中出现负日终持仓'; }
  if (s.issue) {excluded.push({code:s.code,name:s.name,reason:s.issue,trades:s.trades});missingPositionFills+=s.trades;continue;}
  let holding=startPos, r=null;
  for (const d of days) {
    if (holding===0 && r===null) r=blank(s,d.day);
    if (r) {
      // Only identify additions before any prior sale, on a buy-only day of a later session.
      if (r.buyDays && !r.sellDays && !d.S && d.B && holding>0) {
        const prior=r.buy/r.qty, add=d.b/d.B, delta=100*(add/prior-1);
        r.extremeAddDiscount=Math.min(r.extremeAddDiscount,delta);
        if (delta < -0.001) r.downAdd=true;
        else if (delta > 0.001) r.upAdd=true;
        else r.flatAdd=true;
      }
      r.n+=d.n;r.qty+=d.B;r.buy+=d.b;r.sell+=d.s;r.fees+=d.fees;r.nfees+=d.nfees;
      r.buyDays+=Number(d.B>0);r.sellDays+=Number(d.S>0);r.mixedDays+=Number(d.B>0&&d.S>0);
    } else skippedStartFills+=d.n;
    holding+=d.B-d.S;
    if (r && holding===0) {
      r.end=d.day;r.days=diffDays(r.start,r.end);r.fees=round(r.fees);
      r.buy/=100;r.sell/=100;r.pnl=round(r.sell-r.buy);r.ret=100*r.pnl/r.buy;
      rounds.push(r);r=null;
    }
  }
  if (r) skippedEndFills+=r.n;
}
function summarize(rs) {
  const win=rs.filter(r=>r.pnl>0),loss=rs.filter(r=>r.pnl<0);
  const sum=(xs,k)=>round(xs.reduce((a,r)=>a+r[k],0));
  return {rounds:rs.length,fills:sum(rs,'n'),buy:sum(rs,'buy'),pnl:sum(rs,'pnl'),gain:sum(win,'pnl'),loss:sum(loss,'pnl'),
    wins:win.length,losses:loss.length,flat:rs.length-win.length-loss.length,winPct:rs.length?round(100*win.length/rs.length):null,
    medPnl:rs.length?round(median(rs.map(r=>r.pnl))):null,meanWin:win.length?round(sum(win,'pnl')/win.length):null,
    meanLoss:loss.length?round(sum(loss,'pnl')/loss.length):null,fees:sum(rs,'fees'),feeRows:sum(rs,'nfees')};
}
function split(rs,key) {
  const m=new Map();
  for(const r of rs) {const k=key(r);if(!m.has(k))m.set(k,[]);m.get(k).push(r);}
  return Object.fromEntries([...m].map(([k,v])=>[k,summarize(v)]));
}
function describe(rs) {
  const byStock=split(rs,r=>r.code+' '+r.name);
  const ranked=Object.entries(byStock).sort((a,b)=>a[1].pnl-b[1].pnl);
  const byRepeats=split(rs,r=>{const n=byStock[r.code+' '+r.name].rounds;return n===1?'1':n<=3?'2-3':'4+';});
  return {all:summarize(rs),duration:split(rs,r=>r.days<=1?'0-1':r.days<=3?'2-3':r.days<=7?'4-7':r.days<=20?'8-20':'21+'),
    additions:split(rs,r=>r.downAdd?'down':r.upAdd?'up':r.flatAdd?'flat':'no qualifying add'),purchaseDays:split(rs,r=>r.buyDays===1?'1':r.buyDays<=3?'2-3':'4+'),
    byRepeats, worst:ranked.slice(0,10),best:ranked.slice(-5).reverse(),stockCount:ranked.length,
    worstRounds:[...rs].sort((a,b)=>a.pnl-b.pnl).slice(0,8),bestRounds:[...rs].sort((a,b)=>b.pnl-a.pnl).slice(0,4),
    holdMean:{winning:median(rs.filter(r=>r.pnl>0).map(r=>r.days)),losing:median(rs.filter(r=>r.pnl<0).map(r=>r.days))}};
}
if (tradeCount!==summarize(rounds).fills+skippedStartFills+skippedEndFills+missingPositionFills)
  throw Error('Fill reconciliation failed');
const result={scope:{start:dates[0],end:dates.at(-1),asOf:through,flows:flows.length,tradeCount,ops,other,
  purchaseGross:purchaseGross/100,saleGross:saleGross/100,grossMatch,grossDiff:round(grossDiff),inputFees:round(inputFees),inputFeeCount,
  skippedStartFills,skippedEndFills,missingPositionFills,excluded,unrepresentedPositions:[...positions.keys()].filter(c=>!stocks.has(c))},
  lifetime:describe(rounds),byExitYear:split(rounds,r=>r.end.slice(0,4)),byExitMonth:split(rounds,r=>r.end.slice(0,7)),
  lastYear:describe(rounds.filter(r=>r.end.startsWith(dates.at(-1).slice(0,4)))),
  rounds};
if (output) fs.writeFileSync(output,JSON.stringify(result),{mode:0o600});
else console.log(JSON.stringify({...result,rounds:undefined},null,2));
