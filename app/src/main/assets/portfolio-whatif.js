'use strict';

window.PortfolioWhatIf = (() => {
  const formatter = new Intl.NumberFormat('zh-CN', {maximumFractionDigits: 2});
  const yuan = amount => formatter.format(amount) + ' 元';
  const percent = ratio => (100 * ratio).toFixed(2) + '%';

  // Validate numeric strings from screenshots and local inputs. An empty field is unknown.
  function number(raw) {
    if (typeof raw !== 'number' && typeof raw !== 'string') return null;
    const text = String(raw).trim().normalize('NFKC');
    if (!/^(?:\d+(?:\.\d{1,3})?|\.\d{1,3})$/.test(text)) return null;
    const value = Number(text);
    return Number.isFinite(value) && value < 1e11 ? value : null;
  }

  function add(parent, tag, text, className) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    node.textContent = text;
    parent.appendChild(node);
    return node;
  }

  function field(parent, id, label, value, placeholder) {
    const wrapper = add(parent, 'label', label, 'field');
    const input = document.createElement('input');
    input.id = id;
    input.type = 'text';
    input.inputMode = 'decimal';
    input.maxLength = 20;
    input.autocomplete = 'off';
    input.placeholder = placeholder;
    if (value !== null) input.value = String(value);
    wrapper.appendChild(input);
    return input;
  }

  function industryName(order, meta) {
    const group = meta.trends?.sector;
    if (meta.trends?.stock?.code === order.code && /^BK\d+$/.test(group?.code) && group.name) return group.name;
    const linked = meta.monthlyLinkage;
    return linked?.state === 'ready' && linked.stockCode === order.code ? linked.sectorName : '';
  }

  function render(parent, order, meta, strategy, rotation, restored) {
    if (order.side !== '买入' || !/^\d{6}$/.test(order.code)) return;
    const panel = document.createElement('details');
    panel.id = 'portfolioWhatIf';
    panel.className = 'report-detail portfolio-whatif';
    if (restored?.open) panel.open = true;
    add(panel, 'summary', '试算这笔买单的行业仓位与波动金额');
    parent.appendChild(panel);
    const limit = order.type === '限价' ? number(order.price) : null;
    const requested = number(order.quantity);
    if (!(limit > 0) || !Number.isSafeInteger(requested) || requested <= 0 || requested > 99999999) {
      add(panel, 'p', '需要明确的限价和原委托股数，才能试算新增多少行业仓位。', 'hint');
      return;
    }
    const industry = industryName(order, meta);
    const adviceShares = rotation ? 0 : strategy?.shares;
    const confirmed = Number.isSafeInteger(adviceShares) && adviceShares >= 0 && adviceShares <= requested;
    const orderCash = limit * requested;
    add(panel, 'p', '原委托 ' + order.code + ' · ' + formatter.format(requested) + ' 股 × ' +
      limit + ' 元。假设按限价全部成交，使用现金 ' + yuan(orderCash) + '。');
    const stock = meta.trends?.stock;
    if (stock?.available === true && stock.code === order.code && /^\d{4}-\d{2}-\d{2}$/.test(stock.asOf) &&
        Number.isFinite(stock.atr5) && stock.atr5 >= 0) {
      const existing = number(order.heldShares);
      let text = '截至 ' + stock.asOf + '，每股5日平均真实波幅 ' + stock.atr5 + ' 元。原委托新增部分波动一个 ATR5 约为 ' +
        yuan(stock.atr5 * requested) + '。';
      if (Number.isSafeInteger(existing) && existing > 0) {
        text += '含已有 ' + formatter.format(existing) + ' 股，原单成交后本股波动一个 ATR5 约为 ' + yuan(stock.atr5 * (existing + requested)) + '。';
      }
      add(panel, 'p', text);
    }
    if (confirmed && adviceShares < requested) {
      add(panel, 'p', '本报告建议新增 ' + formatter.format(adviceShares) + ' 股。原委托金额只用于比较情景。', 'whatif-advice');
    } else if (!confirmed) {
      add(panel, 'p', '可执行股数待核对。原委托金额只用于比较情景。', 'whatif-advice');
    }
    add(panel, 'p', '核对同一账户、同一时点的委托前金额。行业合计须包含本股和全部同行，空仓可填 0。', 'hint');
    const wrap = add(panel, 'div', '', 'whatif-fields');
    const initialAssets = number(order.assets);
    const assetsInput = field(wrap, 'whatIfAssets', '账户总资产（元）', initialAssets > 0 ? initialAssets : null, '含现金');
    const groupInput = field(wrap, 'whatIfSector', (industry || '本股所属行业') + '持仓合计（元）', null, '本股及其他同行');
    if (restored) {
      assetsInput.value = restored.assets || '';
      groupInput.value = restored.sector || '';
    }
    const holding = number(order.holding);
    if (holding !== null && holding > 0) {
      const quick = add(panel, 'button', '无其他同行时填入本股市值 ' + yuan(holding), 'bare whatif-quickfill');
      quick.type = 'button';
      quick.addEventListener('click', () => {
        groupInput.value = String(holding);
        update();
      });
    }
    const result = add(panel, 'div', '', 'whatif-results');
    result.id = 'whatIfResults';
    result.setAttribute('aria-live', 'polite');
    const cash = number(order.availableCashYuan);

    function update() {
      result.replaceChildren();
      const assets = number(assetsInput.value), group = number(groupInput.value);
      const note = message => add(result, 'p', message, 'hint');
      if (!assetsInput.value.trim() || !groupInput.value.trim()) {
        note('填齐两项后显示买前、买后行业仓位。');
        return;
      }
      if (!(assets > 0) || group === null || group > assets) {
        note('请核对金额。总资产须大于 0，行业市值须在 0 与总资产之间。');
        return;
      }
      if (holding !== null && group < holding) {
        note('行业持仓合计低于委托中的本股市值 ' + yuan(holding) + '，请按同一时点核对。');
        return;
      }
      if (group === 0 && (number(order.heldShares) > 0 || number(order.holdingPct) > 0)) {
        note('这笔委托显示已有本股持仓，请将本股市值计入行业合计。');
        return;
      }
      const row = (label, shares) => {
        const cost = limit * shares, after = group + cost;
        // The scenario assumes cash financing. Keep the baseline even if the original order cannot fit.
        if (Math.round(after * 1000) > Math.round(assets * 1000) ||
            (cash !== null && Math.round(cost * 1000) > Math.round(cash * 1000))) {
          note(label + '超出账户可容纳的现金买入金额，请核对委托或账户数据。');
          return;
        }
        const line = add(result, 'div', '', 'whatif-row');
        add(line, 'span', label + ' · 行业仓位');
        add(line, 'strong', percent(after / assets));
        add(line, 'small', '行业同跌 3%　账户约减少 ' + yuan(after * 0.03) + '（' + percent(after * 0.03 / assets) + '）');
      };
      row(confirmed && adviceShares === 0 ? '现有持仓（建议新增 0 股）' : '现有持仓', 0);
      if (confirmed && adviceShares > 0 && adviceShares < requested) row('按建议新增 ' + adviceShares + ' 股', adviceShares);
      row('按原委托新增 ' + requested + ' 股', requested);
    }
    assetsInput.addEventListener('input', update);
    groupInput.addEventListener('input', update);
    update();
    add(panel, 'p', '情景假设行业内持股同跌 3%、其他资产价格不动。按总资产占比计算，忽略交易费用。参考盈透 Risk Navigator 的假设持仓分析。', 'hint');
  }
  return {render};
})();
