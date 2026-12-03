'use strict';
(function () {
  let generation = 0, range = ['', ''], selected = 5, last = null, issue = '';
  const card = () => document.getElementById('screenshotOutcomeCard');
  const names = {pending:'待核验', missing:'缺行情', unverified:'不可核实', watch:'仅观察', none:'无备选',
    untriggered:'未触发', priced:'已取样', ok:'已估值'};
  function node(tag, content, cls) {
    const el = document.createElement(tag);
    if (content != null) el.textContent = content;
    if (cls) el.className = cls;
    return el;
  }
  function pct(x) { return Number.isFinite(x) ? (x>0?'+':'') + x.toFixed(2) + '%' : '—'; }
  function title(s) { return s.name ? s.name + ' ' + s.code : (s.code || '无'); }
  function rowText(s, h) {
    const mark = s['h'+h];
    const basis = s.price ? '，取样 '+s.price+' 元' : '';
    if (mark && mark.state==='ok') return title(s)+basis+'，'+mark.through+' 收盘 '+pct(mark.pct);
    const reason = mark ? mark.reason : s.reason;
    return title(s)+basis+' · '+(reason || names[s.state] || '待核验');
  }
  function frozenText(s) {
    const parts=[];
    if (Number(s.min)>0 && Number(s.max)>0) parts.push('价区 '+s.min+'–'+s.max+' 元');
    else if (Number(s.orderPrice)>0) parts.push('委托价 '+s.orderPrice+' 元');
    if (Number(s.quotePrice)>0) parts.push('当时报价 '+s.quotePrice+' 元');
    if (s.volumeRatio!=null && Number.isFinite(Number(s.volumeRatio))) parts.push('同刻量比 '+Number(s.volumeRatio).toFixed(2)+' 倍');
    if (s.untilClock) parts.push(s.untilClock+' 截止');
    return parts.join('，');
  }
  function draw() {
    const box=card(); if (!box) return;
    box.replaceChildren(node('h2','截图买单对照'));
    if (issue) box.append(node('p',issue));
    if (!last) return;
    if (!last.total) {
      box.append(node('p','这个时段还没有封存的截图买单。升级后的新分析会同时记录原单、当时的首选备选和空仓方案。','muted'));
      return;
    }
    const toolbar=node('div',null,'button-row');
    [1,5].forEach(h=>{
      const button=node('button',h+' 个交易日',selected===h?'primary':'secondary');
      button.type='button'; button.setAttribute('aria-pressed',String(selected===h));
      button.onclick=()=>{ selected=h; draw(); };
      toolbar.append(button);
    });
    box.append(toolbar);
    const s=last.summary['h'+selected] || {}, n=s.paired || 0;
    box.append(node('p','封存 '+last.total+' 笔 · 可三方比较 '+n+' 笔'));
    if (n) {
      const table=node('table');
      const head=table.createTHead().insertRow();
      ['原单','首选备选','空仓'].forEach(x=>head.append(node('th',x)));
      const row=table.createTBody().insertRow();
      [pct(s.originalSum/n),pct(s.alternativeSum/n),'0.00%'].forEach(x=>row.append(node('td',x)));
      box.append(table);
      box.append(node('p','同笔换股估值更高 '+(s.improved||0)+' / '+n+' 笔，平均相差 '+((s.alternativeSum-s.originalSum)/n).toFixed(2)+' 个百分点。'));
    }
    const skips=(s.avoided||0)+(s.missed||0)+(s.flat||0);
    if (skips) box.append(node('p','建议暂缓且可复核的 '+skips+' 笔中，空仓避开下跌 '+(s.avoided||0)+' 笔，错过上涨 '+(s.missed||0)+' 笔，持平 '+(s.flat||0)+' 笔。'));
    const details=node('details');
    details.append(node('summary','逐笔对照与取样口径'));
    const execution=last.execution || {};
    details.append(node('p','原单实盘标记 · 已成交 '+(execution['已成交']||0)+' / 部分成交 '+(execution['部分成交']||0)+' / 未成交 '+(execution['未成交']||0)+' / 待核对 '+(execution['待核对']||0),'muted'));
    details.append(node('p','原单使用截图限价，备选使用报告中排名第一且通过入场检查的股票及其自身价区。按报告封存后的首个完整分钟收盘价取样，有成交且低于限价才进入估值。同笔等额本金比较价格收益，第 1、5 个后续交易日按收盘估值，现金为 0%。结果未计费用、股数取整和整笔成交能力。','muted'));
    const counts=last.counts || {};
    for (const [key,label] of [['original','原单'],['alternative','首选备选']]) {
      const c=counts[key] || {};
      const order=['priced','pending','untriggered','watch','none','missing','unverified'];
      const parts=order.filter(k=>c[k]).map(k=>names[k]+' '+c[k]);
      details.append(node('p',label+' · '+parts.join(' / '),'muted'));
    }
    if (s.pending || s.missing || s.unverified) details.append(node('p','已取样的持有期估值中，待到期 '+(s.pending||0)+' 项，缺行情 '+(s.missing||0)+' 项，不可核实 '+(s.unverified||0)+' 项。','muted'));
    for (const item of last.items || []) {
      const record=node('details');
      record.append(node('summary',item.at.slice(0,16).replace('T',' ')+' · '+title(item.original)));
      record.append(node('p','原单　'+rowText(item.original,selected)+' · 实盘'+item.execution));
      const originRule=frozenText(item.original);
      if (originRule) record.append(node('p',originRule,'muted'));
      record.append(node('p','备选　'+rowText(item.alternative,selected)));
      const altRule=frozenText(item.alternative);
      if (altRule) record.append(node('p',altRule,'muted'));
      if (item.original.price || item.alternative.price) record.append(node('p','同笔采样 '+item.sampleAt.slice(11,16)+'（北京时间） · 空仓 0.00%','muted'));
      details.append(record);
    }
    if (last.total>last.items.length) details.append(node('p','仅展示最近 '+last.items.length+' 笔，汇总覆盖当前时段。','muted'));
    box.append(details);
    const refresh=node('button',last.updating && !issue ? '正在核实公开行情…' : '检查行情更新','secondary');
    refresh.type='button'; refresh.disabled=!!last.updating && !issue;
    refresh.onclick=()=>request(true); box.append(refresh);
  }
  function request(retry) {
    if (!window.AndroidHost || !window.AndroidHost.requestScreenshotOutcomes) return;
    const id=++generation;
    try { window.AndroidHost.requestScreenshotOutcomes(range[0],range[1],!!retry,id); }
    catch (_) { issue='本机对照记录暂时无法读取'; draw(); }
  }
  function open(from,to) {
    const box=card(); if (!box || !window.AndroidHost || !window.AndroidHost.requestScreenshotOutcomes) return;
    range=[from || '',to || '']; last=null; issue=''; box.hidden=false; draw(); request();
  }
  function receive(id,data,error) {
    if (id!==generation) return;
    last=data || null; issue=error || ''; draw();
  }
  function reset() { generation++; last=null; issue=''; const box=card(); if (box) box.hidden=true; }
  window.ScreenshotOutcomes = {open,receive,reset};
})();
