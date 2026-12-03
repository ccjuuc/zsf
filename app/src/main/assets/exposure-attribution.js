(() => {
  'use strict';
  const card = () => document.getElementById('exposureAttributionCard');
  const host = () => window.AndroidHost;
  let id = 0, range = null, needsLedger = false;
  const parts = [['market','同敞口持有沪深300'], ['industry','行业相对大盘'], ['stock','个股相对同行'],
    ['execution','成交价相对当日收盘'], ['adjustment','除权等价格口径差']];
  const yuan = value => Number.isFinite(value) ? value.toLocaleString('zh-CN', {
    maximumFractionDigits:2, minimumFractionDigits:2, signDisplay:'exceptZero'
  }) + ' 元' : '待核';
  function line(box, tag, text) {
    const el = document.createElement(tag);
    el.textContent = text;
    box.appendChild(el);
    return el;
  }
  function reset() {
    ++id;
    if (range) host()?.cancelExposureAttribution?.();
    range = null;
    needsLedger = false;
    if (card()) card().hidden = true;
  }
  function request(update) {
    if (!range || !host()?.requestExposureAttribution) return;
    if (update) {
      card().replaceChildren();
      line(card(),'h2','持仓盈亏来自哪里');
      line(card(),'p','正在核对本机成交和公开日线…').setAttribute('role','status');
    }
    host().requestExposureAttribution(range.from,range.to,update,++id);
  }
  function action(box, label, handler) {
    const btn = line(box,'button',label);
    btn.className = 'secondary compact-btn';
    btn.type = 'button';
    btn.onclick = handler;
  }
  function receive(current, data, error) {
    const box = card();
    if (current !== id || !range || !box) return;
    needsLedger = data?.state === 'needsLedger';
    box.hidden = data?.state === 'inactive';
    if (box.hidden) return;
    box.replaceChildren();
    line(box,'h2','持仓盈亏来自哪里');
    if (data?.accountLabel) line(box,'p','成交来源 · '+data.accountLabel).className = 'hint';
    if (error || !data) {
      line(box,'p',error || '暂时无法读取');
      action(box,'重试',() => request(false));
    } else if (needsLedger) {
      line(box,'p',data.reason || '收盘后更新当前账本盈亏，核对完整的建仓至清仓记录。');
      action(box,'更新账本盈亏',() => {
        const button = document.getElementById('updateAccountReview');
        if (button.disabled) {
          line(box,'p',document.getElementById('accountReviewStatus').textContent || '请先连接当前账本。').setAttribute('role','status');
        } else button.click();
      });
    } else if (data.state === 'needsRoster') {
      line(box,'p','缺少行业名册，可在设置更新月度联动后重试。');
      action(box,'重试',() => request(false));
    } else if (!data.total) {
      line(box,'p','所选期间没有已核验的普通 A 股平仓轮次。');
    } else {
      if (Number.isInteger(data.covered)) {
        line(box,'p','已核算 '+data.covered+' / '+data.total+' 轮'+(data.covered?' · 成交毛盈亏 '+yuan(data.gross):''));
        if (data.covered) {
          const losses = parts.slice(1,4).filter(([key]) => Number.isFinite(data[key]) && data[key] < 0)
            .sort(([a],[b]) => data[a]-data[b]);
          if (losses.length) line(box,'strong','行业、选股与成交三项中，拖累最大的是'+losses[0][1]+'（'+yuan(data[losses[0][0]])+'）');
          const table = document.createElement('table');
          for (const [key,label] of parts) {
            const row = table.insertRow();
            line(row,'th',label).scope = 'row';
            line(row,'td',yuan(data[key]));
          }
          box.appendChild(table);
        }
        const missing = Object.entries(data.gaps || {}).map(([k,n]) => k+' '+n+' 轮');
        if (data.pending) missing.push('待下载 '+data.pending+' 轮');
        if (missing.length) line(box,'p',missing.join(' · '));
        if (data.notice) line(box,'small',data.notice);
      } else line(box,'p','本期平仓 '+data.total+' 轮，可与原始成交逐笔核对 '+data.identified+' 轮。');
      if (data.missingLegacy || data.ambiguousLegacy) {
        line(box,'p','旧复盘待核 · 无匹配 '+data.missingLegacy+' 轮，多组匹配 '+data.ambiguousLegacy+
          ' 轮。收盘后更新当前账本盈亏可重新核对。');
      }
      const details = line(box,'details','');
      line(details,'summary','计算口径');
      line(details,'p','按平仓日归入所选周期，每轮计入从建仓起的全部价差。以上一日实持股票市值对照沪深300，再与剔除本股后的等权同行比较。'+
        (data.membership?'行业名册日期 '+data.membership+'，历史分类可能不同。':'')+
        '缺少全账户逐日现金和权重，空仓择时影响待核。中签等特殊入账另列，费用和未平仓盈亏不计入。');
      if (data.identified) action(box,data.pending ? '继续核算' : data.covered == null ? '核算本期' : '重新核算',() => request(true));
    }
  }
  window.ExposureAttribution = {
    open(from,to) { range = {from,to}; request(false); },
    ledgerChanged() { if (needsLedger) request(false); },
    receive, reset
  };
})();
