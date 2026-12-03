import { readdir, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';

// Adapted to the documented backup format of wscqs/stock_notes v4.2.3.
const fields = {
  p_price_buy: '计划买入价', p_price_sale: '计划卖出价', p_price_remark: '价格条件理由',
  p_market_cap_buy: '买入市值目标（原值）', p_market_cap_sale: '卖出市值目标（原值）',
  p_market_remark: '市值条件理由', p_pe_ttm_buy: '买入市盈率目标', p_pe_ttm_sale: '卖出市盈率目标',
  p_pe_ttm_remark: '市盈率条件理由', r_all_remark: '个股备注', r_event_remark: '事件记录',
};

function columns(db, table) {
  const entry = db.prepare('SELECT type, sql FROM sqlite_schema WHERE name=?').get(table);
  if (entry?.type !== 'table' || !/^CREATE TABLE\b/i.test(entry.sql)) return [];
  return db.prepare('SELECT name FROM pragma_table_info(?)').all(table).map(row => row.name);
}

function short(value, max = 400) {
  return typeof value === 'string' ? value.trim().slice(0, max) : '';
}

function richNote(raw) {
  if (!raw || raw.length > 48000) return '';
  try {
    const delta = JSON.parse(raw);
    const ops = Array.isArray(delta) ? delta : delta?.ops;
    return Array.isArray(ops) ? short(ops.filter(x => typeof x?.insert === 'string')
      .map(x => x.insert).join(''), 800) : '';
  } catch {
    return /^[\[{]/.test(raw.trim()) ? '' : short(raw, 800);
  }
}

function readBackup(db, code) {
  const cols = columns(db, 'stock_items');
  if (!['id','code','op_delete'].every(c => cols.includes(c))) throw Error('schema');
  const market = code.startsWith('6') ? 'sh' : /^(00|30)/.test(code) ? 'sz' : 'bj';
  const params = [code, market + code];
  const compatible = cols.includes('market_type') ? "AND (lower(market_type)=? OR market_type='')" : '';
  if (compatible) params.push(market);
  const projection = Object.keys(fields).filter(x => cols.includes(x))
    .map(x => 'substr(' + x + ',1,400) AS ' + x);
  if (cols.includes('r_note')) projection.push('substr(r_note,1,48001) AS r_note');
  if (cols.includes('r_hold_status')) projection.push('r_hold_status');
  const stocks = db.prepare('SELECT ' + ['id', ...projection].join(',') +
    ' FROM stock_items WHERE op_delete=0 AND lower(code) IN (?,?) ' + compatible + ' LIMIT 2').all(...params);
  if (stocks.length !== 1) return { status: stocks.length ? '股票笔记有多条同代码记录，本次未引用。' : '备份里没有本次证券的有效记录。' };
  const stock = stocks[0];
  const plan = {};
  for (const [key, label] of Object.entries(fields)) if (short(stock[key])) plan[label] = short(stock[key]);
  if (stock.r_hold_status >= 1 && stock.r_hold_status <= 3) plan['手记操作状态'] = ['','锁仓','停买','停卖'][stock.r_hold_status];
  const note = richNote(stock.r_note);
  const tradeCols = columns(db, 'stock_trades');
  let entries = [];
  if (['stock_id', 'id', 'remark'].every(x => tradeCols.includes(x))) {
    entries = db.prepare("SELECT substr(remark,1,300) AS note FROM stock_trades WHERE stock_id=? AND trim(coalesce(remark,''))<>'' ORDER BY id DESC LIMIT 6")
      .all(stock.id).map(row => row.note);
  }
  const count = Object.keys(plan).length;
  return {
    status: '股票笔记匹配 ' + code + '，纳入 ' + count + ' 个计划或备注字段、' + (note ? 1 : 0) + ' 篇个股笔记、' + entries.length + ' 条最近交易备注。',
    context: { code, plan, note, recentTradeRemarks: entries },
  };
}

export async function getStockNotes(directory, code) {
  const files = (await readdir(directory, {withFileTypes:true})).filter(x => x.isFile() && /^stocknotes_.+\.db$/i.test(x.name));
  if (!files.length) return {status:'本次未使用股票笔记备份。'};
  if (files.length > 1) return {status:'找到多个股票笔记备份，本次未引用。请只保留要使用的一个备份。'};
  let db;
  try {
    const file = join(directory, files[0].name);
    const info = await stat(file);
    if (info.size > 128 * 1024 * 1024) return {status:'股票笔记备份大于 128 MB，本次未引用。'};
    db = new DatabaseSync(file, {readOnly:true, allowExtension:false});
    db.exec('PRAGMA query_only=ON; PRAGMA trusted_schema=OFF');
    const result = readBackup(db, code);
    result.status += ' 备份文件修改日期 ' + new Intl.DateTimeFormat('sv-SE', {timeZone:'Asia/Shanghai'}).format(info.mtime) + '。';
    return result;
  } catch {
    return {status:'股票笔记备份不可读或版本不兼容，本次未引用。请重新导出完整 .db。'};
  } finally { db?.close(); }
}
