import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import * as XLSX from 'xlsx/xlsx.mjs';
import { getHistoryContext, getMarketContext } from './context.mjs';

function quote(symbol, stamp, price = '12.30') {
  const cols = Array(35).fill('');
  Object.assign(cols, { 0: '1', 1: 'Test', 2: symbol.slice(2), 3: price, 4: '12', 30: stamp });
  return 'v_' + symbol + '="' + cols.join('~') + '";';
}
function readQuote(stamp, now, index = true, price = '12.30') {
  return getMarketContext('600000', { now: Date.parse(now + '+08:00'),
    fetchImpl: async () => new Response(quote('sh600000', stamp, price) + (index ? quote('sh000001', stamp) : '')) });
}
test('market snapshots have source, China time, previous close and independent benchmark timestamps', async () => {
  const m = await readQuote('20260415101102', '2026-04-15T10:12:00');
  assert.equal(m.usableForCurrentMarket, true);
  assert.equal(m.relativeToBenchmarkPct, 0);
  assert.equal(m.benchmark.freshness, '盘中快照');
  assert.equal(m.asOf, '2026-04-15T10:11:02+08:00');
  assert.deepEqual([m.last, m.previousClose, m.changePct], [12.3, 12, 2.5]);
  assert.match(m.sourceUrl, /^https:\/\/gu\.qq\.com\//);
});
test('paired screening uses a dated price ratio and omits absent benchmarks', async () => {
  const compared = await readQuote('20260415101102', '2026-04-15T10:12:00', true, '12.60');
  assert.equal(compared.relativeToBenchmarkPct, 2.439);
  const alone = await readQuote('20260415101102', '2026-04-15T10:12:00', false);
  assert.equal(alone.relativeToBenchmarkPct, undefined);
});
test('stale, lunch, close and prior-day quotes remain separately labelled; absent benchmark is disclosed', async () => {
  for (const [stamp, now, label, required] of [
    ['20260415102101','2026-04-15T10:31:00','较早快照',true],
    ['20260415113003','2026-04-15T12:10:00','午间快照',false],
    ['20260415150003','2026-04-15T16:10:00','收盘后快照',false],
    ['20260415150003','2026-04-16T10:32:00','往日快照',true],
    ['20260417150003','2026-04-18T10:32:00','往日快照',false],
  ]) {
    const m = await readQuote(stamp, now, false);
    assert.deepEqual([m.usableForCurrentMarket, m.freshness, m.requiresFreshQuote], [false, label, required]);
    assert.equal(m.benchmark, null);
    assert.ok(m.warnings.length >= 2);
  }
});
test('future dates, broken feed and invalid security cannot be interpreted as current quote', async () => {
  await assert.rejects(readQuote('20260415110300', '2026-04-15T10:30:00'), /时钟/);
  await assert.rejects(readQuote('20260230101010', '2026-04-15T10:30:00'), /时钟/);
  await assert.rejects(readQuote('20260415102100', '2026-04-15T10:30:00', true, '0'), /股票/);
  await assert.rejects(getMarketContext('sh&bad'), /代码/);
  await assert.rejects(getMarketContext('600000', {fetchImpl: async () => new Response('', {status: 503})}), /网络/);
});
test('auction, lunch, long holiday and reopening snapshots retain their own trading phase', async () => {
  for (const [stamp, now, label] of [
    ['20261125092000','2026-11-25T09:20:10','开盘集合竞价快照'],
    ['20261125092500','2026-11-25T09:29:59','开盘集合竞价后快照'],
    ['20261125145800','2026-11-25T14:58:10','收盘集合竞价快照'],
    ['20261125113000','2026-11-25T12:35:00','午间快照'],
    ['20260213150000','2026-02-23T10:20:00','往日快照'],
  ]) {
    const m = await readQuote(stamp, now);
    assert.deepEqual([m.freshness, m.usableForReview, m.usableForCurrentMarket, m.benchmark?.freshness],
      [label, true, false, label]);
  }
  for (const [stamp, now] of [
    ['20261125092959','2026-11-25T09:30:10'], ['20261125125959','2026-11-25T13:00:10'],
    ['20261125145659','2026-11-25T14:57:05'], ['20261125145959','2026-11-25T15:00:10'],
    ['20261124150000','2026-11-25T12:00:00'], ['20260212150000','2026-02-23T10:20:00'],
  ]) assert.equal((await readQuote(stamp, now)).usableForReview, false);
  await assert.rejects(readQuote('20260223102000', '2026-02-23T10:20:10'), /时间戳/);
});
test('a benchmark from another session, auction or out-of-sync timestamp is omitted', async () => {
  for (const other of ['20261124150001','20261125145959','20261125150302']) {
    const m = await getMarketContext('600000', {now:Date.parse('2026-11-25T16:05:00+08:00'),
      fetchImpl:async () => new Response(quote('sh600000','20261125150001') + quote('sh000001',other))});
    assert.equal(m.benchmark, null);
  }
});

const header = ['成交日期','成交时间','证券代码','买卖标志','成交价格','成交数量','成交编号','资金账号'];
async function files(t, entries) {
  const dir = await mkdtemp(join(tmpdir(), 'trade-context-'));
  t.after(() => rm(dir, {recursive:true, force:true}));
  for (const [name, data] of Object.entries(entries)) await writeFile(join(dir, name), data);
  return dir;
}
test('escaped CSV fields, Excel string code, distinct fills, duplicate ids, notes and sensitive fields', async t => {
  const csv = header.join(',') + '\r\n' + [
    '2026-04-14,10:10:01,"=""000001""",证券买入,10.2,"1,200",101,private-account',
    '20260415,101001,000001,证券卖出,11,-500,102,private-account',
    '2026/4/15,10:20:00,000001,证券买入,10.7,200,103,private-account',
    '2026/4/15,10:20:00,000001,证券买入,10.7,200,103,private-account',
    '2026/4/15,10:25:00,600000,股票买入,11.2,100,104,private-account',
    '2026/4/15,,000001,利息归本,,,105,private-account',
  ].join('\r\n');
  const h = await getHistoryContext(await files(t, {'sample.csv':'\ufeff' + csv,'stocknotes_1.db':'ignored'}),'000001');
  assert.deepEqual([h.tradeCount, h.buyCount, h.sellCount, h.symbolTradeCount, h.timedSellThenBuyGroups], [4,3,1,3,1]);
  assert.equal(h.coverageStart, '2026-04-14');
  assert.equal(h.coverageEnd, '2026-04-15');
  assert.equal(h.recentSymbolTrades.at(-1).quantity, 1200);
  assert.match(h.warnings.join(''), /合并 1/);
  assert.match(h.warnings.join(''), /跳过 1/);
  assert.ok(!JSON.stringify(h).includes('private-account'));
});
test('text .xls with missing times, exact same fills and truncation remain explicit', async t => {
  const lines = [header, ...Array.from({length: 22}, (_,n) => [20260415,'','600000','买入',10,n < 2 ? 100 : n * 100,'',''])];
  const h = await getHistoryContext(await files(t, {'fills.xls':lines.map(row => row.join('\t')).join('\r\n')}), '600000');
  assert.deepEqual([h.tradeCount, h.recentTrades.length, h.omittedRecentCount, h.recentSymbolTrades.length, h.omittedSymbolCount],
    [22,20,2,12,10]);
  assert.match(h.warnings.join(''), /可能的分笔成交/);
  assert.equal(h.fillsMissingTime, 22);
});
test('missing history, unsupported workbook and ambiguous overlaps fail visibly', async t => {
  const text = header.join(',') + '\n20260415,093200,000001,买入,10,100,,';
  await assert.rejects(getHistoryContext(await files(t, {'a.csv':text, 'b.csv':text}), '000001'), /重叠/);
  await assert.rejects(getHistoryContext(await files(t, {'stocknotes_a.db':'test'}),'600000'), /数据库/);
  await assert.rejects(getHistoryContext(await files(t, {'x.csv':'wrong,columns\n1,2'}),'600000'), /表头/);
  await assert.rejects(getHistoryContext(await files(t, {'x.csv':text.replace('20260415','20260231')}),'600000'), /日期/);
});
for (const bookType of ['xlsx', 'biff8']) {
  test('imports ' + bookType + ' sheets with genuine Excel serial dates and times', async t => {
    const book = XLSX.utils.book_new();
    XLSX.utils.book_append_sheet(book, XLSX.utils.aoa_to_sheet([['说明']]), '导出说明');
    const sheet = XLSX.utils.aoa_to_sheet([header, [46127, 0.5, 1, '买入', 10.123, 100,'','']]);
    sheet.A2.z = 'yyyy-mm-dd';
    sheet.B2.z = 'hh:mm:ss';
    XLSX.utils.book_append_sheet(book, sheet, '成交');
    const file = XLSX.write(book, { bookType, type:'buffer' });
    const h = await getHistoryContext(await files(t, {['成交.' + (bookType === 'xlsx' ? 'xlsx' : 'xls')]:file}),'000001');
    assert.equal(h.tradeCount, 1);
    assert.equal(h.recentTrades[0].time, '12:00:00');
    assert.equal(h.recentTrades[0].code, '000001');
    assert.equal(h.coverageStart, '2026-04-15');
    assert.match(h.warnings.join(''), /工作表/);
  });
}
test('HTML-disguised XLS and UTF16 text export retain code and headers', async t => {
  const lines = [header, ['20260415','13:00:00','000001','买入','11.2','200','17','']];
  const html = '<html><table>' + lines.map(row => '<tr>' + row.map(s => '<td>' + s + '</td>').join('') + '</tr>').join('') + '</table></html>';
  const tsv = '\ufeff' + lines.map(row => row.join('\t')).join('\r\n');
  const h = await getHistoryContext(await files(t, {'a.xls':html, 'b.tsv':Buffer.from(tsv,'utf16le')}),'000001');
  assert.equal(h.tradeCount, 1);
  assert.match(h.warnings.join(''), /合并/);
});
test('GB18030 export without BOM and trimmed history fields', async t => {
  const gbk = Buffer.from('s8m9u8jVxtosucnGsbT6wussstnX9yyzyb27yv3Bvyyzyb27vNu48Q0KMjAyNjA0MTUsMDAwMDAxLMLyyOssMTAwLDEwLjIzDQo=', 'base64');
  const h = await getHistoryContext(await files(t, {'真实编码.csv':gbk}), '000001');
  assert.deepEqual(h.recentTrades[0], {date:'2026-04-15', time:'', code:'000001', side:'买入', quantity:100, price:10.23});
});
test('overlapping exports with and without account identifiers do not double-count a fill', async t => {
  const text = header.join(',') + '\n20260415,093200,000001,买入,10,100,77,';
  await assert.rejects(getHistoryContext(await files(t, {'a.csv':text, 'b.csv':text + '123456'}), '000001'), /账户/);
});

function notebookFixture(directory, legacy, name = 'stocknotes_20260415.db') {
  const db = new DatabaseSync(join(directory, name));
  // The consumed columns and their storage classes match stock_notes' Drift
  // StockItems/StockTrades schema. In v6 opening price/shares used the legacy names.
  db.exec(`CREATE TABLE stock_items(id INTEGER PRIMARY KEY, market_type TEXT NOT NULL, name TEXT NOT NULL,
      code TEXT NOT NULL, op_delete INTEGER NOT NULL DEFAULT 0, p_price_buy TEXT);
    INSERT INTO stock_items VALUES (1,'sh','测试','sh600000',0,'80'), (2,'sz','测试','000001',0,NULL),
      (3,'hk','测试','600211',0,NULL), (4,'sh','移除','600001',1,NULL);
    CREATE TABLE stock_trades(id INTEGER PRIMARY KEY, stock_id INTEGER NOT NULL REFERENCES stock_items(id),
      trade_type INTEGER NOT NULL, price TEXT, shares TEXT, remark TEXT, trade_date INTEGER,
      created_at INTEGER, update_at INTEGER ${legacy ? '' : ', open_price TEXT, open_shares TEXT, close_date INTEGER, close_price TEXT, close_shares TEXT, plan_buy_price TEXT, plan_sale_price TEXT'});`);
  return db;
}
const epoch = date => Date.parse(date + '+08:00') / 1000;
test('stock_notes v4.2.3: dated long and short legs, partial closes, protective deduplication and private fields', async t => {
  const directory = await files(t, {});
  const db = notebookFixture(directory, false);
  try {
    const insert = db.prepare('INSERT INTO stock_trades(stock_id,trade_type,trade_date,open_price,open_shares,close_date,close_price,close_shares,plan_buy_price,remark) VALUES(?,?,?,?,?,?,?,?,?,?)');
    const d1 = epoch('2026-04-13T00:00:00'), d2 = epoch('2026-04-14T13:25:34');
    insert.run(1,0,d1,'10','300',d2,'12','100','99','私人笔记');
    insert.run(1,1,d2,'12','100',d2,'11','100','60','private');
    insert.run(2,1,d1,'8.22','200',null,'7','50',null,''); // undated cover is excluded
    insert.run(3,0,d1,'10','100',null,null,null,null,''); // foreign
    insert.run(4,0,d1,'10','100',null,null,null,null,''); // deleted
    insert.run(1,0,d1,null,null,null,null,null,'100','计划');
  } finally { db.close(); }
  const h = await getHistoryContext(directory,'600000');
  assert.equal(h.source,'股票笔记手工交易记录');
  assert.deepEqual([h.tradeCount,h.symbolTradeCount,h.buyCount,h.sellCount,h.timedSellThenBuyGroups], [4,3,2,2,0]);
  assert.equal(h.recentTrades.every(r => r.time === ''), true);
  assert.deepEqual(h.recentSymbolTrades.map(row => [row.side,row.quantity]), [['卖出',100],['买入',100],['买入',300]]);
  assert.deepEqual([h.coverageStart,h.coverageEnd],['2026-04-13','2026-04-14']);
  assert.doesNotMatch(JSON.stringify(h), /private|私人笔记/);
  assert.match(h.warnings.join(''), /1 项手记.*重合/);
  assert.match(h.warnings.join(''), /未经券商核实/);
});
test('older dated price/shares rows work; no creation-time fallback; broker exports take priority', async t => {
  const directory = await files(t, {});
  const db = notebookFixture(directory, true);
  try {
    const insert = db.prepare('INSERT INTO stock_trades(stock_id,trade_type,trade_date,price,shares,created_at) VALUES(?,?,?,?,?,?)');
    const stamp = epoch('2026-04-14T15:05:16');
    insert.run(2,1,stamp,'9.31','500',stamp);
    insert.run(2,0,null,'8.00','100',stamp);
  } finally { db.close(); }
  const h = await getHistoryContext(directory,'000001');
  assert.equal(h.tradeCount,1);
  assert.deepEqual(h.recentTrades[0],{date:'2026-04-14',time:'',code:'000001',side:'卖出',quantity:500,price:9.31});
  await writeFile(join(directory,'成交.csv'),header.join(',') + '\n20260415,093200,000001,买入,10,100,,');
  const actual = await getHistoryContext(directory,'000001');
  assert.equal(actual.source,'本地券商历史成交导出');
  assert.equal(actual.tradeCount,1);
  assert.equal(actual.recentTrades[0].side,'买入');
});
test('plan-only or ambiguous notebook backups produce actionable error', async t => {
  const directory = await files(t, {});
  const db = notebookFixture(directory,false);
  try {
    db.prepare('INSERT INTO stock_trades(stock_id,trade_type,trade_date,plan_buy_price) VALUES(?,?,?,?)').run(1,0,epoch('2026-04-14T00:00:00'),'11.15');
  } finally { db.close(); }
  await assert.rejects(getHistoryContext(directory,'600000'), /计划价/);
  await writeFile(join(directory,'stocknotes_other.db'),'test');
  await assert.rejects(getHistoryContext(directory,'600000'), /多个股票笔记/);
});
