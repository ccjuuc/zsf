'use strict';

window.OrderMarketMetrics = (function () {
  function line(parent, tag, value, className) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    node.textContent = value;
    parent.appendChild(node);
    return node;
  }

  function percent(n) { return Number.isFinite(n) ? n.toFixed(1) + '%' : '待核实'; }
  function pair(row) { return row ? percent(row.upPct) + ' / ' + percent(row.downPct) : '待核实'; }

  function render(parent, meta, order, expired) {
    const value = meta && meta.orderMarketMetrics;
    if (!value || !order || String(order.code) !== value.code) return;
    const capture = value.capture || {}, anchor = value.anchor || {};
    const box = document.createElement('details');
    box.className = 'report-detail';
    const known = anchor.available && Number.isFinite(anchor.price) && Number.isFinite(anchor.deviationPct);
    const title = '个股上行 / 下行捕获 ' + pair(capture.stock) + ' · 企稳均价' +
      (known ? (anchor.estimatedDays ? '估算 ' : ' ') + anchor.price.toFixed(2) + ' 元' : '待核实');
    line(box, 'summary', title);
    if (capture.reason) line(box, 'p', capture.reason);
    else {
      function comparison(label, r) {
        r = r || {};
        line(box, 'p', label + '　上行 ' + percent(r.upPct) + '（' + (r.upN || 0) + ' 天） · 下行 ' +
          percent(r.downPct) + '（' + (r.downN || 0) + ' 天） · 配对 ' + (r.matched || 0) + '/60 天');
      }
      comparison('个股相对行业（剔除本股）', capture.stock);
      comparison((capture.sectorName || '所属行业') + '相对沪深300', capture.sector);
      line(box, 'p', capture.start + ' 至 ' + capture.asOf + '，按 ' + capture.membershipDate + ' 名册。上行低于 100% 表示在参照上涨日平均涨得较少，下行高于 100% 表示在参照下跌日平均跌得更多。', 'muted');
      if (capture.observedAt) line(box, 'p', '数据采齐 ' + capture.observedAt.slice(0,19).replace('T',' ') + '（北京时间）。', 'muted');
      line(box, 'p', '按参照涨跌分别计算配对日收益的几何均值之比。全期至少 48 天、单侧至少 10 天，参照单侧日均幅度至少 0.1%。行业等权，每天至少 6 只有效同业且覆盖名册三分之二。', 'muted');
    }
    if (known) {
      const offset = (anchor.deviationPct > 0 ? '+' : '') + anchor.deviationPct.toFixed(2) + '%';
      line(box, 'p', '企稳以来个股成交均价' + (anchor.estimatedDays ? '（估算）' : '') + ' ' + anchor.price.toFixed(3) + ' 元 · 末笔较均价 ' + offset);
      if (anchor.estimatedDays) line(box, 'p', '其中 ' + anchor.estimatedDays + ' 个完整交易日仅有量价，以最高、最低、收盘价均值乘成交量估算成交额。', 'muted');
      line(box, 'p', (expired ? '历史快照 · ' : '') + anchor.asOf + '（北京时间）。' +
        (anchor.deviationPct < 0 ? '价格低于确认后的平均成交成本，留意承接。' :
          '正偏离越大，回到平均成交成本时的回撤空间越大。'));
    } else line(box, 'p', '企稳均价待核实 · ' + (anchor.reason || '缺少成交数据'));
    if (anchor.anchorAt) {
      line(box, 'p', '本机首次确认行业放量企稳 ' + String(anchor.anchorAt).slice(0,19).replace('T',' ') +
        '。从确认后的完整分钟累计个股成交额和股数。', 'muted');
    }
    parent.appendChild(box);
  }
  return {render};
})();
