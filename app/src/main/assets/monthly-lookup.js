'use strict';

(function () {
  const lookup = document.getElementById('monthlyLookup');
  const field = document.getElementById('monthlyCode');
  const coverage = document.getElementById('monthlyCoverage');
  const result = document.getElementById('monthlyResult');
  const submit = document.querySelector('#monthlySearch button[type=submit]');
  let latest = 0;
  let pendingCode = null;

  function setPending(code) {
    pendingCode = code;
    submit.disabled = Boolean(code);
    submit.textContent = code ? '查询中…' : '查联动';
  }

  function request(code) {
    if (code === pendingCode) return;
    setPending(code);
    result.textContent = code ? '正在读取联动样本…' : '';
    if (!code) coverage.textContent = '正在读取月度数据…';
    const requestId = ++latest;
    try {
      window.AndroidHost.lookupMonthlyLinkage(code, requestId);
    } catch (unavailable) {
      setPending(null);
      coverage.textContent = '本机月度联动数据暂不可用。';
      result.textContent = '';
    }
  }

  lookup.addEventListener('toggle', function () {
    if (!lookup.open) return;
    const code = document.getElementById('code').value.trim();
    if (!field.value && /^[0-9]{6}$/.test(code)) field.value = code;
    request(/^[0-9]{6}$/.test(field.value) ? field.value : '');
  });
  field.addEventListener('input', function () {
    ++latest;
    if (pendingCode === '') coverage.textContent = '';
    setPending(null);
    result.textContent = '';
  });
  document.getElementById('monthlySearch').addEventListener('submit', function (event) {
    event.preventDefault();
    const code = field.value.normalize('NFKC').trim();
    if (!/^[0-9]{6}$/.test(code)) {
      ++latest;
      result.textContent = '请输入 6 位证券代码。';
      field.focus();
      return;
    }
    request(code);
  });
  window.tradeCheck.monthlyLookupResult = function (requestId, data) {
    if (requestId !== latest) return;
    const requestedStock = Boolean(pendingCode);
    setPending(null);
    coverage.textContent = data && data.coverage || '月度数据暂不可用，联网后会自动重试。';
    result.textContent = '';
    if (data && data.stock) window.tradeCheck.renderMonthlyLinkage(result, data.stock);
    else if (requestedStock) result.textContent = '未能读取这只股票的联动数据，请重试。';
  };
}());
