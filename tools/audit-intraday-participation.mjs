import assert from 'node:assert/strict';
import {readFile,writeFile} from 'node:fs/promises';

const file = new URL('../research/同刻量比回放-2026-11-30.json',import.meta.url);
const dates = ['20261124','20261125','20261126','20261127','20261130'];
const stocks = {sh600008:'首创环保',sh601228:'广州港',sh601880:'辽港股份',sh600000:'浦发银行',sz000001:'平安银行'};
const times = [600,660,810];
const clock = m => String(Math.floor(m/60)).padStart(2,'0') + ':' + String(m%60).padStart(2,'0');
const endpoint = code => 'https://web.ifzq.gtimg.cn/appstock/app/day/query?code='+code;
const round = n => Number(n.toFixed(6));

function verify(row) {
  assert.equal(row.date,dates.at(-1));
  assert.equal(row.name,stocks[row.symbol]);
  assert.equal(row.source,endpoint(row.symbol));
  const minute=times.find(m=>clock(m)===row.decisionTime);
  assert(minute!==undefined);
  const end=5*Math.floor((minute-1)/5);
  assert.equal(row.lastIncludedMinute,clock(end));
  assert.equal(row.firstIncludedMinute,clock(end-4));
  assert.equal(row.baselineMinute,clock(end-5));
  assert.equal(row.outcomeTime,clock(minute+30));
  assert.equal(row.references.length,4);
  assert.deepEqual(row.references.map(r=>r.date),dates.slice(0,-1));
  const lots = bars => {
    assert.equal(bars.length,6);
    assert(bars.every((v,i)=>Number.isSafeInteger(v) && v>=0 && (!i || v>=bars[i-1])));
    return bars[5]-bars[0];
  };
  const volumes = row.references.map(r => lots(r.cumulativeLots));
  assert(volumes.every(n=>n>0));
  const current = lots(row.cumulativeLots), mean = volumes.reduce((a,b)=>a+b)/4;
  assert.equal(row.slotLots,current);
  assert.equal(row.slotRatio,round(current/mean));
  assert(row.priceAtDecision>0 && row.priceAtPlus30m>0);
  assert.equal(row.next30mPct,round((row.priceAtPlus30m/row.priceAtDecision-1)*100));
}

async function load(symbol) {
  const response = await fetch(endpoint(symbol),{signal:AbortSignal.timeout(8500)});
  assert(response.ok);
  const body = await response.json(), payload = body.data?.[symbol];
  assert.equal(body.code,0);
  assert.equal(payload.qt[symbol][2],symbol.slice(2));
  const sessions = new Map();
  for (const d of payload.data) {
    const rows = new Map();
    for (const line of d.data) {
      const [hhmm,price,lots,amount] = line.trim().split(/\s+/);
      const m=Number(hhmm.slice(0,2))*60+Number(hhmm.slice(2));
      rows.set(m,{price:Number(price),lots:Number(lots),amount:Number(amount)});
    }
    sessions.set(d.date,rows);
  }
  assert(dates.every(date=>sessions.has(date)),'腾讯五日窗口已滚动。用 --verify 离线复核冻结的原始观测。');
  const day = sessions.get(dates.at(-1));
  // At 09:30 the price, cumulative amount and cumulative reported lots identify the 100-share unit.
  const first = day.get(570);
  assert(first.lots>0 && Math.abs(first.amount/(first.lots*first.price)-100)<1);
  return times.map(minute=>{
    const end=5*Math.floor((minute-1)/5), start=end-5;
    assert(day.has(end+1) && day.has(minute));
    const tape=date => Array.from({length:6},(_,i)=>sessions.get(date).get(start+i).lots);
    const cumulativeLots=tape(dates.at(-1)), references=dates.slice(0,-1).map(date=>({date,cumulativeLots:tape(date)}));
    const slotLots=cumulativeLots[5]-cumulativeLots[0];
    const mean=references.reduce((sum,r)=>sum+r.cumulativeLots[5]-r.cumulativeLots[0],0)/references.length;
    const priceAtDecision=day.get(minute).price,priceAtPlus30m=day.get(minute+30).price;
    const row={symbol,name:stocks[symbol],source:endpoint(symbol),date:dates.at(-1),decisionTime:clock(minute),
      baselineMinute:clock(start),firstIncludedMinute:clock(start+1),lastIncludedMinute:clock(end),outcomeTime:clock(minute+30),
      cumulativeLots,slotLots,references,slotRatio:round(slotLots/mean),priceAtDecision,priceAtPlus30m,
      next30mPct:round((priceAtPlus30m/priceAtDecision-1)*100)};
    verify(row);
    return row;
  });
}

const frozen = process.argv.includes('--verify');
const data = frozen ? JSON.parse(await readFile(file,'utf8')) : {
  date:'2026-11-30',timezone:'Asia/Shanghai',referenceDates:dates.slice(0,-1),
  method:'腾讯累计成交量单位为手（每手100股）。按 App 读数时刻取最后一个已有后续分钟的完整5分钟窗。10:00读取09:51至09:55，以09:50为累计量基数。对照前4个交易日同窗均量。后30分钟涨跌用读数时刻到30分钟后的价格计算。',
  coverage:'5只预先列明的股票各3个固定时点。单日观测存在相关性，未模拟真实成交或验证长期收益。',
  observations:(await Promise.all(Object.keys(stocks).map(load))).flat(),
};
assert.equal(data.observations.length,15);
assert.equal(new Set(data.observations.map(r=>r.symbol+'/'+r.decisionTime)).size,15);
data.observations.forEach(verify);
if (!frozen) await writeFile(file,JSON.stringify(data,null,2)+'\n');
const high=data.observations.filter(r=>r.slotRatio>=1);
console.log(JSON.stringify({total:data.observations.length,atLeastOne:high.length,up:high.filter(r=>r.next30mPct>0).length,
  flat:high.filter(r=>r.next30mPct===0).length,down:high.filter(r=>r.next30mPct<0).length}));
