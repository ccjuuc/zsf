import { open, readdir, stat } from 'node:fs/promises';
import { extname, join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import * as XLSX from 'xlsx/xlsx.mjs';

const quoteHost = 'https://qt.gtimg.cn';
const zoneOffset = 8 * 3600_000;
const benchmarkFor = { sh: 'sh000001', sz: 'sz399001', bj: 'bj899050' };
// https://www.sse.com.cn/disclosure/dealinstruc/closed/c/c_20251222_10802510.shtml
const closures2026 = [['01-01','01-03'], ['02-15','02-23'], ['04-04','04-06'], ['05-01','05-05'],
  ['06-19','06-21'], ['09-25','09-27'], ['10-01','10-07']];

function exchange(code) {
  if (/^6[0-9]{5}$/.test(code)) return 'sh';
  if (/^(?:00|30)[0-9]{4}$/.test(code)) return 'sz';
  if (/^(?:[48][0-9]{5}|920[0-9]{3})$/.test(code)) return 'bj';
  return '';
}

function chinaDay(ms) {
  return new Date(ms + zoneOffset).toISOString().slice(0, 10);
}

function dayMinutes(ms) {
  const date = new Date(ms + zoneOffset);
  return date.getUTCHours() * 60 + date.getUTCMinutes();
}

function session(ms) {
  const wd = new Date(ms + zoneOffset).getUTCDay();
  if (wd === 0 || wd === 6) return false;
  const day = chinaDay(ms), md = day.slice(5);
  return !day.startsWith('2026-') || !closures2026.some(([first, last]) => md >= first && md <= last);
}

export function lastCompletedDay(now) {
  let ms = dayMinutes(now) < 900 ? now - 86400000 : now;
  while (!session(ms)) ms -= 86400000;
  return chinaDay(ms);
}

function phase(minute) {
  if (minute < 555) return 'preopen';
  if (minute < 565) return 'openAuction';
  if (minute < 570) return 'beforeContinuous';
  if (minute < 690) return 'morning';
  if (minute < 780) return 'lunch';
  if (minute < 897) return 'afternoon';
  if (minute < 900) return 'closeAuction';
  return 'closed';
}

function quoteTime(raw) {
  const m = /^(\d{4})(\d\d)(\d\d)(\d\d)(\d\d)(\d\d)$/.exec(raw);
  if (!m) return null;
  const iso = `${m[1]}-${m[2]}-${m[3]}T${m[4]}:${m[5]}:${m[6]}+08:00`;
  const ms = Date.parse(iso);
  if (!Number.isFinite(ms) || chinaDay(ms) !== iso.slice(0, 10) || m[4] > '23') return null;
  return { iso, ms };
}

export function classifyQuote(ms, now) {
  const ageMinutes = Math.max(0, Math.floor((now - ms) / 60000));
  const sameDay = chinaDay(now) === chinaDay(ms);
  const during = phase(dayMinutes(now)), reportedMinute = dayMinutes(ms), reported = phase(reportedMinute);
  const tradingDay = session(now);
  const continuous = tradingDay && (during === 'morning' || during === 'afternoon');
  const auction = tradingDay && (during === 'openAuction' || during === 'closeAuction');
  const recent = sameDay && ageMinutes < 3 && during === reported;
  const usableForCurrentMarket = continuous && recent;
  let freshness = sameDay ? '较早快照' : '往日快照', usableForReview = false;
  if (continuous || auction) {
    usableForReview = recent;
    if (usableForCurrentMarket) freshness = '盘中快照';
    if (auction && recent) freshness = during === 'openAuction' ? '开盘集合竞价快照' : '收盘集合竞价快照';
  } else if (sameDay && during === 'beforeContinuous' && reported === during) {
    usableForReview = true;
    freshness = '开盘集合竞价后快照';
  } else if (sameDay && during === 'lunch' && reportedMinute >= 689 && reportedMinute <= 690) {
    usableForReview = true;
    freshness = '午间快照';
  } else if ((!tradingDay || during === 'preopen' || during === 'closed') &&
      reported === 'closed' && chinaDay(ms) === lastCompletedDay(now)) {
    usableForReview = true;
    if (sameDay) freshness = '收盘后快照';
  }
  return { freshness, ageMinutes, usableForCurrentMarket, usableForReview, requiresFreshQuote: continuous || auction };
}

function parseQuote(body, symbol, now) {
  const line = body.split(/;\s*/).find(text => text.trim().startsWith('v_' + symbol + '="'));
  const fields = line?.trim().match(/^v_\w+="([^"]+)"$/)?.[1].split('~');
  const code = symbol.slice(2);
  if (!fields || fields[2] !== code || !fields[1] || fields[1].length > 32 ||
      /[\u0000-\u001f\u007f]/.test(fields[1])) return null;
  const last = Number(fields[3]);
  const previousClose = Number(fields[4]);
  const time = quoteTime(fields[30]);
  if (!(last > 0 && previousClose > 0) || !Number.isFinite(last + previousClose) ||
      !time || time.ms > now + 90_000 || !session(time.ms)) return null;
  // The quote website supplies the displayed last and reference prices. Computing the
  // change here keeps it consistent with those exact values even when the feed varies.
  const changePct = Number(((last / previousClose - 1) * 100).toFixed(2));
  return {
    code, name: fields[1], last, previousClose, changePct, asOf: time.iso,
    ...classifyQuote(time.ms, now), source: '腾讯自选股', sourceUrl: 'https://gu.qq.com/' + symbol,
  };
}

export async function getMarketContext(code, { fetchImpl = fetch, now } = {}) {
  const market = exchange(code);
  if (!market) throw new Error('暂支持沪深北 A 股，请核对六位股票代码。');
  const symbol = market + code;
  const comparison = benchmarkFor[market];
  let body;
  try {
    const response = await fetchImpl(quoteHost + '/q=' + symbol + ',' + comparison, {
      signal: AbortSignal.timeout(8000), redirect: 'error', headers: { Accept: 'text/plain,*/*' },
    });
    if (!response.ok) throw new Error();
    const bytes = await response.arrayBuffer();
    if (bytes.byteLength > 64_000) throw new Error();
    body = new TextDecoder('gb18030').decode(bytes);
  } catch {
    throw new Error('腾讯行情暂时无法读取，请确认电脑网络并稍后重试。');
  }
  const checkedAt = now ?? Date.now();
  const stock = parseQuote(body, symbol, checkedAt);
  if (!stock) throw new Error('未取得该股票有效的最新价、昨收或上海时间戳，请核对股票代码和电脑时钟后重试。');
  let benchmark = parseQuote(body, comparison, checkedAt);
  const warnings = [];
  if (!stock.usableForCurrentMarket) warnings.push('此数据仅代表标注时刻，不能当作当前可成交价格。');
  if (!benchmark?.usableForReview || benchmark.freshness !== stock.freshness ||
      benchmark.asOf.slice(0, 10) !== stock.asOf.slice(0, 10) ||
      Math.abs(Date.parse(stock.asOf) - Date.parse(benchmark.asOf)) > 180000) {
    benchmark = null;
    warnings.push('缺少对应时段的同市场指数，不做指数对照。');
  }
  const ratioChange = benchmark && stock.usableForReview && benchmark.changePct > -100
    ? (stock.changePct - benchmark.changePct) / (1 + benchmark.changePct / 100) : null;
  return { ...stock, benchmark, warnings,
    ...(Number.isFinite(ratioChange) ? {relativeToBenchmarkPct:Number(ratioChange.toFixed(4))} : {}) };
}

const aliases = {
  date: ['成交日期', '交易日期', '发生日期', '业务日期', '操作日期', '日期', '成交时间日期', '成交日期时间', '成交时间'],
  time: ['成交时间', '交易时间', '发生时间', '操作时间', '时间'],
  code: ['证券代码', '股票代码', '标的代码', '证券代号', '代码'],
  side: ['买卖标志', '买卖方向', '交易方向', '委托方向', '买卖类别', '成交方向', '业务名称', '操作', '操作类别', '业务类型', '交易类别', '交易类型', '摘要', '买卖'],
  quantity: ['成交数量', '发生数量', '交易数量', '成交股数', '数量'],
  price: ['成交价格', '成交均价', '成交价', '交易价格', '成交单价', '价格'],
  fillId: ['成交编号', '成交序号', '成交号码', '成交单号'],
  account: ['资金账号', '资金帐号', '股东代码', '股东帐号', '证券账户', '股东账号'],
};

function decodeBrokerFile(bytes) {
  if (bytes[0] === 0xff && bytes[1] === 0xfe) return new TextDecoder('utf-16le').decode(bytes);
  if (bytes[0] === 0xfe && bytes[1] === 0xff) return new TextDecoder('utf-16be').decode(bytes);
  try { return new TextDecoder('utf-8', { fatal: true }).decode(bytes); }
  catch {
    try { return new TextDecoder('gb18030', { fatal: true }).decode(bytes); }
    catch { throw new Error('无法识别成交文件编码，请重新导出为 UTF-8 CSV。'); }
  }
}

function unbox(value = '') {
  return value.trim().replace(/^="([^"]*)"$/, '$1').replace(/^'(?=\d)/, '').trim();
}

function tableRows(text, delimiter) {
  const rows = [];
  let row = [], field = '', quoted = false;
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === '"' && (field === '' || quoted)) {
      if (quoted && text[i + 1] === '"') { field += '"'; i++; }
      else quoted = !quoted;
    } else if (!quoted && c === delimiter) {
      row.push(unbox(field)); field = '';
    } else if (!quoted && (c === '\n' || c === '\r')) {
      if (c === '\r' && text[i + 1] === '\n') i++;
      row.push(unbox(field)); rows.push(row); row = []; field = '';
    } else field += c;
  }
  if (quoted) throw new Error('成交文件引号未闭合，请重新导出完整文件。');
  if (field || row.length) { row.push(unbox(field)); rows.push(row); }
  return rows;
}

function columns(row) {
  const header = row.map(s => s.normalize('NFKC').replace(/\s|\((?:股|元(?:\/股)?)\)/g, ''));
  const idx = {};
  for (const [name, names] of Object.entries(aliases)) {
    idx[name] = names.map(key => header.indexOf(key)).find(i => i >= 0) ?? -1;
  }
  return ['date','code','side','quantity','price'].every(key => idx[key] >= 0) ? idx : null;
}

const buyLabels = new Set(['买', '买入', '证券买入', '买入成交', '普通买入', '股票买入', '担保品买入', '融资买入']);
const sellLabels = new Set(['卖', '卖出', '证券卖出', '卖出成交', '普通卖出', '股票卖出', '担保品卖出', '卖券还款', '融券卖出']);

function fillDate(raw) {
  const m = /^(\d{4})(?:[-/.年]?)(\d{1,2})(?:[-/.月]?)(\d{1,2})日?(?:[T\s]+(.+))?$/.exec(raw);
  if (!m) return null;
  const date = `${m[1]}-${m[2].padStart(2, '0')}-${m[3].padStart(2, '0')}`;
  const ms = Date.parse(date + 'T00:00:00+08:00');
  return Number.isFinite(ms) && chinaDay(ms) === date ? { date, timePart: m[4] || '' } : null;
}

function fillTime(value) {
  if (!value) return '';
  const m = /^(\d{1,2}):?(\d{2}):?(\d{2})(?:\.(\d{1,3}))?$/.exec(value);
  if (!m || Number(m[1]) > 23 || Number(m[2]) > 59 || Number(m[3]) > 59) return null;
  return `${m[1].padStart(2, '0')}:${m[2]}:${m[3]}${m[4] ? '.' + m[4].padEnd(3, '0') : ''}`;
}

function fillNumber(raw) {
  if (!/^[+-]?(?:\d+|\d{1,3}(?:,\d{3})+)(?:\.\d+)?$/.test(raw || '')) return NaN;
  return Number(raw.replaceAll(',', ''));
}

function tradeCode(value) {
  const m = /^(?:(?:SH|SZ|BJ)\.?)?(\d{1,6})(?:\.(?:SH|SZ|BJ))?$/i.exec(value);
  return m ? m[1].padStart(6, '0') : '';
}

function parseText(text) {
  const preview = text.split(/\r?\n/, 64);
  const header = preview.find(line => /证券代码|股票代码|标的代码|证券代号|代码/.test(line) && /价/.test(line));
  if (!header) throw new Error('找不到成交明细表头，请导出含成交日期、证券代码、买卖方向、成交价格和成交数量的文件。');
  const delimiter = header.includes('\t') ? '\t' : ',';
  const rows = tableRows(text, delimiter);
  const headerIndex = rows.findIndex(row => columns(row));
  if (headerIndex < 0) throw new Error('成交明细缺少必需列，请检查成交日期、证券代码、买卖方向、成交价格和成交数量。');
  return parseRows(rows, headerIndex);
}

function parseRows(rows, headerIndex) {
  const col = columns(rows[headerIndex]);
  const result = [];
  let skipped = 0;
  for (const [offset, row] of rows.slice(headerIndex + 1).entries()) {
    if (row.every(cell => !cell) || /^(?:合计|总计|小计|汇总)/.test(row[0])) continue;
    const sideText = (row[col.side] || '').replace(/\s/g, '');
    const side = buyLabels.has(sideText) ? '买入' : sellLabels.has(sideText) ? '卖出' : '';
    const code = tradeCode(row[col.code] || '');
    if (!side || !exchange(code)) { skipped++; continue; }
    const date = fillDate(row[col.date] || '');
    const timeValue = col.time === col.date ? '' : row[col.time] || '';
    const time = fillTime(timeValue || date?.timePart || '');
    const signedQty = fillNumber(row[col.quantity]), quantity = Math.abs(signedQty);
    const price = fillNumber(row[col.price]);
    if (!date || time === null || !(price > 0 && Number.isFinite(price)) ||
        !(Number.isSafeInteger(quantity) && quantity > 0) || signedQty < 0 && side === '买入') {
      throw new Error(`成交文件第 ${offset + headerIndex + 2} 条记录的日期、时间、价格或股数无效，请核对后重新导出。`);
    }
    const fillId = row[col.fillId] || '';
    result.push({ date: date.date, time, code, side, quantity, price,
      account: row[col.account] || '', fillId: /^[-0]+$/.test(fillId) ? '' : fillId });
  }
  return { result, skipped };
}

function parseWorkbook(input, binary) {
  let workbook;
  try {
    workbook = XLSX.read(input, { type: binary ? 'buffer' : 'string', raw: true,
      dense: true, sheetRows: 200001, cellDates: false, cellHTML: false });
  } catch {
    throw new Error('无法读取 Excel 工作簿，请检查是否有密码保护，或另存为 UTF-8 CSV。');
  }
  const result = [];
  let skipped = 0, ignoredSheets = 0;
  for (const [sheetIndex, name] of workbook.SheetNames.entries()) {
    const sheet = workbook.Sheets[name];
    if (!sheet['!ref']) { ignoredSheets++; continue; }
    const range = XLSX.utils.decode_range(sheet['!fullref'] || sheet['!ref']);
    if (range.e.r >= 200000 || range.e.c >= 512) {
      throw new Error('Excel 工作表使用区域过大，请单独导出成交明细表或移除多余的空白行列。');
    }
    const cells = XLSX.utils.sheet_to_json(sheet, { header: 1, raw: true, blankrows: false, defval: '' });
    const rows = cells.map(row => row.map(value => unbox(String(value))));
    const header = rows.findIndex(row => columns(row));
    if (header < 0) { ignoredSheets++; continue; }
    const col = columns(rows[header]);
    for (let index = header + 1; index < rows.length; index++) {
      const row = rows[index];
      const date = cells[index][col.date];
      const time = cells[index][col.time];
      if (typeof date === 'number' && date > 10000 && date < 100000) {
        const parts = XLSX.SSF.parse_date_code(date, { date1904: Boolean(workbook.Workbook?.WBProps?.date1904) });
        if (parts) row[col.date] = `${parts.y}-${parts.m}-${parts.d}` + (date % 1 ? ' ' + excelTime(parts) : '');
      }
      if (col.time !== col.date && typeof time === 'number' && time >= 0 && time < 1) {
        const parts = XLSX.SSF.parse_date_code(time);
        if (parts) row[col.time] = excelTime(parts);
      }
    }
    const parsed = parseRows(rows, header);
    skipped += parsed.skipped;
    for (const fill of parsed.result) result.push({ ...fill, sheetIndex });
  }
  if (ignoredSheets === workbook.SheetNames.length) {
    throw new Error('Excel 各工作表均未找到成交日期、证券代码、买卖方向、成交价格和成交数量表头。');
  }
  return { result, skipped, ignoredSheets };
}

function excelTime(parts) {
  return [parts.H, parts.M, parts.S].map(n => String(n).padStart(2, '0')).join(':');
}

function parseFile(bytes) {
  if (bytes[0] === 0x50 && bytes[1] === 0x4b || bytes[0] === 0xd0 && bytes[1] === 0xcf)
    return parseWorkbook(bytes, true);
  const text = decodeBrokerFile(bytes);
  if (/^\s*<(?:!doctype\s+html|html|table|\?xml|Workbook)[\s>]/i.test(text))
    return parseWorkbook(text, false);
  return parseText(text);
}

function visible(fill) {
  const { date, time, code, side, quantity, price } = fill;
  return { date, time, code, side, quantity, price };
}

function dateTimeOrder(a, b) {
  return a.date.localeCompare(b.date) || a.time.localeCompare(b.time);
}

function summary(trades) {
  const days = new Map();
  const groups = new Map();
  let buyCount = 0, noTime = 0;
  for (const trade of trades) {
    if (trade.side === '买入') buyCount++;
    if (!trade.time) noTime++;
    days.set(trade.date, (days.get(trade.date) || 0) + 1);
    const key = JSON.stringify([trade.date, trade.code, trade.account]);
    const group = groups.get(key) || { buy: false, sell: false, firstSell: '', lastBuy: '' };
    if (trade.side === '卖出') {
      group.sell = true;
      if (trade.time && (!group.firstSell || trade.time < group.firstSell)) group.firstSell = trade.time;
    } else {
      group.buy = true;
      if (trade.time && trade.time > group.lastBuy) group.lastBuy = trade.time;
    }
    groups.set(key, group);
  }
  const dates = [...days.keys()].sort();
  const counts = [...days.values()];
  return { buyCount, sellCount: trades.length - buyCount, coverageStart: dates[0], coverageEnd: dates.at(-1),
    activeTradeDays: dates.length, maxFillsInOneDay: counts.reduce((a,b) => Math.max(a,b), 0),
    sameDayTwoSidedGroups: [...groups.values()].filter(group => group.buy && group.sell).length,
    timedSellThenBuyGroups: [...groups.values()].filter(group => group.firstSell && group.lastBuy > group.firstSell).length,
    fillsMissingTime: noTime };
}

// Some exports omit the account column. Identical fills cannot be safely counted
// twice just because one overlapping file happens to identify the account.
function checkAccountOverlap(groups, info, trade, source) {
  const group = groups.get(info) || { named: new Map(), unnamed: new Map() };
  const [own, other] = trade.account ? [group.named, group.unnamed] : [group.unnamed, group.named];
  const id = 'id:' + trade.fillId;
  const possible = trade.fillId ? [id, 'id:'] : ['all'];
  if (possible.some(key => other.has(key) && other.get(key) !== source))
    throw new Error('存在内容重复的成交，部分文件未提供对应账户。请使用同一格式或日期不重叠的成交导出。');
  for (const key of [id, 'all']) {
    if (!own.has(key)) own.set(key, source);
    else if (own.get(key) !== source) own.set(key, null);
  }
  groups.set(info, group);
}

function notebookDate(value) {
  // Drift stores these DateTime columns as epoch seconds. Both date inputs in
  // stock_trade_dialog.dart are calendar pickers, even when a default is DateTime.now().
  if (!Number.isSafeInteger(value) || value < Date.UTC(1990, 0, 1) / 1000 || value > Date.now() / 1000 + 86400) return '';
  const day = chinaDay(value * 1000);
  return day <= chinaDay(Date.now()) ? day : '';
}

async function notebookHistory(file, code) {
  if ((await stat(file)).size > 128 * 1024 * 1024) throw new Error('股票笔记备份超过 128 MB，请使用券商导出的成交明细。');
  const trades = [], seen = new Set();
  let skipped = 0, duplicates = 0, db;
  try {
    db = new DatabaseSync(file, { readOnly: true, allowExtension: false });
    db.exec('PRAGMA query_only=ON; PRAGMA trusted_schema=OFF');
    const columnsOf = name => {
      const shape = db.prepare('SELECT sql FROM sqlite_schema WHERE type=\'table\' AND name=?').get(name);
      if (!/^CREATE TABLE\b/i.test(shape?.sql || '')) throw new Error('schema');
      return db.prepare('SELECT name FROM pragma_table_info(?)').all(name).map(row => row.name);
    };
    const item = columnsOf('stock_items'), trade = columnsOf('stock_trades');
    if (!['id','market_type','code','op_delete'].every(col => item.includes(col)) ||
        !['stock_id','trade_type','trade_date'].every(col => trade.includes(col)) ||
        !(['open_price','open_shares'].every(col => trade.includes(col)) ||
          ['price','shares'].every(col => trade.includes(col)))) throw new Error('schema');
    // Fixed projection excludes all plan targets, prose, current holdings, and
    // creation/update dates. Older versions stored the opening leg as price/shares.
    const names = ['trade_date','open_price','open_shares','close_date','close_price','close_shares','price','shares'];
    const selected = names.map(name => (trade.includes(name) ? 't.' + name : 'NULL') + ' AS ' + name);
    const rows = db.prepare('SELECT s.code,s.market_type,t.trade_type,' + selected.join(',') +
      ' FROM stock_trades t JOIN stock_items s ON s.id=t.stock_id WHERE s.op_delete=0');
    for (const row of rows.iterate()) {
      const match = /^(sh|sz|bj)?(\d{6})$/i.exec(String(row.code).trim());
      const market = match && exchange(match[2]);
      const storedMarket = String(row.market_type || '').trim().toLowerCase();
      if (!market || (storedMarket && market !== storedMarket) || (match[1] && market !== match[1].toLowerCase()) ||
          ![0,1].includes(row.trade_type)) { skipped++; continue; }
      const buy = row.trade_type === 0;
      const openDay = notebookDate(row.trade_date);
      const closeDay = notebookDate(row.close_date);
      const legs = [[buy ? '买入' : '卖出', openDay, row.open_price ?? row.price, row.open_shares ?? row.shares]];
      if (row.close_price || row.close_shares || row.close_date) {
        legs.push([buy ? '卖出' : '买入', closeDay && (!openDay || closeDay >= openDay) ? closeDay : '',
          row.close_price, row.close_shares]);
      }
      for (const [side, date, p, q] of legs) {
        const price = fillNumber(String(p ?? '').trim()), quantity = fillNumber(String(q ?? '').trim());
        if (!date || !(price > 0 && Number.isFinite(price)) || !Number.isSafeInteger(quantity) || quantity < 1) {
          skipped++; continue;
        }
        const key = JSON.stringify([match[2], date, side, quantity, price]);
        if (seen.has(key)) { duplicates++; continue; }
        seen.add(key);
        trades.push({ date, time: '', code: match[2], side, quantity, price, account: '' });
      }
    }
  } catch { throw new Error('股票笔记数据库无法识别或缺少带交易日期的记录表，请重新导出完整备份，或放入券商成交文件。'); }
  finally { db?.close(); }
  if (!trades.length) throw new Error('股票笔记没有带交易日期、方向、实际价格和股数的 A 股记录。请补全手工交易或导入券商成交明细；计划价不能充当成交价。');
  const warnings = ['手工交易记录未经券商核实，可能不完整。仅按笔记交易日期归纳，盘中先后顺序未知。'];
  if (skipped) warnings.push(`已略过 ${skipped} 项非 A 股、方向不明、日期异常或缺少实际价格和股数的记录。`);
  if (duplicates) warnings.push(`${duplicates} 项手记与同日同股同向同价同量的其他记录重合，已按一次计数，可能低估分笔次数。`);
  return buildHistory(trades, code, '股票笔记手工交易记录',
    '按手记中可核对日期、实际价格和股数的开仓或平仓操作计数。一条笔记最多包含两次操作。同日同股双向仅代表有两种方向的记录。', warnings);
}

export async function getHistoryContext(historyDirectory, code) {
  if (!exchange(code)) throw new Error('请核对六位 A 股证券代码。');
  let files;
  try { files = await readdir(historyDirectory, { withFileTypes: true }); }
  catch { throw new Error('无法读取历史成交目录，请先在电脑配置目录并放入券商导出的成交明细。'); }
  const inputs = files.filter(f => f.isFile() && /^(?:\.csv|\.tsv|\.txt|\.xls|\.xlsx)$/i.test(extname(f.name))
    && !f.name.startsWith('~$')).map(f => f.name).sort();
  if (!inputs.length) {
    const backups = files.filter(f => f.isFile() && /^stocknotes_.+\.db$/i.test(f.name));
    if (backups.length > 1) throw new Error('目录中有多个股票笔记备份，请只保留本次要使用的一份，或放入券商成交明细。');
    if (backups.length === 1) return notebookHistory(join(historyDirectory, backups[0].name), code);
    throw new Error('未找到历史成交文件，请放入券商成交明细或一份含手工交易的 stocknotes_*.db 股票笔记备份。');
  }
  const byId = new Map();
  const byShape = new Map();
  const byAccountPresence = new Map();
  const trades = [];
  let duplicateIds = 0, ambiguousInFile = 0, skipped = 0, ignoredSheets = 0, byteTotal = 0;
  for (const [fileIndex, file] of inputs.entries()) {
    const handle = await open(join(historyDirectory, file), 'r').catch(() => { throw new Error('无法读取历史成交文件，请检查文件权限。'); });
    let data;
    try {
      const stat = await handle.stat();
      byteTotal += stat.size;
      if (byteTotal > 32 * 1024 * 1024) throw new Error('本次成交文件合计超过 32 MB，请选取需要分析的时间范围后重新导出。');
      data = await handle.readFile();
    } finally { await handle.close(); }
    const parsed = parseFile(data);
    skipped += parsed.skipped;
    ignoredSheets += parsed.ignoredSheets || 0;
    for (const trade of parsed.result) {
      const sourceId = fileIndex + '/' + (trade.sheetIndex ?? 0);
      const info = [trade.date, trade.time, trade.code, trade.side, trade.quantity, trade.price];
      checkAccountOverlap(byAccountPresence, JSON.stringify(info), trade, sourceId);
      const shape = JSON.stringify([...info, trade.account]);
      const id = JSON.stringify([trade.date, trade.account, trade.code, trade.fillId]);
      if (trade.fillId && byId.has(id)) {
        if (byId.get(id) !== shape) throw new Error('同一成交编号对应不同明细，请检查文件重叠或账户混合后重试。');
        duplicateIds++; continue;
      }
      const other = byShape.get(shape);
      if (other && (!trade.fillId || !other.allHaveIds)) {
        if (other.file !== sourceId) throw new Error('多个文件或工作表含相同成交且缺少唯一成交编号，请改用日期不重叠的导出文件。');
        ambiguousInFile++;
      }
      if (trade.fillId) byId.set(id, shape);
      byShape.set(shape, { file: sourceId, allHaveIds: (other?.allHaveIds ?? true) && Boolean(trade.fillId) });
      trades.push(trade);
    }
  }
  if (!trades.length) throw new Error('未找到可用的 A 股买卖成交。请核对文件是成交明细，且含有实际买入或卖出记录。');
  const warnings = [];
  if (duplicateIds) warnings.push(`已按成交编号合并 ${duplicateIds} 条重复明细。`);
  if (ambiguousInFile) warnings.push(`同一文件有 ${ambiguousInFile} 条明细与其他行相同且缺少唯一编号；保留为可能的分笔成交，频次可能偏高。`);
  if (skipped) warnings.push(`已跳过 ${skipped} 条无法归入 A 股买入或卖出的记录。`);
  if (ignoredSheets) warnings.push(`已跳过 ${ignoredSheets} 个没有成交明细表头的工作表。`);
  return buildHistory(trades, code, '本地券商历史成交导出',
    '计数按成交明细，可能含同笔委托的分笔成交。双向与先卖后买按同日期、同代码及可识别账户分组。历史仅覆盖导出记录。', warnings);
}

function buildHistory(trades, code, source, countBasis, warnings) {
  trades.sort((a,b) => dateTimeOrder(b, a));
  const symbolTrades = trades.filter(t => t.code === code);
  const full = summary(trades);
  if (source === '本地券商历史成交导出' && full.fillsMissingTime) warnings.push(`${full.fillsMissingTime} 条成交只有日期，当日先后顺序未知。`);
  return { source, tradeCount: trades.length, ...full,
    symbolTradeCount: symbolTrades.length, symbolBuyCount: symbolTrades.filter(t => t.side === '买入').length,
    symbolSellCount: symbolTrades.filter(t => t.side === '卖出').length,
    recentTrades: trades.slice(0, 20).map(visible), omittedRecentCount: Math.max(0, trades.length - 20),
    recentSymbolTrades: symbolTrades.slice(0, 12).map(visible), omittedSymbolCount: Math.max(0, symbolTrades.length - 12),
    countBasis, warnings };
}
