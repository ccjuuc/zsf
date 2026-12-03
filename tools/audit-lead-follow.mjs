// End-of-day proxy only. The formation rules use no next-day prices.
import {history, roster} from './audit-linkage-data.mjs';

const records = await history();
const benchmark = records.get('zs_000300');
const days = Object.keys(benchmark).sort();
const industries = roster.industries.map(([, , codes]) => codes
  .filter(code => /^(60|68|00|30)\d{4}$/.test(code))
  .map(code => records.get('cn_' + code)));
const mean = values => values.reduce((a,b) => a+b, 0) / values.length;

function compounded(series, dates) {
  if (!dates.every(d => Number.isFinite(series[d]))) return NaN;
  return (dates.reduce((n,d) => n * (1 + series[d]/100), 1) - 1) * 100;
}

function outcomes(group, date, future) {
  const market = compounded(benchmark, future);
  let valid = 0, up = 0, returned = 0, lagged = 0;
  for (const member of group) {
    const change = compounded(member, future);
    if (!Number.isFinite(change)) continue;
    valid++;
    if (change > 0) up++;
    if ((1+member[date]/100)*(1+change/100) <= 1 + 1e-10) returned++;
    if (change < market - 1e-10) lagged++;
  }
  if (!valid) throw Error('no forward observations');
  return {valid, missing: group.length-valid, up:up/valid, returned:returned/valid, lagged:lagged/valid};
}

const events = [];
for (let i=0; i+5 < days.length; i++) {
  const day = days[i], index = benchmark[day];
  if (index < 1) continue;
  const groups = {lead:[], follow:[], positive:[]};
  for (const peers of industries) {
    const traded = peers.filter(stock => Number.isFinite(stock[day]));
    if (traded.length < 6 || traded.length * 3 < peers.length * 2) continue;
    const sum = traded.reduce((n, stock) => n + stock[day], 0);
    for (const stock of traded) {
      const pct = stock[day];
      if (pct <= 0) continue;
      const industry = (sum - pct) / (traded.length - 1);
      groups.positive.push(stock);
      if (pct >= Math.max(index, industry) + 1 - 1e-10) groups.lead.push(stock);
      if (pct <= Math.min(index, industry) - 1 + 1e-10) groups.follow.push(stock);
    }
  }
  if (!groups.lead.length || !groups.follow.length) continue;
  const result = {};
  for (const [name, members] of Object.entries(groups)) {
    result[name] = {};
    for (const h of [1,5]) result[name][h] = outcomes(members,day,days.slice(i+1,i+1+h));
  }
  events.push({day,result});
}
const output = {start:days[0],end:days.at(-1),events:events.length,first:events[0].day,last:events.at(-1).day,groups:{}};
for (const name of ['lead','follow','positive']) {
  const group = output.groups[name] = {};
  for (const h of [1,5]) {
    const rows = events.map(e => e.result[name][h]);
    group[h] = {valid:rows.reduce((n,r)=>n+r.valid,0),missing:rows.reduce((n,r)=>n+r.missing,0)};
    for (const key of ['up','returned','lagged']) group[h][key] = Number((100*mean(rows.map(r=>r[key]))).toFixed(2));
  }
}
console.log(JSON.stringify(output,null,2));
